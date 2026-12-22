package io.github.ttbox.kodifin.airplay

import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.EMPTY_BODY
import io.github.ttbox.kodifin.model.HttpStatusException
import io.github.ttbox.kodifin.model.PlaybackState
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.Setup
import io.github.ttbox.kodifin.model.fetchString
import io.github.ttbox.kodifin.model.requireKey
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.yield
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * AirPlay 1 (HTTP, port 7000), d'après l'« Unofficial AirPlay Protocol Specification ».
 * 
 * - Mot de passe : défi HTTP Digest (realm et utilisateur « AirPlay »), lu dans [EXTRA_PASSWORD].
 * - État : `/playback-info` ; `/scrub` et le dernier état connu ne sont qu'un repli.
 * - Certains récepteurs arrêtent la lecture quand la connexion TCP de `/play` se ferme : pool dédié à longue
 *   durée de maintien ([KEEP_ALIVE_HOURS]), que le sondage garde ouverte ; [disconnect] ne la ferme pas.
 *   `/reverse` (événements PTTH) n'est pas utilisé.
 * - AirPlay 2 (HomeKit, FairPlay/SRP) hors portée : ces récepteurs refusent `/server-info` ou `/play`.
 */
class AirPlayController(
    override val device: Device,
    http: OkHttpClient,
    private val pollIntervalMs: Long = 1_000,
    /** `X-Apple-Device-ID` : `0x` + 12 chiffres hexadécimaux. */
    private val clientDeviceId: String = PROCESS_DEVICE_ID,
) : RemoteController {

    override val capabilities = setOf(Capability.PLAYBACK, Capability.SEEK, Capability.PLAY_URL, Capability.NOW_PLAYING)
    override val supportedKeys = setOf(RemoteKey.PLAY_PAUSE, RemoteKey.STOP)

    private val base: HttpUrl? = device.baseUrl.toHttpUrlOrNull()

    /** `X-Apple-Session-ID` : un UUID par contrôleur. */
    private val sessionId = UUID.randomUUID().toString()

    private val password: String? = device.extras[EXTRA_PASSWORD]?.ifEmpty { null }

    /** Pool AirPlay commun à longue durée de maintien (la connexion de `/play` reste ouverte) et Digest éventuel. */
    private val http: OkHttpClient = http.newBuilder()
        .connectionPool(SHARED_POOL)
        .apply { password?.let { addInterceptor(AirPlayDigestAuth(it)) } }
        .build()

    /** Repli quand le récepteur ne publie pas `/playback-info`. */
    @Volatile
    private var playing = false

    /** Le média en cours a déjà eu une position ou une durée. */
    @Volatile
    private var timelineSeen = false

    /** Fin déduite par [followTimeline], à défaut de `rate`. */
    @Volatile
    private var endedByTimeline = false

    /**
     * Sans `rate`, la fin du média ne se voit qu'à la disparition de sa position et de sa durée. Tant qu'elles
     * n'ont jamais été connues (chargement, flux en direct), le dernier état est gardé.
     */
    private fun followTimeline(positionMs: Long, durationMs: Long) {
        if (positionMs > 0 || durationMs > 0) {
            if (endedByTimeline) playing = true
            endedByTimeline = false
            timelineSeen = true
        } else if (timelineSeen) {
            timelineSeen = false
            endedByTimeline = playing
            playing = false
        }
    }

    private fun request(path: String): Request.Builder {
        val root = base ?: throw RemoteException(RemoteError.InvalidAddress("${device.host}:${device.port}"))
        return Request.Builder()
            .url(root.resolve(path) ?: throw RemoteException(RemoteError.InvalidAddress("${device.host}:${device.port}")))
            .header("User-Agent", "MediaControl/1.0")
            .header("X-Apple-Device-ID", clientDeviceId)
            .header("X-Apple-Session-ID", sessionId)
    }

    /** Un 401 devient une raison explicite (mot de passe requis ou refusé). */
    private suspend fun call(request: Request): String = try {
        http.fetchString(request)
    } catch (e: HttpStatusException) {
        if (e.code != 401) throw e
        throw AirPlayAuthException(if (password == null) RemoteError.PasswordRequired else RemoteError.PasswordRejected, e)
    }

    override suspend fun playUrl(url: String, title: String?) {
        // Le corps text/parameters est analysé ligne à ligne : un retour à la ligne (y compris
        // NEL U+0085, LS U+2028, PS U+2029) injecterait un paramètre ; NUL et les autres
        // caractères de contrôle tronqueraient ou corrompraient la valeur.
        // L'adresse n'est pas reprise dans l'erreur : elle contient justement des caractères à ne pas afficher.
        if (url.any { it.isISOControl() || it == ' ' || it == ' ' }) {
            throw RemoteException(RemoteError.InvalidAddress())
        }
        val body = "Content-Location: $url\nStart-Position: 0.000000\n"
        call(request("/play").post(body.toRequestBody(TEXT_PARAMETERS)).build())
        playing = true
        timelineSeen = false
        endedByTimeline = false
    }

    override suspend fun send(key: RemoteKey) {
        requireKey(key)
        when (key) {
            RemoteKey.PLAY_PAUSE -> setRate(if (currentlyPlaying()) 0 else 1)
            RemoteKey.STOP -> {
                call(request("/stop").post(EMPTY_BODY).build())
                playing = false
            }
            else -> Unit
        }
    }

    /** La lecture a pu être lancée ou mise en pause depuis un autre appareil ; à défaut, dernier état connu. */
    private suspend fun currentlyPlaying(): Boolean {
        val info = try {
            call(request("/playback-info").get().build())
        } catch (e: AirPlayAuthException) {
            throw e
        } catch (_: RemoteException) {
            return playing
        }
        return parsePlaybackRate(info)?.let { it != 0.0 } ?: playing
    }

    private suspend fun setRate(rate: Int) {
        call(request("/rate?value=$rate.000000").post(EMPTY_BODY).build())
        playing = rate != 0
    }

    override suspend fun seekTo(positionMs: Long) {
        val seconds = String.format(Locale.ROOT, "%.3f", positionMs.coerceAtLeast(0) / 1000.0)
        call(request("/scrub?position=$seconds").post(EMPTY_BODY).build())
    }

    /**
     * Repli sur `/scrub` et le dernier état si `/playback-info` manque (404, 501, sans `rate`). Après
     * [MAX_POLL_FAILURES] sondages consécutifs sans état, le flux se termine par la dernière erreur.
     */
    override fun playbackState(): Flow<PlaybackState> = flow {
        var playbackInfoSupported = true
        var failures = 0
        while (true) {
            var state: PlaybackState? = null
            var error: RemoteException? = null
            if (playbackInfoSupported) {
                try {
                    val info = parsePlist(call(request("/playback-info").get().build()))
                    val rate = info["rate"]?.toDoubleOrNull()
                    if (rate != null) {
                        playing = rate != 0.0
                        state = PlaybackState(
                            isPlaying = playing,
                            positionMs = seconds(info["position"]),
                            durationMs = seconds(info["duration"]),
                        )
                        endedByTimeline = false
                        timelineSeen = state.positionMs > 0 || state.durationMs > 0
                    } else if (info["readyToPlay"] == "false") {
                        // Rien n'est chargé : état arrêté, inutile d'interroger /scrub.
                        playing = false
                        state = PlaybackState()
                    }
                } catch (e: HttpStatusException) {
                    if (e.code == 404 || e.code == 501) playbackInfoSupported = false else error = e
                } catch (e: RemoteException) {
                    error = e
                }
            }
            if (state == null) {
                val text = try {
                    call(request("/scrub").get().build())
                } catch (e: RemoteException) {
                    error = e
                    null
                }
                if (text != null) {
                    val (position, duration) = parseScrub(text)
                    followTimeline(position, duration)
                    state = PlaybackState(isPlaying = playing, positionMs = position, durationMs = duration)
                }
            }
            if (state != null) {
                failures = 0
                emit(state)
            } else if (error != null && ++failures >= MAX_POLL_FAILURES) {
                throw error
            }
            // delay(0) rend la main sans suspendre : yield() évite une boucle active non annulable.
            if (pollIntervalMs > 0) delay(pollIntervalMs) else yield()
        }
    }

    override suspend fun connect() {
        try {
            call(request("/server-info").get().build())
        } catch (e: AirPlayAuthException) {
            throw e
        } catch (e: RemoteException) {
            throw RemoteException(RemoteError.SetupRequired(Setup.AIRPLAY_1_REQUIRED), e)
        }
    }

    /** Le message ne contient jamais le mot de passe. */
    class AirPlayAuthException(reason: RemoteError, cause: Throwable? = null) : RemoteException(reason, cause)

    companion object {
        /** Réglage « Exiger un mot de passe » du récepteur. */
        const val EXTRA_PASSWORD = "password"

        const val KEEP_ALIVE_HOURS = 4L
        private const val MAX_IDLE_CONNECTIONS = 4

        const val MAX_POLL_FAILURES = 3

        /** Borne le nombre de connexions maintenues. */
        private val SHARED_POOL = ConnectionPool(MAX_IDLE_CONNECTIONS, KEEP_ALIVE_HOURS, TimeUnit.HOURS)

        private val TEXT_PARAMETERS = "text/parameters".toMediaType()

        /** Stable pour la durée du processus, sans donnée matérielle. */
        val PROCESS_DEVICE_ID: String = ByteArray(6).also { SecureRandom().nextBytes(it) }
            .joinToString("", prefix = "0x") { "%02x".format(it.toInt() and 0xff) }

        private val TAG = Regex("""<(/?)([A-Za-z]+)\s*(/?)>([^<]*)""")

        /**
         * Scalaires du dictionnaire racine (booléens : `true`/`false`). Les imbriqués sont ignorés (`loadedTimeRanges`,
         * `seekableTimeRanges` : leurs `duration` ne sont pas celle du média).
         */
        internal fun parsePlist(xml: String): Map<String, String> {
            val out = linkedMapOf<String, String>()
            var depth = 0
            var key: String? = null
            for (m in TAG.findAll(xml)) {
                val closing = m.groupValues[1] == "/"
                val name = m.groupValues[2]
                val selfClosing = m.groupValues[3] == "/"
                when {
                    name == "dict" || name == "array" -> {
                        if (depth == 1) key = null
                        if (!selfClosing) depth += if (closing) -1 else 1
                    }
                    closing || depth != 1 -> Unit
                    name == "key" -> key = m.groupValues[4].trim()
                    else -> {
                        key?.let { out[it] = if (selfClosing) name else m.groupValues[4].trim() }
                        key = null
                    }
                }
            }
            return out
        }

        /** Absentes, négatives, NaN ou infinies → 0. */
        private fun seconds(value: String?): Long =
            value?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }?.let { (it * 1000).toLong() } ?: 0

        internal fun parsePlaybackRate(plist: String): Double? = parsePlist(plist)["rate"]?.toDoubleOrNull()

        /** `duration: 123.4\nposition: 12.0` → (position, durée) en ms. */
        fun parseScrub(text: String): Pair<Long, Long> {
            val values = text.lines().mapNotNull { line ->
                val idx = line.indexOf(':')
                if (idx < 0) null else line.substring(0, idx).trim().lowercase() to line.substring(idx + 1).trim().toDoubleOrNull()
            }.toMap()
            // Valeurs négatives, NaN ou infinies (flux en direct) ramenées à 0.
            fun ms(key: String): Long = values[key]?.takeIf { it.isFinite() && it > 0 }?.let { (it * 1000).toLong() } ?: 0
            return ms("position") to ms("duration")
        }
    }
}
