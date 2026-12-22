package io.github.ttbox.kodifin.plex

import io.github.ttbox.kodifin.model.EMPTY_BODY
import io.github.ttbox.kodifin.model.HttpStatusException
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.fetchString
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

@Serializable
data class PlexPin(val id: Long, val code: String, val authToken: String? = null) {
    override fun toString() = "PlexPin(id=$id, code=$code, authToken=${if (authToken == null) "null" else "***"})"
}

/** « Plex Home », listé par `GET /api/v2/home/users`. */
@Serializable
data class PlexHomeUser(
    val id: Long = 0,
    val uuid: String = "",
    val title: String = "",
    val username: String = "",
    /** Code PIN à quatre chiffres. */
    @SerialName("protected") val isProtected: Boolean = false,
    val admin: Boolean = false,
    val restricted: Boolean = false,
) {
    /** `null` si Plex n'en donne aucun : l'interface nomme le profil d'après [id]. */
    val displayName: String? get() = title.ifBlank { username }.takeIf { it.isNotBlank() }
}

@Serializable
private data class PlexHomeUsersDto(val users: List<PlexHomeUser> = emptyList())

@Serializable
private data class PlexSwitchDto(val authToken: String? = null, val authenticationToken: String? = null)

/** ASCII imprimable : au-delà, OkHttp lève une IllegalArgumentException dont le message cite la valeur. */
internal fun isHeaderValue(value: String): Boolean = value.all { it in ' '..'~' }

/** Un jeton inutilisable en en-tête est à renouveler ; il n'apparaît pas dans l'erreur. */
internal fun Request.Builder.plexToken(token: String): Request.Builder {
    if (!isHeaderValue(token)) throw RemoteException(RemoteError.SessionExpired)
    return header("X-Plex-Token", token)
}

class PlexPinRefusedException : RemoteException(RemoteError.CodeRejected)

/**
 * En-têtes `X-Plex-*` envoyés à toutes les API Plex. Valeurs fournies par l'appelant (aucune API Android ici),
 * absentes ou vides non envoyées ; hors ASCII imprimable (refusé par OkHttp), translittérées ou remplacées.
 */
data class PlexIdentity(
    val clientIdentifier: String,
    val product: String = "Kodifin",
    val version: String = "1.0",
    val deviceName: String? = null,
    val device: String? = null,
    val platformVersion: String? = null,
) {
    fun apply(builder: Request.Builder): Request.Builder = builder
        .header("X-Plex-Client-Identifier", headerValue(clientIdentifier))
        .header("X-Plex-Product", headerValue(product))
        .header("X-Plex-Version", headerValue(version))
        .header("X-Plex-Platform", "Android")
        .header("X-Plex-Provides", "controller")
        .apply {
            optional("X-Plex-Platform-Version", platformVersion)
            optional("X-Plex-Device", device)
            optional("X-Plex-Model", device)
            optional("X-Plex-Device-Name", deviceName)
        }
        .header("Accept", "application/json")

    private fun Request.Builder.optional(name: String, value: String?) {
        value?.let(::headerValue)?.ifBlank { null }?.let { header(name, it) }
    }

    companion object {
        private const val MAX_HEADER_CHARS = 128
        private val DIACRITICS = Regex("""\p{M}+""")

        /** ASCII imprimable, diacritiques retirés, longueur bornée. */
        internal fun headerValue(value: String): String =
            java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD)
                .replace(DIACRITICS, "")
                .map { if (it in ' '..'~') it else '_' }
                .joinToString("")
                .trim()
                .take(MAX_HEADER_CHARS)
    }
}

/**
 * Liaison par code sur https://plex.tv/link : jamais de mot de passe. Le jeton n'est envoyé qu'à [apiBase],
 * en HTTPS (boucle locale tolérée en HTTP pour les tests).
 */
class PlexAccount(
    private val http: OkHttpClient,
    private val identity: PlexIdentity,
    apiBase: String = "https://plex.tv",
) {
    private val base: HttpUrl = apiBase.trimEnd('/').toHttpUrl()

    init {
        require(base.isHttps || base.host == "localhost" || base.host.startsWith("127.") || base.host == "::1") {
            "L'API plex.tv doit être jointe en HTTPS"
        }
    }

    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    private fun url(vararg segments: String): HttpUrl.Builder =
        base.newBuilder().apply { segments.forEach { addPathSegment(it) } }

    private fun <T> decode(serializer: DeserializationStrategy<T>, text: String): T = try {
        json.decodeFromString(serializer, text)
    } catch (e: SerializationException) {
        throw RemoteException(RemoteError.UnexpectedResponse("plex.tv"), e)
    } catch (e: IllegalArgumentException) {
        throw RemoteException(RemoteError.UnexpectedResponse("plex.tv"), e)
    }

    suspend fun createPin(): PlexPin {
        val request = identity.apply(Request.Builder().url(url("api", "v2", "pins").build())).post(EMPTY_BODY).build()
        return decode(PlexPin.serializer(), http.fetchString(request))
    }

    /** `null` tant que le code n'est pas validé. */
    suspend fun checkPin(pin: PlexPin): String? {
        val request = identity.apply(Request.Builder().url(url("api", "v2", "pins", pin.id.toString()).build())).get().build()
        return decode(PlexPin.serializer(), http.fetchString(request)).authToken?.ifBlank { null }
    }

    /** `GET /api/v2/home/users` ; vide hors foyer, entrées sans identifiant ignorées. */
    suspend fun homeUsers(token: String): List<PlexHomeUser> {
        val request = identity.apply(Request.Builder().url(url("api", "v2", "home", "users").build()))
            .plexToken(token).get().build()
        val text = http.fetchString(request)
        val element = decode(JsonElement.serializer(), text)
        val users = if (element is JsonArray) {
            decode(ListSerializer(PlexHomeUser.serializer()), text)
        } else {
            decode(PlexHomeUsersDto.serializer(), text).users
        }
        return users.filter { it.uuid.isNotBlank() }
    }

    /**
     * `POST /api/v2/home/users/{uuid}/switch` ; [pin] seulement pour un profil protégé, jamais conservé ni journalisé.
     */
    suspend fun switchHomeUser(token: String, uuid: String, pin: String? = null): String {
        val target = url("api", "v2", "home", "users", uuid, "switch")
            .apply { pin?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("pin", it) } }
            .build()
        val request = identity.apply(Request.Builder().url(target)).plexToken(token).post(EMPTY_BODY).build()
        val text = try {
            http.fetchString(request)
        } catch (e: HttpStatusException) {
            if (e.code == 401 || e.code == 403) throw PlexPinRefusedException() else throw e
        }
        val result = decode(PlexSwitchDto.serializer(), text)
        return (result.authToken ?: result.authenticationToken)?.ifBlank { null }
            ?: throw RemoteException(RemoteError.UnexpectedResponse("plex.tv"))
    }
}
