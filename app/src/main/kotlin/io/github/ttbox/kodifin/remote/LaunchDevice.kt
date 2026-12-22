package io.github.ttbox.kodifin.remote

import io.github.ttbox.kodifin.connection.DeviceOptions
import io.github.ttbox.kodifin.connection.KnownNetworks
import io.github.ttbox.kodifin.data.SettingsStore
import io.github.ttbox.kodifin.data.StartScreen
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.ui.remote.RemoteDependencies
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Télécommande ouverte au lancement de l'application. Hors d'un réseau connu ([KnownNetworks]), un appareil qui
 * recevrait un mot de passe ou un jeton n'est ni interrogé ni ouvert : à cette adresse peut répondre n'importe qui.
 */
class LaunchDevice(
    private val settings: SettingsStore,
    private val deps: RemoteDependencies,
    plexLinked: suspend () -> Boolean = { false },
    io: CoroutineDispatcher = Dispatchers.IO,
    private val probeTimeoutMs: Long = PROBE_TIMEOUT_MS,
) {
    private val remote = OneShotRemote(ProbeDependencies(deps), io)
    private val networks = KnownNetworks(settings, deps.network, plexLinked)

    /** `null` : liste des appareils. */
    suspend fun resolve(): String? {
        val current = settings.settings.first()
        if (current.startScreen == StartScreen.DEVICES) return null
        val saved = deps.allDevices()
        val allowed = saved.filter { networks.mayContact(it) }
        // Sans choix antérieur, seul un appareil unique s'impose : en ouvrir un autre pourrait lancer une session Chromecast.
        val preferred = (saved.firstOrNull { it.id == current.lastDeviceId } ?: saved.singleOrNull())?.takeIf { it in allowed }
        if (current.startScreen == StartScreen.LAST || saved.size == 1) return preferred?.id
        // Le dernier choisi passe en premier : il l'emporte si plusieurs appareils lisent.
        return (playing(listOfNotNull(preferred) + allowed.filter { it.id != preferred?.id }) ?: preferred)?.id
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

    /** L'Event Server de Kodi affiche une notification sur la TV à chaque connexion : la sonde s'en passe. */
    private class ProbeDependencies(private val deps: RemoteDependencies) : RemoteDependencies by deps {
        override suspend fun loadDevice(id: String): Device? =
            deps.loadDevice(id)?.let { it.copy(extras = it.extras - DeviceOptions.KODI_EVENTSERVER) }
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
