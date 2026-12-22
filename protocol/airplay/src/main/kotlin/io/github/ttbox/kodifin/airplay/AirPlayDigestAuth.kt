package io.github.ttbox.kodifin.airplay

import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * HTTP Digest (RFC 2617, MD5), utilisateur et realm « AirPlay ». Le dernier défi est mémorisé pour signer
 * d'emblée les requêtes suivantes ; un 401 avec un autre nonce (ou `stale=true`) déclenche un unique nouvel
 * essai. Seul le condensé transite ; [toString] masque le mot de passe.
 */
internal class AirPlayDigestAuth(private val password: String) : Interceptor {

    internal data class Challenge(val realm: String, val nonce: String, val qop: String?, val opaque: String?, val stale: Boolean)

    @Volatile
    private var challenge: Challenge? = null
    /** RFC 2617 §3.2.2 ; repart de 1 à chaque nouveau nonce. */
    private var nonceCount = 0L
    private var countedNonce: String? = null
    private val random = SecureRandom()

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val known = challenge
        val response = chain.proceed(known?.let { sign(original, it) } ?: original)
        if (response.code != 401) return response
        val fresh = response.headers("WWW-Authenticate").firstNotNullOfOrNull(::parseChallenge) ?: return response
        // Même nonce déjà utilisé et non périmé : le mot de passe est faux, inutile de réessayer.
        if (known != null && known.nonce == fresh.nonce && !fresh.stale) return response
        challenge = fresh
        response.close()
        return chain.proceed(sign(original, fresh))
    }

    private fun sign(request: Request, c: Challenge): Request {
        val uri = request.url.encodedPath + (request.url.encodedQuery?.let { "?$it" } ?: "")
        val ha1 = md5("$USER:${c.realm}:$password")
        val ha2 = md5("${request.method}:$uri")
        val qopAuth = c.qop?.split(',')?.map { it.trim() }?.any { it.equals("auth", ignoreCase = true) } == true
        val header = buildString {
            append("Digest username=\"").append(USER)
                .append("\", realm=\"").append(c.realm)
                .append("\", nonce=\"").append(c.nonce)
                .append("\", uri=\"").append(uri)
            if (qopAuth) {
                val nc = "%08x".format(nextNonceCount(c.nonce))
                val cnonce = ByteArray(8).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 0xff) }
                append("\", response=\"").append(md5("$ha1:${c.nonce}:$nc:$cnonce:auth:$ha2"))
                append("\", qop=auth, nc=").append(nc).append(", cnonce=\"").append(cnonce)
            } else {
                append("\", response=\"").append(md5("$ha1:${c.nonce}:$ha2"))
            }
            append('"')
            c.opaque?.let { append(", opaque=\"").append(it).append('"') }
        }
        return request.newBuilder().header("Authorization", header).build()
    }

    /** Propre à chaque nonce, sinon le récepteur jugerait un nouveau nonce rejoué ou incohérent. */
    private fun nextNonceCount(nonce: String): Long = synchronized(this) {
        if (nonce != countedNonce) {
            countedNonce = nonce
            nonceCount = 0
        }
        ++nonceCount
    }

    override fun toString() = "AirPlayDigestAuth(password=***)"

    companion object {
        const val USER = "AirPlay"

        private val PARAM = Regex("""([A-Za-z]+)\s*=\s*(?:"([^"]*)"|([^\s,]+))""")

        /** `null` s'il ne s'agit pas d'un défi Digest exploitable. */
        internal fun parseChallenge(header: String): Challenge? {
            val trimmed = header.trim()
            if (!trimmed.startsWith("Digest", ignoreCase = true)) return null
            val params = PARAM.findAll(trimmed.substring(6)).associate {
                it.groupValues[1].lowercase() to (it.groups[2]?.value ?: it.groupValues[3])
            }
            val algorithm = params["algorithm"]
            if (algorithm != null && !algorithm.equals("MD5", ignoreCase = true)) return null
            val nonce = params["nonce"]?.ifEmpty { null } ?: return null
            // Valeurs recopiées entre guillemets dans Authorization : un guillemet le casserait, et hors ASCII OkHttp lève
            // dans l'intercepteur une IllegalArgumentException, fatale au processus.
            if (listOf(nonce, params["realm"], params["opaque"]).any { v -> v != null && v.any { it !in ' '..'~' || it == '"' || it == '\\' } }) {
                return null
            }
            return Challenge(
                realm = params["realm"] ?: USER,
                nonce = nonce,
                qop = params["qop"],
                opaque = params["opaque"],
                stale = params["stale"].equals("true", ignoreCase = true),
            )
        }

        internal fun md5(value: String): String =
            MessageDigest.getInstance("MD5").digest(value.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
