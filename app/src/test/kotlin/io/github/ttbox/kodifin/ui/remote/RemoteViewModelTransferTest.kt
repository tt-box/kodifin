package io.github.ttbox.kodifin.ui.remote

import androidx.lifecycle.SavedStateHandle
import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.connection.NetworkInfo
import io.github.ttbox.kodifin.text.UiText
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.ttbox.kodifin.data.LocalShare
import io.github.ttbox.kodifin.data.SharedFile
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.PlaybackState
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.PlaybackTarget
import io.github.ttbox.kodifin.model.SupportsTargets
import io.github.ttbox.kodifin.model.SupportsTransferIn
import io.github.ttbox.kodifin.model.SupportsTransferOut
import io.github.ttbox.kodifin.model.TransferableMedia
import io.github.ttbox.kodifin.upnp.UpnpRendererController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteViewModelTransferTest {
    private val dispatcher = StandardTestDispatcher()
    private val source = Device("src", "Salon", DeviceKind.KODI, "10.0.0.2")
    private val tv = Device("tv", "Chromecast", DeviceKind.CHROMECAST, "10.0.0.5")
    private val dlna = Device("dlna", "Bureau", DeviceKind.UPNP_RENDERER, "10.0.0.6", extras = mapOf(UpnpRendererController.EXTRA_MANUFACTURER to "BubbleUPnP"))
    private val roku = Device("r", "Chambre", DeviceKind.ROKU, "10.0.0.7")
    private val jelly = Device("j", "Thor", DeviceKind.JELLYFIN, "10.0.0.3")

    /** Destination enregistrée limitée au Wi-Fi « Maison » (non listée : relue par son identifiant). */
    private val homeOnly = Device("home", "Grenier", DeviceKind.ROKU, "10.0.0.8", extras = mapOf("wifi_ssids" to "Maison"))

    private object NeighbourWifi : NetworkInfo {
        override fun isWifiConnected() = true
        override fun currentSsid() = "Voisin"
        override fun canReadSsid() = true
    }

    /** Wi-Fi dont le SSID est illisible (localisation coupée). */
    private object LocationOff : NetworkInfo {
        override fun isWifiConnected() = true
        override fun currentSsid(): String? = null
        override fun canReadSsid() = false
    }

    /** Appareil factice : source (transférable) ou cible (lit les adresses, saute). */
    private open class Fake(override val device: Device, var media: TransferableMedia?, val seek: Boolean = true) :
        RemoteController, SupportsTransferOut {
        override val capabilities = buildSet {
            add(Capability.PLAYBACK); add(Capability.PLAY_URL)
            if (seek) add(Capability.SEEK)
        }
        override val supportedKeys = setOf(RemoteKey.STOP)
        val log = mutableListOf<String>()
        var failPlay = false
        var failSeek = false
        var durationMs = 3_600_000L
        /** Lecture qui ne démarre qu'une fois ce signal donné (transfert en cours). */
        var playGate: CompletableDeferred<Unit>? = null
        val playback = MutableStateFlow(PlaybackState(title = "Film", durationMs = 0))
        override suspend fun send(key: RemoteKey) { log += "key:$key" }
        override suspend fun playUrl(url: String, title: String?) {
            playGate?.await()
            if (failPlay) throw RemoteException(RemoteError.DeviceRefused("Format refusé"))
            log += "play:$url|$title"
            playback.value = PlaybackState(title = title, durationMs = durationMs)
        }
        override suspend fun seekTo(positionMs: Long) {
            if (failSeek) throw RemoteException(RemoteError.DeviceRefused("Saut refusé"))
            log += "seek:$positionMs"
        }
        override fun playbackState(): Flow<PlaybackState> = playback
        /** Déconnexion qui ne rend jamais la main (appareil muet). */
        var hangOnDisconnect = false
        override suspend fun disconnect() {
            if (hangOnDisconnect) awaitCancellation()
            log += "disconnect"
        }
        var mediaFailure: Exception? = null
        override suspend fun currentMedia(): TransferableMedia? {
            mediaFailure?.let { throw it }
            return media
        }
    }

    /** Serveur Jellyfin factice : sessions (cibles) et reprise d'un élément sur l'une d'elles. */
    private class Server(device: Device, media: TransferableMedia?) : Fake(device, media), SupportsTargets, SupportsTransferIn {
        override suspend fun targets() = listOf(
            PlaybackTarget("phone", "Jellyfin Android – Pixel"),
            PlaybackTarget("tv", "Jellyfin Tizen – TV"),
        )
        override var currentTargetId: String? = "phone"
        override suspend fun selectTarget(id: String) { log += "select:$id"; currentTargetId = id }
        /** Reprise qui n'aboutit qu'une fois ce signal donné (transfert en cours). */
        var resumeGate: CompletableDeferred<Unit>? = null
        override suspend fun resume(media: TransferableMedia, targetId: String) {
            resumeGate?.await()
            log += "resume:${media.itemId}@${media.positionMs}>$targetId"
        }
    }

    private class Share : LocalShare {
        val shared = mutableListOf<String>()
        val unshared = mutableListOf<String>()
        override val sharing = MutableStateFlow(false)
        override suspend fun share(uri: String): SharedFile {
            shared += uri
            sharing.value = true
            return SharedFile("http://10.0.0.9:4000/m/abc/vacances.mp4", "vacances")
        }
        override fun unshare(file: SharedFile) {
            unshared += file.url
            sharing.value = false
        }
        override fun stop() { sharing.value = false }
    }

    private inner class Deps(
        private val scope: CoroutineScope,
        val media: TransferableMedia?,
        val from: Device = source,
        override val network: NetworkInfo? = null,
    ) : RemoteDependencies {
        val created = mutableMapOf<String, Fake>()
        val share = Share()
        var hangOnDisconnect = false
        var playGate: CompletableDeferred<Unit>? = null
        var configureTarget: (Fake) -> Unit = {}
        override suspend fun loadDevice(id: String) = listOf(source, tv, dlna, roku, jelly, homeOnly).firstOrNull { it.id == id }
        override suspend fun createController(device: Device): RemoteController {
            val m = if (device.id == from.id) media else null
            val c = if (device.kind == DeviceKind.JELLYFIN) Server(device, m) else Fake(device, m, seek = device.kind != DeviceKind.ROKU)
            c.hangOnDisconnect = hangOnDisconnect && device.id != from.id
            if (device.id != from.id) {
                c.playGate = playGate
                configureTarget(c)
            }
            return c.also { created[device.id] = it }
        }
        val saved = mutableListOf<Device>()
        override suspend fun saveDevice(device: Device) { saved += device }
        override val backgroundScope: CoroutineScope get() = scope
        override suspend fun allDevices() = listOf(source, tv, dlna, roku, jelly)
        override val localShare: LocalShare get() = share
        override fun discover() = flowOf(listOf(Device("cc-new", "Nouveau", DeviceKind.CHROMECAST, "10.0.0.80"), tv))
    }

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private class Env(val vm: RemoteViewModel, val deps: RemoteViewModelTransferTest.Deps, val store: ViewModelStore, val messages: List<UiText>)

    private fun TestScope.connected(media: TransferableMedia?, from: Device = source, network: NetworkInfo? = null): Env {
        val deps = Deps(this, media, from, network)
        val store = ViewModelStore()
        val vm = ViewModelProvider.create(
            store,
            viewModelFactory { initializer { RemoteViewModel(deps, from.id, null, SavedStateHandle(), dispatcher) } },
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

    private val film = TransferableMedia("http://kodi/vfs/film.mkv", "Film", positionMs = 600_000, transcodedUrl = "http://srv/conv.mp4")

    @Test
    fun `targets exclude the source and devices that cannot play urls, bubble first`() {
        val targets = transferTargets(listOf(source, tv, dlna, roku, jelly), source.id)
        assertEquals(listOf("dlna", "r", "tv"), targets.map { it.device.id })
        assertTrue(targets.first().bubble)
        assertFalse(targets[1].bubble || targets[2].bubble)
    }

    @Test
    fun `other sessions of the source server come first, named after the saved remote that pins them`() {
        val pinned = Device("j2", "TV salon", DeviceKind.JELLYFIN, "10.0.0.3", extras = mapOf("sessionId" to "tv"))
        val other = Device("j3", "Ailleurs", DeviceKind.JELLYFIN, "10.0.0.99", extras = mapOf("sessionId" to "web"))
        val sessions = listOf(PlaybackTarget("phone", "Pixel"), PlaybackTarget("web", "Firefox"), PlaybackTarget("tv", "Tizen"))
        val targets = sessionTargets(jelly, sessions, "phone", listOf(jelly, pinned, other))
        assertEquals(listOf("Firefox", "TV salon"), targets.map { it.name })
        assertEquals(listOf("session:web", "session:tv"), targets.map { it.key })
        assertTrue(targets.all { it.device == jelly })
    }

    @Test
    fun `jellyfin playback is resumed on another session of the same server`() = runTest(dispatcher) {
        val env = connected(film.copy(itemId = "i1"), from = jelly)
        env.vm.transfer.open()
        advanceUntilIdle()
        val targets = env.vm.state.value.transfer.targets
        assertEquals("session:tv", targets.first().key)
        // La session de la TV, puis les 4 appareils qui lisent une adresse (dont le Kodi).
        assertEquals(5, targets.size)
        env.vm.transfer.transferTo("session:tv", transcode = false, stopHere = true)
        advanceUntilIdle()
        // La télécommande suit : la TV devient la cible pilotée, sans changer d'appareil.
        assertEquals(listOf("resume:i1@600000>tv", "key:STOP", "select:tv"), env.deps.created.getValue(jelly.id).log)
        assertEquals("tv", env.vm.state.value.targets.currentId)
        assertEquals(null, env.vm.state.value.transfer.followDeviceId)
        assertTrue(UiText.Res(R.string.remote_transfer_done, "Jellyfin Tizen – TV") in env.messages)
        close(env)
    }

    @Test
    fun `after reconnecting to the same server the new controller follows the resumed session`() = runTest(dispatcher) {
        val env = connected(film.copy(itemId = "i1"), from = jelly)
        val old = env.deps.created.getValue(jelly.id) as Server
        val gate = CompletableDeferred<Unit>()
        old.resumeGate = gate
        env.vm.transfer.open()
        advanceUntilIdle()
        env.vm.transfer.transferTo("session:tv", transcode = false, stopHere = true)
        advanceUntilIdle()
        env.vm.retry()
        advanceUntilIdle()
        val current = env.deps.created.getValue(jelly.id) as Server
        assertTrue(current !== old)
        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse("select:tv" in old.log)
        assertTrue("select:tv" in current.log)
        assertEquals("tv", env.vm.state.value.targets.currentId)
        close(env)
    }

    @Test
    fun `discovered players exclude the source, listed devices and devices that cannot play urls`() {
        val listed = transferTargets(listOf(source, tv, dlna, roku, jelly), source.id)
        val found = listOf(
            Device("cc-salon", "Salon TV", DeviceKind.CHROMECAST, "10.0.0.50"),
            tv.copy(id = "autre-id"), // même Chromecast que l'enregistré (même hôte)
            source.copy(id = "kodi-mdns"),
            Device("jf", "Autre serveur", DeviceKind.JELLYFIN, "10.0.0.60"),
        )
        assertEquals(listOf("cc-salon"), discoveredTargets(found, listed, source.id, source).map { it.device.id })
    }

    @Test
    fun `network search adds players that can then receive the transfer`() = runTest(dispatcher) {
        val env = connected(film)
        env.vm.transfer.open()
        advanceUntilIdle()
        env.vm.transfer.scan()
        advanceUntilIdle()
        val transfer = env.vm.state.value.transfer
        assertFalse(transfer.scanning)
        assertTrue(transfer.scanned)
        assertEquals(listOf("cc-new"), transfer.discovered.map { it.device.id })
        env.vm.transfer.transferTo("cc-new", transcode = false, stopHere = false)
        advanceUntilIdle()
        assertEquals("play:http://kodi/vfs/film.mkv|Film", env.deps.created.getValue("cc-new").log.first())
        assertTrue(UiText.Res(R.string.remote_transfer_done, "Nouveau") in env.messages)
        assertTrue(env.deps.saved.isEmpty())
        close(env)
    }

    @Test
    fun `stopping here on a player found on the network saves it and follows it`() = runTest(dispatcher) {
        val env = connected(film)
        env.vm.transfer.open()
        advanceUntilIdle()
        env.vm.transfer.scan()
        advanceUntilIdle()
        env.vm.transfer.transferTo("cc-new", transcode = false, stopHere = true)
        advanceUntilIdle()
        assertEquals(listOf("cc-new"), env.deps.saved.map { it.id })
        assertEquals("cc-new", env.vm.state.value.transfer.followDeviceId)
        close(env)
    }

    @Test
    fun `transfer resumes at the same position and stops the source`() = runTest(dispatcher) {
        val env = connected(film)
        assertTrue(env.vm.state.value.features.transferOut)
        env.vm.transfer.open()
        advanceUntilIdle()
        val transfer = env.vm.state.value.transfer
        assertTrue(transfer.open)
        assertEquals(film, transfer.media)
        assertEquals(3, transfer.targets.size)

        env.vm.transfer.transferTo(tv.id, transcode = false, stopHere = true)
        advanceUntilIdle()
        val target = env.deps.created.getValue(tv.id)
        assertEquals(listOf("play:http://kodi/vfs/film.mkv|Film", "seek:600000"), target.log)
        assertTrue("key:STOP" in env.deps.created.getValue(source.id).log)
        assertFalse(env.vm.state.value.transfer.open)
        assertTrue(UiText.Res(R.string.remote_transfer_done, "Chromecast") in env.messages)
        // Lecture arrêtée ici : la télécommande du Chromecast est à ouvrir.
        assertEquals(tv.id, env.vm.state.value.transfer.followDeviceId)
        env.vm.transfer.consumeFollow()
        assertEquals(null, env.vm.state.value.transfer.followDeviceId)
        close(env)
    }

    @Test
    fun `switching device during a transfer still stops the source, then releases it`() = runTest(dispatcher) {
        val env = connected(film)
        val gate = CompletableDeferred<Unit>()
        env.deps.playGate = gate
        val old = env.deps.created.getValue(source.id)
        env.vm.transfer.open()
        advanceUntilIdle()
        env.vm.transfer.transferTo(tv.id, transcode = false, stopHere = true)
        advanceUntilIdle()
        // Transfert bloqué sur la destination, la télécommande se reconnecte (nouveau contrôleur).
        env.vm.retry()
        advanceUntilIdle()
        assertTrue(env.vm.state.value.connected)
        assertTrue(env.deps.created.getValue(source.id) !== old)
        // Ancienne connexion gardée ouverte tant que le transfert l'utilise.
        assertFalse("disconnect" in old.log)
        gate.complete(Unit)
        advanceUntilIdle()
        // L'arrêt atteint bien la source, puis sa connexion est fermée.
        assertEquals(listOf("key:STOP", "disconnect"), old.log.filter { it == "key:STOP" || it == "disconnect" })
        assertFalse("key:STOP" in env.deps.created.getValue(source.id).log)
        // Même appareil après la reconnexion : le résultat est annoncé et la destination suivie.
        assertTrue(UiText.Res(R.string.remote_transfer_done, "Chromecast") in env.messages)
        assertEquals(tv.id, env.vm.state.value.transfer.followDeviceId)
        close(env)
    }

    @Test
    fun `a finished transfer does not close the source still driven`() = runTest(dispatcher) {
        val env = connected(film)
        env.vm.transfer.open()
        advanceUntilIdle()
        env.vm.transfer.transferTo(tv.id, transcode = false, stopHere = true)
        advanceUntilIdle()
        val src = env.deps.created.getValue(source.id)
        assertTrue("key:STOP" in src.log)
        assertFalse("disconnect" in src.log)
        close(env)
        assertTrue("disconnect" in src.log)
    }

    @Test
    fun `transcoded transfer starts at the position, target connection is closed`() = runTest(dispatcher) {
        val env = connected(film)
        env.vm.transfer.open()
        advanceUntilIdle()
        env.vm.transfer.transferTo(dlna.id, transcode = true, stopHere = false)
        advanceUntilIdle()
        val target = env.deps.created.getValue(dlna.id)
        assertEquals(listOf("play:http://srv/conv.mp4|Film", "disconnect"), target.log)
        assertFalse("key:STOP" in env.deps.created.getValue(source.id).log)
        assertEquals(null, env.vm.state.value.transfer.followDeviceId)
        close(env)
    }

    @Test
    fun `target without seek starts from the beginning`() = runTest(dispatcher) {
        val env = connected(film)
        env.vm.transfer.open()
        advanceUntilIdle()
        env.vm.transfer.transferTo(roku.id, transcode = false, stopHere = false)
        advanceUntilIdle()
        assertEquals(listOf("play:http://kodi/vfs/film.mkv|Film", "disconnect"), env.deps.created.getValue(roku.id).log)
        close(env)
    }

    @Test
    fun `a refused seek does not fail the transfer, the source is stopped`() = runTest(dispatcher) {
        val env = connected(film)
        env.deps.configureTarget = { it.failSeek = true }
        env.vm.transfer.open()
        advanceUntilIdle()
        env.vm.transfer.transferTo(tv.id, transcode = false, stopHere = true)
        advanceUntilIdle()
        assertTrue("key:STOP" in env.deps.created.getValue(source.id).log)
        assertEquals(listOf<UiText>(UiText.Res(R.string.remote_transfer_done, "Chromecast")), env.messages)
        close(env)
    }

    @Test
    fun `no seek is sent when the duration stays unknown`() = runTest(dispatcher) {
        val env = connected(film)
        env.deps.configureTarget = { it.durationMs = 0 }
        env.vm.transfer.open()
        advanceUntilIdle()
        env.vm.transfer.transferTo(tv.id, transcode = false, stopHere = true)
        advanceUntilIdle()
        assertEquals(listOf("play:http://kodi/vfs/film.mkv|Film"), env.deps.created.getValue(tv.id).log)
        assertTrue("key:STOP" in env.deps.created.getValue(source.id).log)
        close(env)
    }

    @Test
    fun `failed transfer keeps the dialog and explains`() = runTest(dispatcher) {
        val env = connected(film)
        env.vm.transfer.open()
        advanceUntilIdle()
        env.vm.transfer.transferTo("absent", transcode = false, stopHere = true)
        advanceUntilIdle()
        assertTrue(env.vm.state.value.transfer.open)
        assertFalse(env.vm.state.value.transfer.busy)
        assertEquals(UiText.Res(R.string.remote_device_not_found), env.vm.state.value.transfer.error)
        assertFalse(UiText.Res(R.string.remote_device_not_found) in env.messages)
        env.vm.transfer.close()
        assertFalse(env.vm.state.value.transfer.open)
        close(env)
    }

    @Test
    fun `a target restricted to another network is never contacted`() = runTest(dispatcher) {
        val env = connected(film, network = NeighbourWifi)
        assertTrue(env.vm.state.value.connected)
        env.vm.transfer.open()
        advanceUntilIdle()
        env.vm.transfer.transferTo(homeOnly.id, transcode = false, stopHere = true)
        advanceUntilIdle()
        // Ni contrôleur créé (identifiants, adresse du média), ni arrêt de la lecture ici.
        assertFalse(homeOnly.id in env.deps.created)
        assertFalse("key:STOP" in env.deps.created.getValue(source.id).log)
        assertEquals(UiText.Res(R.string.sys_network_ssid_not_allowed, "Voisin"), env.vm.state.value.transfer.error)
        assertTrue(env.vm.state.value.transfer.open)
        assertFalse(env.vm.state.value.transfer.busy)
        close(env)
    }

    @Test
    fun `a restricted target is not contacted when the network cannot be verified`() = runTest(dispatcher) {
        val env = connected(film, network = LocationOff)
        assertTrue(env.vm.state.value.connected)
        env.vm.transfer.open()
        advanceUntilIdle()
        env.vm.transfer.transferTo(homeOnly.id, transcode = false, stopHere = true)
        advanceUntilIdle()
        assertFalse(homeOnly.id in env.deps.created)
        assertFalse("key:STOP" in env.deps.created.getValue(source.id).log)
        assertEquals(UiText.Res(R.string.sys_network_unverified_needs_location_blocked), env.vm.state.value.transfer.error)
        close(env)
    }

    @Test
    fun `a target that never closes its connection does not keep the dialog busy`() = runTest(dispatcher) {
        val env = connected(film)
        env.deps.hangOnDisconnect = true
        env.vm.transfer.open()
        advanceUntilIdle()
        env.vm.transfer.transferTo(dlna.id, transcode = false, stopHere = false)
        advanceUntilIdle()
        assertFalse(env.vm.state.value.transfer.busy)
        assertFalse(env.vm.state.value.transfer.open)
        assertTrue(UiText.Res(R.string.remote_transfer_done, "Bureau") in env.messages)
        close(env)
    }

    @Test
    fun `reconnecting closes the dialog and drops its pending loading`() = runTest(dispatcher) {
        val env = connected(film)
        env.vm.transfer.open()
        // Reconnexion avant la fin du chargement : la boîte ne doit pas se rouvrir ensuite.
        env.vm.retry()
        advanceUntilIdle()
        assertTrue(env.vm.state.value.connected)
        assertEquals(TransferState(), env.vm.state.value.transfer)
        close(env)
    }

    @Test
    fun `nothing transferable closes the dialog with a message`() = runTest(dispatcher) {
        val env = connected(null)
        env.vm.transfer.open()
        advanceUntilIdle()
        assertFalse(env.vm.state.value.transfer.open)
        assertTrue(env.messages.toString(), UiText.Res(R.string.remote_transfer_no_media) in env.messages)
        close(env)
    }

    @Test
    fun `unreadable current media gives a single error message`() = runTest(dispatcher) {
        val env = connected(film)
        env.deps.created.getValue(source.id).mediaFailure = RemoteException(RemoteError.Timeout)
        env.vm.transfer.open()
        advanceUntilIdle()
        assertFalse(env.vm.state.value.transfer.open)
        assertEquals(listOf<UiText>(UiText.Res(R.string.error_timeout)), env.messages)
        close(env)
    }

    @Test
    fun `local file is shared then played, and sharing can be stopped`() = runTest(dispatcher) {
        val env = connected(null)
        env.vm.transfer.sendLocalFile("content://docs/42")
        advanceUntilIdle()
        assertEquals(listOf("content://docs/42"), env.deps.share.shared)
        assertTrue(env.vm.state.value.sharing)
        assertEquals(listOf("play:http://10.0.0.9:4000/m/abc/vacances.mp4|vacances"), env.deps.created.getValue(source.id).log)
        assertTrue(env.messages.any { it is UiText.Res && it.id == R.string.remote_file_sent_to && it.args.first() == "vacances" })
        env.vm.transfer.stopSharing()
        advanceUntilIdle()
        assertFalse(env.vm.state.value.sharing)
        assertFalse(env.deps.share.sharing.value)
        close(env)
    }

    @Test
    fun `sharing stopped from the notification is reflected in the state`() = runTest(dispatcher) {
        val env = connected(null)
        env.vm.transfer.sendLocalFile("content://docs/42")
        advanceUntilIdle()
        assertTrue(env.vm.state.value.sharing)
        env.deps.share.stop()
        advanceUntilIdle()
        assertFalse(env.vm.state.value.sharing)
        close(env)
    }

    @Test
    fun `a local file refused by the device is no longer shared`() = runTest(dispatcher) {
        val env = connected(null)
        env.deps.created.getValue(source.id).failPlay = true
        env.vm.transfer.sendLocalFile("content://docs/42")
        advanceUntilIdle()
        assertEquals(listOf("http://10.0.0.9:4000/m/abc/vacances.mp4"), env.deps.share.unshared)
        assertFalse(env.deps.share.sharing.value)
        assertFalse(env.vm.state.value.sharing)
        close(env)
    }
}
