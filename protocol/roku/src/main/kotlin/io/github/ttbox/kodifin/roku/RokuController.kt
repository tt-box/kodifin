package io.github.ttbox.kodifin.roku

import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.EMPTY_BODY
import io.github.ttbox.kodifin.model.HttpStatusException
import io.github.ttbox.kodifin.model.MediaTypes
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.Setup
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.fetchString
import io.github.ttbox.kodifin.model.requireKey
import io.github.ttbox.kodifin.model.Ssdp
import io.github.ttbox.kodifin.model.SsdpResponse
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Roku External Control Protocol (ECP), HTTP port 8060 :
 * https://developer.roku.com/docs/developer-program/dev-tools/external-control-api.md
 * 
 * Pas de [Capability.VOLUME] : l'ECP n'a que `VolumeUp`/`VolumeDown`/`VolumeMute`. Depuis Roku OS 13, HTTP 403 tant
 * que le « Contrôle par applications mobiles » n'autorise pas l'accès réseau ([RokuAccessDeniedException]).
 */
class RokuController(
    override val device: Device,
    private val http: OkHttpClient,
) : RemoteController {

    override val capabilities = setOf(
        Capability.NAVIGATION, Capability.PLAYBACK, Capability.PLAY_URL, Capability.TEXT_INPUT,
    )
    override val supportedKeys = KEYS.keys

    /** `null` si l'URL est invalide (erreur levée à l'usage). */
    private val base: HttpUrl? = device.baseUrl.toHttpUrlOrNull()

    private fun base(): HttpUrl = base ?: throw RemoteException(RemoteError.InvalidAddress("${device.host}:${device.port}"))

    /** Déjà encodés (voir [encodeSegment]) : aucun « / », « . » ou « .. » brut. */
    private suspend fun post(segments: List<String>, query: Map<String, String> = emptyMap()) {
        val url = base().newBuilder().apply {
            segments.forEach { addEncodedPathSegment(it) }
            query.forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()
        call(Request.Builder().url(url).post(EMPTY_BODY).build())
    }

    /** 403 → [Setup.ROKU_NETWORK_ACCESS]. */
    private suspend fun call(request: Request): String = try {
        http.fetchString(request)
    } catch (e: HttpStatusException) {
        if (e.code == 403) throw RokuAccessDeniedException(e) else throw e
    }

    override suspend fun connect() {
        val url = base().newBuilder().addPathSegment("query").addPathSegment("device-info").build()
        call(Request.Builder().url(url).build())
    }

    override suspend fun send(key: RemoteKey) {
        requireKey(key)
        post(listOf("keypress", KEYS.getValue(key)))
    }

    /** Par point de code (pas unité UTF-16), via `keypress/Lit_<car>` encodé UTF-8 puis en pourcentage. */
    override suspend fun sendText(text: String) {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            post(listOf("keypress", "Lit_" + encodeSegment(String(Character.toChars(cp)))))
        }
    }

    /** Chaîne système « Play on Roku » (id 15985). */
    override suspend fun playUrl(url: String, title: String?) {
        val ext = extension(url)
        val query = buildMap {
            val audio = MediaTypes.isAudio(MediaTypes.forExtension(ext))
            put("t", if (audio) "a" else "v")
            put("u", url)
            title?.let { put(if (audio) "songName" else "videoName", it) }
            if (audio) {
                if (ext in SONG_FORMATS) put("songFormat", ext)
            } else {
                VIDEO_FORMATS[ext]?.let { put("videoFormat", it) }
            }
        }
        post(listOf("input", PLAY_ON_ROKU), query)
    }

    /** Réglage « Contrôle par applications mobiles ». */
    class RokuAccessDeniedException(cause: Throwable? = null) : RemoteException(RemoteError.SetupRequired(Setup.ROKU_NETWORK_ACCESS), cause)

    companion object {
        const val PLAY_ON_ROKU = "15985"

        val KEYS: Map<RemoteKey, String> = mapOf(
            RemoteKey.UP to "Up",
            RemoteKey.DOWN to "Down",
            RemoteKey.LEFT to "Left",
            RemoteKey.RIGHT to "Right",
            RemoteKey.SELECT to "Select",
            RemoteKey.BACK to "Back",
            RemoteKey.HOME to "Home",
            // « Info » est la touche « * » (menu d'options) de la télécommande Roku. L'ECP n'a pas
            // d'équivalent distinct à une touche d'informations : INFO n'est pas prise en charge.
            RemoteKey.MENU to "Info",
            RemoteKey.PLAY_PAUSE to "Play",
            RemoteKey.REWIND to "Rev",
            RemoteKey.FAST_FORWARD to "Fwd",
            RemoteKey.PREVIOUS to "InstantReplay",
            RemoteKey.VOLUME_UP to "VolumeUp",
            RemoteKey.VOLUME_DOWN to "VolumeDown",
            RemoteKey.MUTE to "VolumeMute",
        )

        /** Valeur `videoFormat` attendue par « Play on Roku ». */
        private val VIDEO_FORMATS = mapOf(
            "mp4" to "mp4", "m4v" to "mp4", "mov" to "mp4", "mkv" to "mkv",
            "m3u8" to "hls", "mpd" to "dash", "ism" to "ism",
        )

        /** Valeurs `songFormat` connues ; pour les autres extensions, au Roku de reconnaître le fichier. */
        private val SONG_FORMATS = setOf("mp3", "m4a")

        internal fun extension(url: String): String = MediaTypes.extension(url).orEmpty()

        /** Tout sauf les caractères non réservés RFC 3986. */
        internal fun encodeSegment(value: String): String = buildString {
            value.toByteArray(Charsets.UTF_8).forEach { b ->
                val c = (b.toInt() and 0xFF)
                if (c < 0x80 && (c.toChar().isLetterOrDigit() || c.toChar() in "-_.~")) {
                    append(c.toChar())
                } else {
                    append('%').append("0123456789ABCDEF"[c shr 4]).append("0123456789ABCDEF"[c and 0x0F])
                }
            }
        }

        /** Réponse SSDP `roku:ecp`. */
        fun deviceFrom(response: SsdpResponse): Device? {
            if (response.searchTarget != Ssdp.ST_ROKU) return null
            // Une réponse mal formée ne doit pas faire échouer toute la découverte.
            val url = response.location?.toHttpUrlOrNull() ?: return null
            val serial = response.usn?.substringAfterLast(':')?.ifBlank { null } ?: url.host
            return Device("ROKU:$serial", "Roku ${url.host}", DeviceKind.ROKU, url.host, url.port)
        }
    }
}
