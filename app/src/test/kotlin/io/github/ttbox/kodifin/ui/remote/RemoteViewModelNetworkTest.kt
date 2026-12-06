package io.github.ttbox.kodifin.ui.remote

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.model.DetachableController
import io.github.ttbox.kodifin.connection.NetworkChanges
import io.github.ttbox.kodifin.connection.NetworkInfo
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.PlaybackState
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.SupportsImages
import io.github.ttbox.kodifin.text.UiText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteViewModelNetworkTest {
    private val dispatcher = StandardTestDispatcher()

    private val homeOnly = Device("k", "Salon", DeviceKind.KODI, "10.0.0.2", extras = mapOf("wifi_ssids" to "Maison"))
    private val chromecast = Device("cc", "Salon TV", DeviceKind.CHROMECAST, "10.0.0.5")

    private class Wifi(var ssid: String? = "Maison", var readable: Boolean = true) : NetworkInfo {
        override fun isWifiConnected() = true
        override fun currentSsid() = ssid
        override fun canReadSsid() = readable
    }

    private open class Ctrl(override val device: Device) : RemoteController {
        override val capabilities = setOf(Capability.NAVIGATION, Capability.NOW_PLAYING)
        override val supportedKeys = setOf(RemoteKey.SELECT)
        val sent = mutableListOf<RemoteKey>()
        var disconnects = 0
        var subscriptions = 0
        val playback = MutableStateFlow(PlaybackState(title = "A"))

        /** Connexion suspendue tant qu'elle n'est pas complétée (appareil lent à répondre). */
        var connectGate: CompletableDeferred<Unit>? = null
        override suspend fun connect() {
            connectGate?.await()
        }
        override suspend fun send(key: RemoteKey) {
            sent += key
        }
        override fun playbackState(): Flow<PlaybackState> = playback.also { subscriptions++ }
        override suspend fun disconnect() {
            disconnects++
        }
    }

    private class CastCtrl(device: Device, private val gate: CompletableDeferred<Unit>?) : Ctrl(device), DetachableController {
        var detaches = 0
        override suspend fun connect() {
            gate?.await()
        }
        override suspend fun detach() {
            detaches++
        }
    }

    private class ImageCtrl(device: Device) : Ctrl(device), SupportsImages {
        val imageCalls = mutableListOf<String>()
        override suspend fun image(imageKey: String, maxWidth: Int): ByteArray? {
            imageCalls += imageKey
            return null
        }
    }

    private class Deps(private val scope: CoroutineScope, val device: Device, override val network: NetworkInfo?) : RemoteDependencies {
        val controllers = mutableListOf<Ctrl>()
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        override val networkChanges = NetworkChanges { changes }

        /** Connexion Cast suspendue tant qu'elle n'est pas complétée (récepteur lent à se lancer). */
        var castGate: CompletableDeferred<Unit>? = null

        /** Création du contrôleur suspendue tant qu'elle n'est pas complétée (déchiffrement lent). */
        var createGate: CompletableDeferred<Unit>? = null
        var connectGate: CompletableDeferred<Unit>? = null
        override suspend fun loadDevice(id: String): Device? = device.takeIf { it.id == id }
        override suspend fun createController(device: Device): RemoteController {
            createGate?.await()
            return when (device.kind) {
                DeviceKind.CHROMECAST -> CastCtrl(device, castGate)
                DeviceKind.JELLYFIN -> ImageCtrl(device)
                else -> Ctrl(device).also { it.connectGate = connectGate }
            }.also { controllers += it }
        }
        override suspend fun saveDevice(device: Device) = Unit
        override val backgroundScope: CoroutineScope get() = scope
    }

    private class Env(val vm: RemoteViewModel, val deps: Deps, val store: ViewModelStore, val messages: List<UiText>)

    private var now = 0L

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.start(
        device: Device,
        network: NetworkInfo?,
        castGate: CompletableDeferred<Unit>? = null,
        createGate: CompletableDeferred<Unit>? = null,
        connectGate: CompletableDeferred<Unit>? = null,
    ): Env {
        val deps = Deps(this, device, network).also {
            it.castGate = castGate
            it.createGate = createGate
            it.connectGate = connectGate
        }
        val store = ViewModelStore()
        val vm = ViewModelProvider.create(
            store,
            viewModelFactory {
                initializer { RemoteViewModel(deps, device.id, null, SavedStateHandle(), dispatcher, clock = { now }) }
            },
        )[RemoteViewModel::class]
        val messages = mutableListOf<UiText>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.messages.collect { messages += it } }
        advanceUntilIdle()
        return Env(vm, deps, store, messages)
    }

    private fun TestScope.close(env: Env) {
        env.store.clear()
        advanceUntilIdle()
    }

    private val notAllowed = UiText.Res(R.string.sys_network_ssid_not_allowed, "Voisin")

    @Test
    fun `leaving the allowed wifi disconnects at once, before any command`() = runTest(dispatcher) {
        val wifi = Wifi()
        val env = start(homeOnly, wifi)
        assertTrue(env.vm.state.value.connected)
        val c = env.deps.controllers.single()
        wifi.ssid = "Voisin"
        env.deps.changes.tryEmit(Unit)
        advanceUntilIdle()
        assertFalse(env.vm.state.value.connected)
        assertEquals(notAllowed, env.vm.state.value.networkBlocked)
        assertEquals(1, c.disconnects)
        assertTrue(c.sent.isEmpty())
        close(env)
    }

    @Test
    fun `a command sent after leaving the allowed wifi is dropped and disconnects`() = runTest(dispatcher) {
        val wifi = Wifi()
        val env = start(homeOnly, wifi)
        assertTrue(env.vm.state.value.connected)
        val c = env.deps.controllers.single()

        wifi.ssid = "Voisin"
        env.vm.press(RemoteKey.SELECT)
        advanceUntilIdle()
        assertTrue(c.sent.isEmpty())
        assertFalse(env.vm.state.value.connected)
        assertEquals(notAllowed, env.vm.state.value.networkBlocked)
        assertTrue(notAllowed in env.messages)
        assertEquals(1, c.disconnects)
        close(env)
        assertEquals(1, c.disconnects)
    }

    @Test
    fun `a playback update after leaving the allowed wifi disconnects`() = runTest(dispatcher) {
        val wifi = Wifi()
        val env = start(homeOnly, wifi)
        val c = env.deps.controllers.single()
        assertEquals("A", env.vm.state.value.playback?.title)

        wifi.ssid = "Voisin"
        c.playback.value = PlaybackState(title = "B")
        advanceUntilIdle()
        assertFalse(env.vm.state.value.connected)
        assertNull(env.vm.state.value.playback)
        assertEquals(notAllowed, env.vm.state.value.networkBlocked)
        assertEquals(1, c.disconnects)
        close(env)
    }

    @Test
    fun `an image requested after leaving the allowed wifi is not fetched and disconnects`() = runTest(dispatcher) {
        val wifi = Wifi()
        val jelly = Device("j", "Jelly", DeviceKind.JELLYFIN, "10.0.0.3", 8096, mapOf("wifi_ssids" to "Maison"))
        val env = start(jelly, wifi)
        val c = env.deps.controllers.single() as ImageCtrl

        wifi.ssid = "Voisin"
        assertNull(env.vm.images.load("affiche", 200))
        advanceUntilIdle()
        assertTrue(c.imageCalls.isEmpty())
        assertFalse(env.vm.state.value.connected)
        assertEquals(notAllowed, env.vm.state.value.networkBlocked)
        assertEquals(1, c.disconnects)
        close(env)
    }

    @Test
    fun `returning on a forbidden network does not resume, the allowed one reconnects`() = runTest(dispatcher) {
        val wifi = Wifi()
        val env = start(homeOnly, wifi)
        val c = env.deps.controllers.single()
        env.vm.onBackground()
        wifi.ssid = "Voisin"
        now += 5_000L
        env.vm.onForeground()
        advanceUntilIdle()
        assertFalse(env.vm.state.value.connected)
        assertEquals(1, c.subscriptions)
        assertEquals(notAllowed, env.vm.state.value.networkBlocked)

        wifi.ssid = "Maison"
        env.vm.onBackground()
        now += 5_000L
        env.vm.onForeground()
        advanceUntilIdle()
        assertTrue(env.vm.state.value.connected)
        assertNull(env.vm.state.value.networkBlocked)
        assertEquals(2, env.deps.controllers.size)
        close(env)
    }

    @Test
    fun `leaving the allowed wifi while the controller is being created abandons the connection`() = runTest(dispatcher) {
        val wifi = Wifi()
        val gate = CompletableDeferred<Unit>()
        val env = start(homeOnly, wifi, createGate = gate)
        assertTrue(env.vm.state.value.connecting)

        wifi.ssid = "Voisin"
        env.deps.changes.tryEmit(Unit)
        advanceUntilIdle()
        assertFalse(env.vm.state.value.connecting)
        assertEquals(notAllowed, env.vm.state.value.networkBlocked)

        // Création non interruptible : le contrôleur obtenu ensuite est libéré sans rien envoyer.
        gate.complete(Unit)
        advanceUntilIdle()
        val c = env.deps.controllers.single()
        assertFalse(env.vm.state.value.connected)
        assertEquals(1, c.disconnects)
        assertEquals(0, c.subscriptions)
        close(env)
        assertEquals(1, c.disconnects)
    }

    @Test
    fun `a network change unnoticed during the connection is caught before using the device`() = runTest(dispatcher) {
        val wifi = Wifi()
        val gate = CompletableDeferred<Unit>()
        val env = start(homeOnly, wifi, connectGate = gate)
        val c = env.deps.controllers.single()
        assertTrue(env.vm.state.value.connecting)

        // Aucun événement réseau : seule la vérification après la connexion le détecte.
        wifi.ssid = "Voisin"
        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse(env.vm.state.value.connected)
        assertFalse(env.vm.state.value.connecting)
        assertEquals(notAllowed, env.vm.state.value.networkBlocked)
        assertEquals(0, c.subscriptions)
        assertEquals(1, c.disconnects)
        close(env)
    }

    @Test
    fun `wake on an unverifiable network shows the warning`() = runTest(dispatcher) {
        val warning = UiText.Res(R.string.sys_network_ssid_needs_location)
        val env = start(homeOnly, Wifi(ssid = null, readable = false))
        assertEquals(1, env.messages.count { it == warning })
        env.vm.wake()
        advanceUntilIdle()
        assertEquals(2, env.messages.count { it == warning })
        close(env)
    }

    @Test
    fun `reconnecting only detaches a cast controller, leaving applies its disconnect`() = runTest(dispatcher) {
        val env = start(chromecast, null)
        val old = env.deps.controllers.single() as CastCtrl
        env.vm.retry()
        advanceUntilIdle()
        assertTrue(env.vm.state.value.connected)
        assertEquals(1, old.detaches)
        assertEquals(0, old.disconnects)

        val current = env.deps.controllers.last() as CastCtrl
        close(env)
        assertEquals(1, current.disconnects)
        assertEquals(0, current.detaches)
    }

    @Test
    fun `cancelling a cast connection applies its disconnect`() = runTest(dispatcher) {
        val env = start(chromecast, null, castGate = CompletableDeferred())
        val c = env.deps.controllers.single() as CastCtrl
        assertTrue(env.vm.state.value.connecting)
        env.vm.cancelConnect()
        advanceUntilIdle()
        assertFalse(env.vm.state.value.connected)
        // Aucune nouvelle connexion ne prend le relais : le réglage « déconnexion automatique » s'applique.
        assertEquals(1, c.disconnects)
        assertEquals(0, c.detaches)
        close(env)
        assertEquals(1, c.disconnects)
    }
}
