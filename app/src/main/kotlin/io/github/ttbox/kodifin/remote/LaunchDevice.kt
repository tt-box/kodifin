package io.github.ttbox.kodifin.remote

import io.github.ttbox.kodifin.data.SettingsStore
import io.github.ttbox.kodifin.data.StartScreen
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.ui.remote.RemoteDependencies
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** Télécommande ouverte au lancement de l'application. */
class LaunchDevice(
    private val settings: SettingsStore,
    private val deps: RemoteDependencies,
    private val remote: OneShotRemote,
    private val probeTimeoutMs: Long = PROBE_TIMEOUT_MS,
) {
    /** `null` : liste des appareils. */
    suspend fun resolve(): String? {
        val current = settings.settings.first()
        if (current.startScreen == StartScreen.DEVICES) return null
        val saved = deps.allDevices()
        val last = saved.firstOrNull { it.id == current.lastDeviceId } ?: saved.firstOrNull() ?: return null
        if (current.startScreen == StartScreen.LAST || saved.size == 1) return last.id
        // Le dernier choisi passe en premier : il l'emporte si plusieurs appareils lisent.
        return (playing(listOf(last) + saved.filter { it.id != last.id }) ?: last).id
    }

    /** Retient le choix de l'utilisateur. */
    suspend fun selected(deviceId: String) {
        try {
            settings.update { it.copy(lastDeviceId = deviceId) }
        } catch (_: IOException) {
            // Stockage indisponible : le choix précédent reste proposé.
        }
    }

    private suspend fun playing(devices: List<Device>): Device? {
        val candidates = devices.filter { it.kind in PROBED_KINDS }
        val playing = ConcurrentHashMap.newKeySet<String>()
        // Hors de la portée de l'appelant : la fermeture d'une connexion abandonnée ne retarde pas l'ouverture.
        val probes = candidates.map { device ->
            device to deps.backgroundScope.launch { if (isPlaying(device)) playing.add(device.id) }
        }
        try {
            withTimeoutOrNull(probeTimeoutMs) {
                for ((device, probe) in probes) {
                    probe.join()
                    if (device.id in playing) break
                }
            }
        } finally {
            probes.forEach { (_, probe) -> probe.cancel() }
        }
        return candidates.firstOrNull { it.id in playing }
    }

    private suspend fun isPlaying(device: Device): Boolean = try {
        remote.use(device, idempotent = true) { _, c -> remote.playbackState(c)?.isPlaying == true }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    companion object {
        const val PROBE_TIMEOUT_MS = 1_500L

        /**
         * Appareils dont l'état se lit sans effet visible : ouvrir une session Chromecast lancerait son récepteur,
         * AirPlay et ADB peuvent demander une autorisation à l'écran, Plex et Roku ne publient pas leur état.
         */
        internal val PROBED_KINDS = setOf(DeviceKind.KODI, DeviceKind.JELLYFIN, DeviceKind.EMBY, DeviceKind.UPNP_RENDERER)
    }
}
