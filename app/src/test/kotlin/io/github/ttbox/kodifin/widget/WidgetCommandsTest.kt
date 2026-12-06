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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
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
        /** Connexion suspendue jusqu'à son achèvement (appareil lent). */
        val connectGate: CompletableDeferred<Unit>? = null,
        /** Envoi d'une touche suspendu jusqu'à son achèvement. */
        val sendGate: CompletableDeferred<Unit>? = null,
    ) : RemoteController {
        val calls = mutableListOf<String>()
        var failConnect: Exception? = null
        override suspend fun connect() {
            connectGate?.await()
            failConnect?.let { throw it }
        }
        override suspend fun disconnect() = Unit
        override suspend fun send(key: RemoteKey) {
            sendGate?.await()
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
        override suspend fun bindings(): Map<Int, String> = devices.toMap()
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

    private var now = 1_000_000L

    private fun commands(deps: Deps, commandTimeoutMs: Long = WidgetCommands.COMMAND_TIMEOUT_MS) = WidgetCommands(
        store, deps, OneShotRemote(deps, Dispatchers.Unconfined, stateTimeoutMs = 50), { updated += it },
        settleMs = 0, commandTimeoutMs = commandTimeoutMs, clock = { now },
    )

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
    fun `etat horodate - nouveau rendu programme a son echeance`() = runBlocking {
        val scheduled = mutableListOf<Pair<Int, Long>>()
        val updater = object : WidgetUpdater {
            override suspend fun update(widgetId: Int) = Unit
            override fun scheduleRender(widgetId: Int, atMillis: Long) { scheduled += widgetId to atMillis }
        }
        val deps = Deps(listOf(kodi)) { Ctrl(it) }
        val c = WidgetCommands(store, deps, OneShotRemote(deps, Dispatchers.Unconfined, stateTimeoutMs = 50), updater, settleMs = 0, clock = { now })
        c.bind(1, kodi.id)
        assertTrue("attente : rien à programmer", scheduled.isEmpty())
        c.refresh(1)
        assertEquals(listOf(1 to now + WidgetUiModel.STALE_AFTER_MS + WidgetCommands.STALE_RENDER_MARGIN_MS), scheduled)
    }

    @Test
    fun `ssid illisible - ni connexion ni reveil`() = runBlocking {
        val maison = kodi.copy(extras = mapOf(DeviceOptions.WIFI_SSIDS to "Maison", DeviceOptions.WOL_MAC to "AA:BB:CC:DD:EE:FF"))
        // Wi-Fi connecté, SSID illisible (localisation refusée) : restriction invérifiable, donc bloquée.
        val illisible = object : NetworkInfo {
            override fun isWifiConnected() = true
            override fun currentSsid(): String? = null
            override fun canReadSsid() = false
        }
        val deps = Deps(listOf(maison), network = illisible) { Ctrl(it) }
        val c = commands(deps)
        c.bind(1, maison.id)
        c.refresh(1)
        assertEquals(WidgetStatus.NETWORK_BLOCKED, store.model(1)!!.status)
        c.wake(1)
        assertEquals(WidgetStatus.NETWORK_BLOCKED, store.model(1)!!.status)
        assertTrue(deps.created.isEmpty())
        assertTrue(deps.woken.isEmpty())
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
        // Widget non associé : rien d'enregistré, il affiche déjà « non configuré ».
        assertNull(store.model(3))
        assertTrue(updated.isEmpty())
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
        assertNull(store.model(2))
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

    @Test
    fun `le raccourci ne garde pas une erreur passee`() = runBlocking {
        val maison = kodi.copy(extras = mapOf(DeviceOptions.WIFI_ONLY to "true", DeviceOptions.WOL_MAC to "AA:BB:CC:DD:EE:FF"))
        val c = commands(Deps(listOf(maison), network = Wifi(null)) { Ctrl(it) })
        c.bind(1, maison.id)
        c.wake(1)
        assertEquals(WidgetStatus.NETWORK_BLOCKED, store.model(1)!!.status)
        c.describe(1)
        assertEquals(WidgetStatus.READY, store.model(1)!!.status)
        val off = commands(Deps(listOf(maison), network = Wifi("Maison")) { Ctrl(it).apply { failConnect = IllegalStateException() } })
        off.key(1, RemoteKey.UP)
        assertEquals(WidgetStatus.OFFLINE, store.model(1)!!.status)
        off.describe(1)
        assertEquals(WidgetStatus.READY, store.model(1)!!.status)
    }

    @Test
    fun `commande bornee quand l'appareil ne repond pas`() = runBlocking {
        val never = CompletableDeferred<Unit>()
        val c = commands(Deps(listOf(kodi)) { Ctrl(it, connectGate = never) }, commandTimeoutMs = 50)
        c.bind(1, kodi.id)
        c.act(1, WidgetAction.PLAY_PAUSE)
        assertEquals(WidgetStatus.OFFLINE, store.model(1)!!.status)
        c.key(1, RemoteKey.UP)
        assertEquals(WidgetStatus.OFFLINE, store.model(1)!!.status)
    }

    @Test
    fun `un widget lent ne bloque pas les autres`() = runBlocking {
        val salon = CompletableDeferred<Unit>()
        val chambre = kodi.copy(id = "c", name = "Chambre")
        val c = commands(Deps(listOf(kodi, chambre)) { Ctrl(it, connectGate = if (it.id == kodi.id) salon else null) })
        c.bind(1, kodi.id)
        c.bind(2, chambre.id)
        val slow = launch(start = CoroutineStart.UNDISPATCHED) { c.refresh(1) }
        withTimeout(5_000) { c.refresh(2) }
        assertEquals(WidgetStatus.READY, store.model(2)!!.status)
        assertEquals(WidgetStatus.LOADING, store.model(1)!!.status)
        salon.complete(Unit)
        slow.join()
        assertEquals(WidgetStatus.READY, store.model(1)!!.status)
    }

    @Test
    fun `appuis du pave abandonnes au-dela de la limite`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val deps = Deps(listOf(kodi)) { Ctrl(it, sendGate = gate) }
        val c = commands(deps)
        c.bind(1, kodi.id)
        val presses = List(5) { launch(start = CoroutineStart.UNDISPATCHED) { c.key(1, RemoteKey.UP) } }
        gate.complete(Unit)
        presses.joinAll()
        assertEquals(WidgetCommands.MAX_PENDING_KEYS, deps.created.sumOf { ctrl -> ctrl.calls.count { it == "key:UP" } })
        // File vidée : un nouvel appui passe.
        c.key(1, RemoteKey.UP)
        assertEquals(WidgetCommands.MAX_PENDING_KEYS + 1, deps.created.sumOf { ctrl -> ctrl.calls.count { it == "key:UP" } })
    }

    @Test
    fun `etat horodate puis perime`() = runBlocking {
        val deps = Deps(listOf(kodi)) { Ctrl(it) }
        val c = commands(deps)
        c.bind(1, kodi.id)
        c.refresh(1)
        val m = store.model(1)!!
        assertEquals(now, m.updatedAt)
        assertFalse(m.isStale(now + 1_000))
        assertTrue(m.isStale(now + WidgetUiModel.STALE_AFTER_MS + 1))
        // Injoignable ensuite : horodatage conservé, mais rien à actualiser à la place de lecture/pause.
        val off = commands(Deps(listOf(kodi)) { Ctrl(it).apply { failConnect = IllegalStateException() } })
        off.refresh(1)
        assertEquals(now, store.model(1)!!.updatedAt)
        assertFalse(store.model(1)!!.isStale(now + WidgetUiModel.STALE_AFTER_MS + 1))
    }

    @Test
    fun `widget oublie pendant une commande - rien n'est publie ensuite`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val deps = Deps(listOf(kodi)) { Ctrl(it, connectGate = gate) }
        val c = commands(deps)
        c.bind(1, kodi.id)
        val pending = launch(start = CoroutineStart.UNDISPATCHED) { c.refresh(1) }
        val forgotten = launch(start = CoroutineStart.UNDISPATCHED) { c.forget(listOf(1)) }
        // L'oubli attend la fin de la commande en cours.
        assertFalse(forgotten.isCompleted)
        gate.complete(Unit)
        joinAll(pending, forgotten)
        assertNull(store.deviceFor(1))
        assertNull(store.model(1))
        updated.clear()
        c.refresh(1)
        c.key(1, RemoteKey.UP)
        c.wake(1)
        assertNull(store.model(1))
        assertTrue(updated.isEmpty())
    }

    @Test
    fun `configuration - association puis etat ou description`() = runBlocking {
        val c = commands(Deps(listOf(kodi)) { Ctrl(it) })
        c.configure(4, kodi.id, readState = true)
        assertEquals(WidgetStatus.READY, store.model(4)!!.status)
        assertEquals("Film", store.model(4)!!.title)
        c.configure(5, kodi.id, readState = false)
        assertEquals(WidgetStatus.READY, store.model(5)!!.status)
        assertNull(store.model(5)!!.title)
        c.configure(6, "absent", readState = true)
        assertEquals(WidgetStatus.DEVICE_MISSING, store.model(6)!!.status)
    }

    @Test
    fun `renommage, reveil et suppression d'appareil repercutes sur ses widgets`() = runBlocking {
        val chambre = kodi.copy(id = "c", name = "Chambre")
        val deps = Deps(listOf(kodi, chambre)) { Ctrl(it) }
        val c = commands(deps)
        c.bind(1, kodi.id)
        c.refresh(1)
        c.bind(2, kodi.id)
        c.bind(3, chambre.id)
        c.describe(3)
        assertEquals(mapOf(1 to kodi.id, 2 to kodi.id, 3 to chambre.id), store.bindings())

        val devices = MutableStateFlow<List<Device>?>(listOf(kodi, chambre))
        val scope = CoroutineScope(Dispatchers.Unconfined)
        c.followDevices(devices, scope)
        updated.clear()
        val renamed = kodi.copy(name = "Salon", extras = mapOf(DeviceOptions.WOL_MAC to "AA:BB:CC:DD:EE:FF"))
        devices.value = listOf(renamed, chambre)
        assertEquals("Salon", store.model(1)!!.deviceName)
        assertTrue(store.model(1)!!.canWake)
        // Titres et état de lecture conservés, aucune connexion.
        assertEquals("Film", store.model(1)!!.title)
        assertEquals(WidgetStatus.READY, store.model(2)!!.status)
        assertEquals("Salon", store.model(2)!!.deviceName)
        assertEquals(listOf(1, 2), updated.sorted())
        val connections = deps.created.size

        // Autre modification (adresse) : rien à redessiner.
        updated.clear()
        devices.value = listOf(renamed.copy(host = "10.0.0.9"), chambre)
        assertTrue(updated.isEmpty())

        // Fichier des appareils illisible : ignoré, aucun widget ne passe pour « appareil supprimé ».
        devices.value = null
        assertTrue(updated.isEmpty())
        assertEquals(WidgetStatus.READY, store.model(2)!!.status)
        assertEquals("Film", store.model(1)!!.title)

        devices.value = listOf(chambre)
        assertEquals(WidgetStatus.DEVICE_MISSING, store.model(1)!!.status)
        assertEquals(WidgetStatus.DEVICE_MISSING, store.model(2)!!.status)
        assertEquals(WidgetStatus.READY, store.model(3)!!.status)
        assertEquals(connections, deps.created.size)
        scope.cancel()
    }
}
