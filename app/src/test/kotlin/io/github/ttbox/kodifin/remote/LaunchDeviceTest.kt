package io.github.ttbox.kodifin.remote

import io.github.ttbox.kodifin.connection.DeviceOptions
import io.github.ttbox.kodifin.connection.NetworkInfo
import io.github.ttbox.kodifin.connection.NetworkLink
import io.github.ttbox.kodifin.connection.fingerprint
import io.github.ttbox.kodifin.data.AppSettings
import io.github.ttbox.kodifin.data.DeviceSecrets
import io.github.ttbox.kodifin.data.SettingsStore
import io.github.ttbox.kodifin.data.StartScreen
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.PlaybackState
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.ui.remote.RemoteDependencies
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList

class LaunchDeviceTest {
    private val salon = Device("salon", "Salon", DeviceKind.KODI, "10.0.0.2")
    private val chambre = Device("chambre", "Chambre", DeviceKind.KODI, "10.0.0.3")
    private val serveur = Device("serveur", "Serveur", DeviceKind.JELLYFIN, "10.0.0.4")
    private val cast = Device("cast", "Télé", DeviceKind.CHROMECAST, "10.0.0.5")

    private class Store(initial: AppSettings, private val failing: Boolean = false) : SettingsStore {
        override val settings = MutableStateFlow(initial)
        override suspend fun update(transform: (AppSettings) -> AppSettings) {
            if (failing) throw IOException("disque plein")
            settings.value = transform(settings.value)
        }
    }

    private class Ctrl(override val device: Device, private val playing: Boolean, private val hang: Boolean) : RemoteController {
        override val supportedKeys: Set<RemoteKey> = emptySet()
        override val capabilities: Set<Capability> = emptySet()
        override suspend fun connect() { if (hang) awaitCancellation() }
        override suspend fun disconnect() = Unit
        override suspend fun send(key: RemoteKey) = Unit
        override suspend fun setVolume(percent: Int) = Unit
        override suspend fun seekTo(positionMs: Long) = Unit
        override suspend fun playUrl(url: String, title: String?) = Unit
        override fun playbackState(): Flow<PlaybackState> = flowOf(PlaybackState(isPlaying = playing))
    }

    private inner class Deps(
        private val saved: List<Device>,
        private val playing: Set<Device> = emptySet(),
        private val hanging: Set<Device> = emptySet(),
        private val failing: Set<Device> = emptySet(),
        override val network: NetworkInfo? = null,
    ) : RemoteDependencies {
        val contacted = CopyOnWriteArrayList<Device>()
        override suspend fun loadDevice(id: String) = saved.firstOrNull { it.id == id }
        override suspend fun createController(device: Device): RemoteController {
            contacted += device
            if (device in failing) throw IOException("injoignable")
            return Ctrl(device, device in playing, device in hanging)
        }
        override suspend fun saveDevice(device: Device) = Unit
        override val backgroundScope: CoroutineScope = CoroutineScope(Dispatchers.Default)
        override suspend fun allDevices() = saved
    }

    private fun resolve(deps: Deps, start: StartScreen = StartScreen.PLAYING, last: Device? = null, timeoutMs: Long = 5_000) = runBlocking {
        LaunchDevice(
            Store(AppSettings(startScreen = start, lastDeviceId = last?.id, knownNetworks = listOf(home.fingerprint()!!))),
            deps, { plexLinked }, Dispatchers.Default, timeoutMs,
        ).resolve()
    }

    private val home = NetworkLink(addresses = listOf(InetAddress.getByName("10.0.0.42") to 24))
    private var plexLinked = false

    private class Net(private val link: NetworkLink?) : NetworkInfo {
        override fun isWifiConnected() = true
        override fun currentSsid(): String? = null
        override fun canReadSsid() = false
        override fun link() = link
    }

    @Test
    fun `reseau inconnu, aucun appareil porteur d'un secret n'est contacte ni ouvert`() {
        val secrets = listOf(
            salon.copy(extras = mapOf("username" to "kodi", DeviceSecrets.ENCRYPTED_PASSWORD to "enc:x")),
            salon.copy(extras = mapOf("username" to "kodi")),
            serveur.copy(extras = mapOf(DeviceSecrets.ENCRYPTED_TOKEN to "enc:t")),
            Device("airplay", "AirPlay", DeviceKind.AIRPLAY, "10.0.0.6", extras = mapOf(DeviceSecrets.ENCRYPTED_PASSWORD to "enc:x")),
            Device("plex", "Plex", DeviceKind.PLEX, "10.0.0.7", extras = mapOf(DeviceSecrets.ENCRYPTED_TOKEN to "enc:t")),
        )
        val abroad = Net(home.copy(domains = "hotel"))
        for (device in secrets) for (net in listOf(abroad, Net(null), null)) {
            val deps = Deps(listOf(device, chambre), playing = setOf(device), network = net)
            assertNull(resolve(deps, last = device))
            assertNull(resolve(deps, StartScreen.LAST, last = device))
            assertNull(resolve(Deps(listOf(device), network = net)))
            assertTrue(deps.contacted.none { it.id == device.id })
        }
    }

