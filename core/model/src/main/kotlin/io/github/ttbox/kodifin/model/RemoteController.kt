package io.github.ttbox.kodifin.model

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.util.Locale

enum class RemoteKey {
    UP, DOWN, LEFT, RIGHT, SELECT, BACK, HOME, MENU, INFO,
    PLAY_PAUSE, STOP, NEXT, PREVIOUS, REWIND, FAST_FORWARD,
    VOLUME_UP, VOLUME_DOWN, MUTE,
}

enum class Capability { NAVIGATION, PLAYBACK, VOLUME, SEEK, PLAY_URL, TEXT_INPUT, NOW_PLAYING }

data class PlaybackState(
    val title: String? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val volumePercent: Int? = null,
    val muted: Boolean = false,
    /** Épisode de série : nom de la série, saison et numéro (affichés « Série · S01E10 · Titre »). */
    val seriesTitle: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val artist: String? = null,
    val album: String? = null,
    /** Application qui diffuse (Chromecast : « YouTube », « Netflix »…). */
    val appName: String? = null,
    /** Clé à passer à [SupportsImages.image] ; `null` sans image. */
    val artworkKey: String? = null,
    /** Fanart de la série ou du film, même principe que [artworkKey]. */
    val backdropKey: String? = null,
)

/** « S01E10 » si saison et épisode sont connus, « E10 » si seul l'épisode l'est, sinon `null`. */
fun PlaybackState.episodeCode(): String? = when {
    season != null && episode != null -> "S%02dE%02d".format(season, episode)
    episode != null -> "E%02d".format(episode)
    else -> null
}

/** [kind] : type d'appareil, s'il est utile au libellé. Le message ne sert qu'aux journaux. */
class UnsupportedActionException(val action: UnsupportedAction, val kind: DeviceKind? = null, cause: Throwable? = null) :
    UnsupportedOperationException("Non pris en charge : $action" + kind?.let { " ($it)" }.orEmpty(), cause)

/** [reason] se traduit dans l'application ; le message ne sert qu'aux journaux. */
open class RemoteException(val reason: RemoteError, cause: Throwable? = null) : Exception(reason.toString(), cause)

/** Les implémentations ne doivent rien envoyer ailleurs qu'à l'appareil piloté (pas de télémétrie). */
interface RemoteController {
    val device: Device
    val capabilities: Set<Capability>

    /** Touches réellement prises en charge ; les autres lèvent [UnsupportedActionException]. */
    val supportedKeys: Set<RemoteKey>

    suspend fun connect() {}

    suspend fun send(key: RemoteKey)

    suspend fun playUrl(url: String, title: String? = null): Unit =
        throw UnsupportedActionException(UnsupportedAction.PlayUrl, device.kind)

    suspend fun setVolume(percent: Int): Unit =
        throw UnsupportedActionException(UnsupportedAction.Volume, device.kind)

    suspend fun seekTo(positionMs: Long): Unit =
        throw UnsupportedActionException(UnsupportedAction.Seek, device.kind)

    suspend fun sendText(text: String): Unit =
        throw UnsupportedActionException(UnsupportedAction.TextInput, device.kind)

    /** Flux vide si l'appareil ne publie pas son état. */
    fun playbackState(): Flow<PlaybackState> = emptyFlow()

    suspend fun disconnect() {}
}

/** Identifiants échangés contre un jeton : l'application enregistre ces extras (sans mot de passe). */
interface PersistsCredentials {
    fun persistableExtras(): Map<String, String>
}

fun RemoteController.requireKey(key: RemoteKey) {
    if (key !in supportedKeys) {
        throw UnsupportedActionException(UnsupportedAction.Key(key), device.kind)
    }
}

fun formatHms(positionMs: Long): String {
    val totalSeconds = (positionMs.coerceAtLeast(0) / 1000)
    val h = totalSeconds / 3600
    val m = (totalSeconds % 3600) / 60
    val s = totalSeconds % 60
    // Locale.ROOT : chiffres ASCII quelle que soit la langue du téléphone (arabe, persan…).
    return String.format(Locale.ROOT, "%02d:%02d:%02d", h, m, s)
}

/** 0 si le format est invalide ; voir [parseHmsOrNull] pour distinguer une position nulle d'une position inconnue. */
fun parseHms(value: String?): Long = parseHmsOrNull(value) ?: 0

/** `null` si le format est invalide (composante négative, non numérique ou non finie comprise). */
fun parseHmsOrNull(value: String?): Long? {
    if (value.isNullOrBlank()) return null
    val parts = value.trim().split(":")
    if (parts.size != 3) return null
    val h = parts[0].toLongOrNull() ?: return null
    val m = parts[1].toLongOrNull() ?: return null
    val s = parts[2].toDoubleOrNull() ?: return null
    if (h < 0 || m < 0 || !s.isFinite() || s < 0) return null
    return h * 3_600_000 + m * 60_000 + (s * 1000).toLong()
}

/** Affiché par le test de connexion, par exemple « Kodi 21.2 (JSON-RPC 13.5.0) ». */
interface DescribesServer {
    /** À appeler après `connect()`. */
    suspend fun serverDescription(): String?
}
