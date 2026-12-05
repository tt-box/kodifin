package io.github.ttbox.kodifin.assistant

import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.PersistsCredentials
import io.github.ttbox.kodifin.model.PlaybackState
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.SupportsLibrary
import io.github.ttbox.kodifin.model.SupportsSearch
import io.github.ttbox.kodifin.model.SupportsSeekStep
import io.github.ttbox.kodifin.model.SupportsTransferOut
import io.github.ttbox.kodifin.model.UnsupportedActionException
import io.github.ttbox.kodifin.ui.remote.RemoteDependencies
import io.github.ttbox.kodifin.ui.remote.TRANSFER_TARGET_KINDS
import io.github.ttbox.kodifin.ui.remote.transferPlayback
import io.github.ttbox.kodifin.voice.normalizeVoice
import io.github.ttbox.kodifin.voice.pickPlayable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/** Échec d'une commande de l'assistant ; [kind] est traduit en exception AppFunctions par le service. */
class AssistantException(val kind: Kind, message: String) : Exception(message) {
    enum class Kind { DISABLED, INVALID_ARGUMENT, NOT_FOUND, NOT_SUPPORTED, DEVICE_ERROR }
}

/** Appareil enregistré, tel que présenté à l'assistant (aucune adresse ni identifiant). */
data class AssistantDevice(val name: String, val type: String)

/** Lecture en cours sur un appareil. */
data class AssistantNowPlaying(
    val deviceName: String,
    val title: String?,
    val playing: Boolean,
    val positionSeconds: Long,
    val durationSeconds: Long,
    val volumePercent: Int?,
)

/**
 * Commandes exposées à l'assistant du système (AppFunctions), sans interface : l'appareil est
 * désigné par son nom, une connexion est ouverte le temps de la commande puis refermée.
 *
 * Les messages renvoyés (et ceux des [AssistantException]) sont destinés à l'assistant, qui les
 * reformule pour l'utilisateur ; ce ne sont pas des textes de l'interface de Kodifin.
 * [enabled] est relu à chaque appel : réglage « Pilotage par l'assistant ».
 */