    @Test
    fun `reseau connu, un appareil porteur d'un secret est interroge et ouvert`() {
        val secret = salon.copy(extras = mapOf("username" to "kodi", DeviceSecrets.ENCRYPTED_PASSWORD to "enc:x"))
        val deps = Deps(listOf(secret, chambre), playing = setOf(secret), network = Net(home))
        assertEquals("salon", resolve(deps, last = chambre))
        assertEquals("salon", resolve(Deps(listOf(secret), network = Net(home))))
    }

    @Test
    fun `reseau inconnu, un appareil sans secret reste interroge et ouvert`() {
        val secret = serveur.copy(extras = mapOf(DeviceSecrets.ENCRYPTED_TOKEN to "enc:t"))
        assertEquals("chambre", resolve(Deps(listOf(secret, chambre), playing = setOf(chambre)), last = secret))
        assertEquals("salon", resolve(Deps(listOf(salon, secret)), last = salon))
    }

    @Test
    fun `compte Plex lie, son jeton partirait vers tout serveur Plex`() {
        val plex = Device("plex", "Plex", DeviceKind.PLEX, "10.0.0.7")
        assertEquals("plex", resolve(Deps(listOf(plex))))
        plexLinked = true
        assertNull(resolve(Deps(listOf(plex))))
        assertEquals("plex", resolve(Deps(listOf(plex), network = Net(home))))
    }

    @Test
    fun `la sonde n'ouvre pas l'Event Server de Kodi`() {
        val withEvents = salon.copy(extras = mapOf(DeviceOptions.KODI_EVENTSERVER to "true", DeviceOptions.KODI_EVENTSERVER_PORT to "9777"))
        val deps = Deps(listOf(withEvents, chambre))
        assertEquals("salon", resolve(deps, last = withEvents))
        val probed = deps.contacted.first { it.id == "salon" }
        assertTrue(DeviceOptions.KODI_EVENTSERVER !in probed.extras)
    }

    @Test
    fun `l'appareil en cours de lecture l'emporte sur le dernier choisi`() {
        assertEquals("chambre", resolve(Deps(listOf(salon, chambre, serveur), playing = setOf(chambre)), last = salon))
    }

    @Test
    fun `si plusieurs lisent, le dernier choisi est garde`() {
        assertEquals("serveur", resolve(Deps(listOf(salon, chambre, serveur), playing = setOf(salon, serveur)), last = serveur))
    }

    @Test
    fun `aucune lecture, dernier choisi, a defaut la liste`() {
        assertEquals("chambre", resolve(Deps(listOf(salon, chambre)), last = chambre))
        assertNull(resolve(Deps(listOf(cast, chambre))))
        assertNull(resolve(Deps(listOf(cast, chambre)), StartScreen.LAST))
        // Dernier choisi supprimé depuis.
        assertNull(resolve(Deps(listOf(salon, chambre)), last = serveur))
        assertEquals("chambre", resolve(Deps(listOf(salon, chambre), playing = setOf(chambre))))
    }

    @Test
    fun `appareil muet ou injoignable, l'ouverture n'attend pas au-dela du delai`() {
        val muet = Deps(listOf(salon, chambre), playing = setOf(chambre), hanging = setOf(salon))
        assertEquals("chambre", resolve(muet, last = salon, timeoutMs = 500))
        assertEquals("salon", resolve(Deps(listOf(salon, chambre), failing = setOf(salon, chambre)), last = salon))
    }

    @Test
    fun `un Chromecast n'est jamais interroge mais reste ouvert s'il est le dernier choisi`() {
        val deps = Deps(listOf(salon, cast), playing = setOf(cast))
        assertEquals("cast", resolve(deps, last = cast))
        assertEquals(listOf(salon), deps.contacted.toList())
    }

    @Test
    fun `dernier choisi ou liste, aucun appareil contacte`() {
        val deps = Deps(listOf(salon, chambre), playing = setOf(chambre))
        assertEquals("salon", resolve(deps, StartScreen.LAST, last = salon))
        assertNull(resolve(deps, StartScreen.DEVICES, last = salon))
        assertNull(resolve(Deps(emptyList())))
        assertEquals("salon", resolve(Deps(listOf(salon))))
        assertTrue(deps.contacted.isEmpty())
    }

    @Test
    fun `choix de l'utilisateur retenu, stockage indisponible sans effet`() = runBlocking {
        val deps = Deps(listOf(salon))
        val store = Store(AppSettings())
        LaunchDevice(store, deps).selected("salon")
        assertEquals("salon", store.settings.value.lastDeviceId)
        LaunchDevice(Store(AppSettings(), failing = true), deps).selected("salon")
    }
}
