package io.github.ttbox.kodifin.widget

import io.github.ttbox.kodifin.connection.DeviceOptions
import io.github.ttbox.kodifin.connection.NetworkInfo
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.PlaybackState
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.UnsupportedAction
import io.github.ttbox.kodifin.model.UnsupportedActionException
import io.github.ttbox.kodifin.remote.OneShotRemote
import io.github.ttbox.kodifin.ui.remote.RemoteDependencies
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetCommandsTest {
    private val kodi = Device("k", "TV du salon", DeviceKind.KODI, "10.0.0.2")

    private class Ctrl(
        override val device: Device,
        override val supportedKeys: Set<RemoteKey> = setOf(RemoteKey.PLAY_PAUSE, RemoteKey.NEXT, RemoteKey.PREVIOUS, RemoteKey.VOLUME_UP, RemoteKey.VOLUME_DOWN),
        override val capabilities: Set<Capability> = emptySet(),
        var state: PlaybackState = PlaybackState(title = "Film", isPlaying = true, volumePercent = 40),
    ) : RemoteController {
        val calls = mutableListOf<String>()
        var failConnect: Exception? = null
        override suspend fun connect() { failConnect?.let { throw it } }
        override suspend fun disconnect() = Unit
        override suspend fun send(key: RemoteKey) {
            if (key !in supportedKeys && key !in NAV) throw UnsupportedActionException(UnsupportedAction.Key(key), device.kind)
            calls += "key:$key"
            if (key == RemoteKey.PLAY_PAUSE) state = state.copy(isPlaying = !state.isPlaying)
        }
        override suspend fun setVolume(percent: Int) { calls += "volume:$percent" }
        override suspend fun seekTo(positionMs: Long) = Unit
        override suspend fun playUrl(url: String, title: String?) = Unit
        override fun playbackState(): Flow<PlaybackState> = flowOf(state)

        companion object {
            val NAV = setOf(RemoteKey.UP, RemoteKey.DOWN)
        }
    }

    private class MemoryStore : WidgetStore {
        val devices = mutableMapOf<Int, String>()
        val saved = MutableStateFlow<Map<Int, WidgetUiModel>>(emptyMap())
        override suspend fun deviceFor(widgetId: Int) = devices[widgetId]
        override suspend fun bind(widgetId: Int, deviceId: String) { devices[widgetId] = deviceId }
        override suspend fun forget(widgetIds: Collection<Int>) {
            widgetIds.forEach { devices.remove(it) }
            saved.value = saved.value - widgetIds.toSet()
        }
        override suspend fun model(widgetId: Int) = saved.value[widgetId]
        override suspend fun save(widgetId: Int, model: WidgetUiModel) { saved.value = saved.value + (widgetId to model) }
        override fun models(widgetId: Int) = saved.map { it[widgetId] }
    }

    private class Wifi(val ssid: String?) : NetworkInfo {
        override fun isWifiConnected() = ssid != null
        override fun currentSsid() = ssid
        override fun canReadSsid() = true
    }

    private class Deps(var stored: List<Device>, override val network: NetworkInfo? = null, val make: (Device) -> Ctrl) : RemoteDependencies {
        val created = mutableListOf<Ctrl>()
        val woken = mutableListOf<String>()
        override suspend fun wake(device: Device) { woken += device.id }
        override suspend fun loadDevice(id: String) = stored.firstOrNull { it.id == id }
        override suspend fun createController(device: Device): RemoteController = make(device).also { created += it }
        override suspend fun saveDevice(device: Device) = Unit
        override val backgroundScope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined)
        override suspend fun allDevices() = stored
    }

    private val store = MemoryStore()
    private val updated = mutableListOf<Int>()

    private fun commands(deps: Deps) =
        WidgetCommands(store, deps, OneShotRemote(deps, Dispatchers.Unconfined, stateTimeoutMs = 50), { updated += it }, settleMs = 0)

    @Test
    fun `association puis lecture de l'etat`() = runBlocking {
        val c = commands(Deps(listOf(kodi)) { Ctrl(it) })
        c.bind(7, kodi.id)
        assertEquals(WidgetStatus.LOADING, store.model(7)!!.status)
        assertEquals("TV du salon", store.model(7)!!.deviceName)
        c.refresh(7)
        val m = store.model(7)!!
        assertEquals(WidgetStatus.READY, m.status)
        assertEquals("Film", m.title)
        assertTrue(m.playing && m.canPlayPause && m.canSkip && m.canVolume && m.controllable)
        assertEquals(listOf(7, 7), updated)
    }

    @Test
    fun `lecture pause puis etat relu`() = runBlocking {
        val deps = Deps(listOf(kodi)) { Ctrl(it) }
        val c = commands(deps)
        c.bind(1, kodi.id)
        c.act(1, WidgetAction.PLAY_PAUSE)
        assertFalse(store.model(1)!!.playing)
        assertEquals(listOf("key:PLAY_PAUSE"), deps.created.single().calls)
        c.act(1, WidgetAction.NEXT)
        c.act(1, WidgetAction.PREVIOUS)
        c.act(1, WidgetAction.VOLUME_UP)
        c.act(1, WidgetAction.VOLUME_DOWN)
        assertEquals(
            listOf("key:NEXT", "key:PREVIOUS", "key:VOLUME_UP", "key:VOLUME_DOWN"),
            deps.created.drop(1).flatMap { it.calls },
        )
    }

    @Test
    fun `volume par pas sans touche volume`() = runBlocking {
        val deps = Deps(listOf(kodi)) { Ctrl(it, supportedKeys = setOf(RemoteKey.PLAY_PAUSE), capabilities = setOf(Capability.VOLUME)) }
        val c = commands(deps)
        c.bind(1, kodi.id)
        c.act(1, WidgetAction.VOLUME_UP)
        c.act(1, WidgetAction.VOLUME_DOWN)
        assertEquals(listOf("volume:45", "volume:35"), deps.created.flatMap { it.calls })
        val m = store.model(1)!!
        assertTrue(m.canVolume)
        assertFalse(m.canSkip)
    }

    @Test
    fun `commande non prise en charge, appareil injoignable, reseau interdit`() = runBlocking {
        val deps = Deps(listOf(kodi)) { Ctrl(it, supportedKeys = setOf(RemoteKey.PLAY_PAUSE)) }
        val c = commands(deps)
        c.bind(1, kodi.id)
        c.refresh(1)
        c.act(1, WidgetAction.NEXT)
        assertEquals(WidgetStatus.ERROR, store.model(1)!!.status)
        // Derniers titres conservés pendant l'erreur.
        assertEquals("Film", store.model(1)!!.title)
        assertTrue(store.model(1)!!.controllable)

        val off = commands(Deps(listOf(kodi)) { Ctrl(it).apply { failConnect = IllegalStateException("éteint") } })
        off.act(1, WidgetAction.PLAY_PAUSE)
        assertEquals(WidgetStatus.OFFLINE, store.model(1)!!.status)
        assertFalse(store.model(1)!!.controllable)

        val maison = kodi.copy(extras = mapOf(DeviceOptions.WIFI_ONLY to "true"))
        val mobile = Deps(listOf(maison), network = Wifi(null)) { Ctrl(it) }
        commands(mobile).act(1, WidgetAction.PLAY_PAUSE)
        assertEquals(WidgetStatus.NETWORK_BLOCKED, store.model(1)!!.status)
        assertTrue(mobile.created.isEmpty())
    }

    @Test
    fun `widget sans appareil ou appareil supprime`() = runBlocking {
        val deps = Deps(emptyList()) { Ctrl(it) }
        val c = commands(deps)
        c.refresh(3)
        assertEquals(WidgetStatus.NOT_CONFIGURED, store.model(3)!!.status)
        c.bind(3, "absent")
        assertEquals(WidgetStatus.DEVICE_MISSING, store.model(3)!!.status)
        c.refresh(3)
        assertEquals(WidgetStatus.DEVICE_MISSING, store.model(3)!!.status)
        assertTrue(deps.created.isEmpty())
        c.forget(listOf(3))
        assertNull(store.deviceFor(3))
        assertNull(store.model(3))
    }

    @Test
    fun `raccourci et pave sans connexion, reveil, touches`() = runBlocking {
        val withWol = kodi.copy(extras = mapOf(DeviceOptions.WOL_MAC to "AA:BB:CC:DD:EE:FF"))
        val deps = Deps(listOf(withWol)) { Ctrl(it) }
        val woken = deps.woken
        val c = commands(deps)
        c.bind(1, withWol.id)
        c.describe(1)
        assertEquals(WidgetStatus.READY, store.model(1)!!.status)
        assertTrue(store.model(1)!!.canWake)
        c.wake(1)
        assertEquals(listOf("k"), woken)
        assertEquals(WidgetStatus.WAKE_SENT, store.model(1)!!.status)
        c.describe(1)
        assertEquals(WidgetStatus.READY, store.model(1)!!.status)
        // Touches : redessin seulement quand le contenu change.
        val before = updated.size
        c.key(1, RemoteKey.UP)
        val afterFirst = updated.size
        c.key(1, RemoteKey.DOWN)
        assertEquals(afterFirst, updated.size)
        assertTrue(afterFirst >= before)
        c.key(1, RemoteKey.HOME)
        assertEquals(WidgetStatus.ERROR, store.model(1)!!.status)
    }

    @Test
    fun `reveil interdit hors reseau autorise, touche sur appareil injoignable`() = runBlocking {
        val maison = kodi.copy(extras = mapOf(DeviceOptions.WIFI_ONLY to "true", DeviceOptions.WOL_MAC to "AA:BB:CC:DD:EE:FF"))
        val c = commands(Deps(listOf(maison), network = Wifi(null)) { Ctrl(it) })
        c.bind(1, maison.id)
        c.wake(1)
        assertEquals(WidgetStatus.NETWORK_BLOCKED, store.model(1)!!.status)
        val off = commands(Deps(listOf(kodi)) { Ctrl(it).apply { failConnect = IllegalStateException() } })
        off.key(1, RemoteKey.UP)
        assertEquals(WidgetStatus.OFFLINE, store.model(1)!!.status)
        val missing = commands(Deps(emptyList()) { Ctrl(it) })
        missing.key(1, RemoteKey.UP)
        assertEquals(WidgetStatus.DEVICE_MISSING, store.model(1)!!.status)
        missing.wake(1)
        missing.describe(2)
        assertEquals(WidgetStatus.NOT_CONFIGURED, store.model(2)!!.status)
    }

    @Test
    fun `rien en lecture et titres d'episode`() = runBlocking {
        val deps = Deps(listOf(kodi)) { Ctrl(it, state = PlaybackState()) }
        val c = commands(deps)
        c.bind(1, kodi.id)
        c.refresh(1)
        assertNull(store.model(1)!!.title)
        val serie = commands(Deps(listOf(kodi)) { Ctrl(it, state = PlaybackState(title = "Le Retour", seriesTitle = "Dark", season = 2, episode = 5)) })
        serie.refresh(1)
        assertEquals("Dark", store.model(1)!!.title)
        assertEquals("S02E05 · Le Retour", store.model(1)!!.subtitle)
    }
}