class AssistantCommands(
    private val enabled: suspend () -> Boolean,
    private val deps: RemoteDependencies,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val stateTimeoutMs: Long = STATE_TIMEOUT_MS,
) {
    suspend fun devices(): List<AssistantDevice> {
        ensureEnabled()
        return deps.allDevices().map { AssistantDevice(it.name, it.kind.label) }
    }

    suspend fun nowPlaying(deviceName: String?): AssistantNowPlaying = withDevice(deviceName) { device, c ->
        val state = playbackState(c) ?: PlaybackState()
        AssistantNowPlaying(
            deviceName = device.name,
            title = state.title,
            playing = state.isPlaying,
            positionSeconds = state.positionMs / 1000,
            durationSeconds = state.durationMs / 1000,
            volumePercent = state.volumePercent,
        )
    }

    /** [action] : PAUSE, RESUME, STOP, NEXT ou PREVIOUS. */
    suspend fun playback(action: String, deviceName: String?): String {
        val kind = PlaybackAction.entries.firstOrNull { it.name.equals(action.trim(), ignoreCase = true) }
            ?: invalid("Action inconnue : « $action ». Valeurs possibles : ${PlaybackAction.entries.joinToString()}.")
        return withDevice(deviceName) { device, c ->
            when (kind) {
                PlaybackAction.PAUSE, PlaybackAction.RESUME -> {
                    val wantPlaying = kind == PlaybackAction.RESUME
                    requireKey(device, c, RemoteKey.PLAY_PAUSE, "la pause et la reprise")
                    val state = playbackState(c)
                    if (state != null && state.isPlaying == wantPlaying) {
                        if (wantPlaying) "La lecture est déjà en cours sur ${device.name}." else "La lecture est déjà en pause sur ${device.name}."
                    } else {
                        c.send(RemoteKey.PLAY_PAUSE)
                        if (wantPlaying) "Lecture reprise sur ${device.name}." else "Lecture mise en pause sur ${device.name}."
                    }
                }
                PlaybackAction.STOP -> keyThen(device, c, RemoteKey.STOP, "Lecture arrêtée")
                PlaybackAction.NEXT -> keyThen(device, c, RemoteKey.NEXT, "Élément suivant")
                PlaybackAction.PREVIOUS -> keyThen(device, c, RemoteKey.PREVIOUS, "Élément précédent")
            }
        }
    }

    /** [button] : UP, DOWN, LEFT, RIGHT, SELECT, BACK, HOME, MENU ou INFO ; [times] : 0 vaut 1. */
    suspend fun navigate(button: String, times: Int, deviceName: String?): String {
        val key = NAVIGATION_KEYS.firstOrNull { it.name.equals(button.trim(), ignoreCase = true) }
            ?: invalid("Touche inconnue : « $button ». Valeurs possibles : ${NAVIGATION_KEYS.joinToString()}.")
        val count = times.coerceIn(1, MAX_REPEAT)
        return withDevice(deviceName) { device, c ->
            requireKey(device, c, key, "la touche $key")
            repeat(count) { c.send(key) }
            val repeated = if (count > 1) " ($count fois)" else ""
            "Touche $key envoyée à ${device.name}$repeated."
        }
    }

    suspend fun setVolume(levelPercent: Int, deviceName: String?): String {
        if (levelPercent !in 0..100) invalid("Le volume doit être compris entre 0 et 100 (reçu : $levelPercent).")
        return withDevice(deviceName) { device, c ->
            if (Capability.VOLUME !in c.capabilities) unsupported(device, "le réglage du volume")
            c.setVolume(levelPercent)
            "Volume de ${device.name} réglé à $levelPercent %."
        }
    }

    /** [direction] : UP, DOWN ou MUTE (bascule) ; [steps] : 0 vaut 1. */
    suspend fun adjustVolume(direction: String, steps: Int, deviceName: String?): String {
        val dir = direction.trim().uppercase()
        if (dir !in VOLUME_DIRECTIONS) invalid("Direction inconnue : « $direction ». Valeurs possibles : ${VOLUME_DIRECTIONS.joinToString()}.")
        val count = steps.coerceIn(1, MAX_REPEAT)
        return withDevice(deviceName) { device, c ->
            if (dir == "MUTE") {
                requireKey(device, c, RemoteKey.MUTE, "la coupure du son")
                c.send(RemoteKey.MUTE)
                return@withDevice "Son de ${device.name} coupé ou rétabli."
            }
            val up = dir == "UP"
            val key = if (up) RemoteKey.VOLUME_UP else RemoteKey.VOLUME_DOWN
            if (key in c.supportedKeys) {
                repeat(count) { c.send(key) }
                return@withDevice if (up) "Volume de ${device.name} monté." else "Volume de ${device.name} baissé."
            }
            // Pas de touche volume (UPnP…) : pas de 5 % à partir du volume connu.
            val current = playbackState(c)?.volumePercent
            if (Capability.VOLUME !in c.capabilities || current == null) unsupported(device, "le réglage du volume")
            val target = (current + VOLUME_STEP * count * (if (up) 1 else -1)).coerceIn(0, 100)
            c.setVolume(target)
            "Volume de ${device.name} réglé à $target %."
        }
    }

    /** Saut relatif dans le média en cours ; négatif : en arrière. */
    suspend fun seek(offsetSeconds: Int, deviceName: String?): String {
        if (offsetSeconds == 0) invalid("Le décalage ne peut pas être nul.")
        val deltaMs = offsetSeconds * 1000L
        val forward = offsetSeconds > 0
        return withDevice(deviceName) { device, c ->
            val done = (if (forward) "Avance" else "Recul") + " de ${abs(offsetSeconds)} s sur ${device.name}."
            val state = if (c is SupportsSeekStep) null else playbackState(c)
            when {
                c is SupportsSeekStep -> {
                    c.seekBy(deltaMs)
                    done
                }
                Capability.SEEK in c.capabilities && state != null && state.durationMs > 0 -> {
                    c.seekTo((state.positionMs + deltaMs).coerceIn(0, state.durationMs))
                    done
                }
                else -> {
                    val key = if (forward) RemoteKey.FAST_FORWARD else RemoteKey.REWIND
                    requireKey(device, c, key, "le déplacement dans le média")
                    c.send(key)
                    (if (forward) "Avance rapide" else "Retour rapide") + " sur ${device.name} (saut précis non pris en charge)."
                }
            }
        }
    }

    /** Cherche [title] dans la bibliothèque de l'appareil et le lance s'il n'y a pas d'ambiguïté. */
    suspend fun playMedia(title: String, deviceName: String?): String {
        if (title.isBlank()) invalid("Le titre ne peut pas être vide.")
        return withDevice(deviceName) { device, c ->
            if (c !is SupportsSearch || c !is SupportsLibrary) unsupported(device, "la recherche et la lecture d'un titre")
            val results = c.search(title.trim(), emptySet(), SEARCH_LIMIT)
            val pick = pickPlayable(title, results)
            when {
                pick != null -> {
                    c.play(pick.id)
                    "Lecture de « ${pick.title} » sur ${device.name}."
                }
                results.isEmpty() -> throw AssistantException(AssistantException.Kind.NOT_FOUND, "Aucun résultat pour « $title » sur ${device.name}.")
                else -> invalid(
                    "Plusieurs résultats pour « $title » sur ${device.name} : " +
                        results.take(CANDIDATES).joinToString { "« ${it.title} »" } + ". Précisez le titre.",
                )
            }
        }
    }

    /**
     * Reprend le média en cours de [sourceDeviceName] sur [targetDeviceName], à la même position,
     * puis l'arrête sur la source. Source omise : le seul autre appareil enregistré.
     */
    suspend fun transferPlayback(targetDeviceName: String, sourceDeviceName: String?): String {
        ensureEnabled()
        if (targetDeviceName.isBlank()) invalid("L'appareil de destination est obligatoire.")
        val all = deps.allDevices()
        val target = resolve(all, targetDeviceName)
        if (target.kind !in TRANSFER_TARGET_KINDS) {
            throw AssistantException(
                AssistantException.Kind.NOT_SUPPORTED,
                "${target.name} (${target.kind.label}) ne peut pas recevoir une lecture transférée.",
            )
        }
        val others = all.filter { it.id != target.id }
        val sourceName = sourceDeviceName?.takeIf { it.isNotBlank() } ?: others.singleOrNull()?.name
            ?: invalid("Précisez l'appareil source parmi : ${others.joinToString { it.name }}.")
        if (resolve(all, sourceName).id == target.id) invalid("La source et la destination sont le même appareil.")
        return withDevice(sourceName) { source, c ->
            if (c !is SupportsTransferOut) unsupported(source, "le transfert de lecture")
            val media = c.currentMedia()
                ?: throw AssistantException(AssistantException.Kind.NOT_FOUND, "Rien de transférable en lecture sur ${source.name}.")
            val stored = deps.loadDevice(target.id) ?: target
            val t = deps.createController(stored)
            try {
                transferPlayback(media, t, transcode = false)
            } finally {
                release(stored, t)
            }
            if (RemoteKey.STOP in c.supportedKeys) runCatching { c.send(RemoteKey.STOP) }
            val what = media.title?.let { " de « $it »" }.orEmpty()
            "Lecture$what transférée de ${source.name} vers ${target.name}."
        }
    }

    // --- Connexion ponctuelle ----------------------------------------------------------------------

    private suspend fun ensureEnabled() {
        if (!enabled()) {
            throw AssistantException(
                AssistantException.Kind.DISABLED,
                "Le pilotage par l'assistant est désactivé dans les réglages de Kodifin.",
            )
        }
    }

    private suspend fun <T> withDevice(deviceName: String?, block: suspend (Device, RemoteController) -> T): T {
        ensureEnabled()
        val device = resolve(deps.allDevices(), deviceName)
        val stored = deps.loadDevice(device.id) ?: device
        return withContext(io) {
            val c = try {
                deps.createController(stored).also { it.connect() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw AssistantException(AssistantException.Kind.DEVICE_ERROR, "Connexion à ${device.name} impossible (${e.reason()}).")
            }
            try {
                persistCredentials(stored, c)
                block(stored, c)
            } catch (e: CancellationException) {
                throw e
            } catch (e: AssistantException) {
                throw e
            } catch (_: UnsupportedActionException) {
                throw AssistantException(AssistantException.Kind.NOT_SUPPORTED, "${device.name} ne prend pas en charge cette commande.")
            } catch (e: Exception) {
                throw AssistantException(AssistantException.Kind.DEVICE_ERROR, "${device.name} a refusé la commande (${e.reason()}).")
            } finally {
                release(stored, c)
            }
        }
    }

    /** Fermer une session Chromecast pourrait interrompre la lecture : elle reste ouverte. */
    private suspend fun release(device: Device, c: RemoteController) {
        if (device.kind == DeviceKind.CHROMECAST) return
        withTimeoutOrNull(DISCONNECT_TIMEOUT_MS) { runCatching { c.disconnect() } }
    }

    /** Jeton obtenu à la connexion (Jellyfin/Emby) : enregistré comme le fait la télécommande. */
    private suspend fun persistCredentials(device: Device, c: RemoteController) {
        if (c !is PersistsCredentials) return
        val extras = c.persistableExtras()
        if (extras == device.extras) return
        val changed = extras.filter { (key, value) -> device.extras[key] != value }
        runCatching { deps.mergeExtras(device, changed, device.extras.keys - extras.keys) }
    }

    private suspend fun playbackState(c: RemoteController): PlaybackState? =
        runCatching { withTimeoutOrNull(stateTimeoutMs) { c.playbackState().first() } }.getOrNull()

    private suspend fun keyThen(device: Device, c: RemoteController, key: RemoteKey, done: String): String {
        requireKey(device, c, key, "la touche $key")
        c.send(key)
        return "$done sur ${device.name}."
    }

    private fun requireKey(device: Device, c: RemoteController, key: RemoteKey, what: String) {
        if (key !in c.supportedKeys) unsupported(device, what)
    }

    private fun unsupported(device: Device, what: String): Nothing =
        throw AssistantException(AssistantException.Kind.NOT_SUPPORTED, "${device.name} (${device.kind.label}) ne prend pas en charge $what.")

    private fun Exception.reason(): String = message?.takeIf { it.isNotBlank() } ?: javaClass.simpleName

    private enum class PlaybackAction { PAUSE, RESUME, STOP, NEXT, PREVIOUS }

    internal companion object {
        val NAVIGATION_KEYS = listOf(
            RemoteKey.UP, RemoteKey.DOWN, RemoteKey.LEFT, RemoteKey.RIGHT, RemoteKey.SELECT,
            RemoteKey.BACK, RemoteKey.HOME, RemoteKey.MENU, RemoteKey.INFO,
        )
        val VOLUME_DIRECTIONS = listOf("UP", "DOWN", "MUTE")
        const val MAX_REPEAT = 10
        const val VOLUME_STEP = 5
        const val SEARCH_LIMIT = 10
        const val CANDIDATES = 5
        const val STATE_TIMEOUT_MS = 3_000L
        const val DISCONNECT_TIMEOUT_MS = 5_000L

        /**
         * Appareil désigné par [name] : nom exact (sans casse ni accents), puis nom qui contient
         * la demande (ou l'inverse), puis nature (« Kodi », « Chromecast »), à condition d'être
         * unique. Nom omis : le seul appareil enregistré.
         */
        fun resolve(devices: List<Device>, name: String?): Device {
            if (devices.isEmpty()) throw AssistantException(AssistantException.Kind.NOT_FOUND, "Aucun appareil n'est enregistré dans Kodifin.")
            val names = devices.joinToString { it.name }
            val q = normalizeVoice(name.orEmpty())
            if (q.isEmpty()) {
                return devices.singleOrNull() ?: invalid("Plusieurs appareils sont enregistrés : précisez deviceName parmi : $names.")
            }
            val norm = devices.associateWith { normalizeVoice(it.name) }
            val steps = listOf<(Device) -> Boolean>(
                { norm.getValue(it) == q },
                { norm.getValue(it).contains(q) || (norm.getValue(it).isNotEmpty() && q.contains(norm.getValue(it))) },
                { normalizeVoice(it.kind.label).contains(q) || q.contains(normalizeVoice(it.kind.label)) },
            )
            for (step in steps) {
                val matches = devices.filter(step)
                if (matches.size == 1) return matches.single()
                if (matches.size > 1) invalid("« $name » désigne plusieurs appareils : ${matches.joinToString { it.name }}. Précisez.")
            }
            throw AssistantException(AssistantException.Kind.NOT_FOUND, "Aucun appareil nommé « $name ». Appareils enregistrés : $names.")
        }

        private fun invalid(message: String): Nothing = throw AssistantException(AssistantException.Kind.INVALID_ARGUMENT, message)
    }
}
