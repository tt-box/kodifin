package io.github.ttbox.kodifin.remote

import io.github.ttbox.kodifin.connection.DeviceOptions
import io.github.ttbox.kodifin.connection.NetworkInfo
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.PersistsCredentials
import io.github.ttbox.kodifin.model.PlaybackState
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.ui.remote.RemoteDependencies
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OneShotRemoteTest {
    private val kodi = Device("k", "Kodi", DeviceKind.KODI, "10.0.0.2")
    private val cast = Device("c", "Cast", DeviceKind.CHROMECAST, "10.0.0.3")

    private class Ctrl(override val device: Device, val state: Flow<PlaybackState> = flowOf(PlaybackState(title = "Film"))) :
        RemoteController, PersistsCredentials {
        val calls = mutableListOf<String>()
        var failConnect: Exception? = null
        var hangConnect: CompletableDeferred<Unit>? = null
        var extras: Map<String, String> = device.extras
        override val supportedKeys: Set<RemoteKey> = emptySet()
        override val capabilities: Set<Capability> = emptySet()
        override suspend fun connect() {
            failConnect?.let { throw it }
            hangConnect?.let {
                it.complete(Unit)
                awaitCancellation()
            }
            calls += "connect"
        }
        override suspend fun disconnect() { calls += "disconnect" }
        override suspend fun send(key: RemoteKey) = Unit
        override suspend fun setVolume(percent: Int) = Unit
        override suspend fun seekTo(positionMs: Long) = Unit
        override suspend fun playUrl(url: String, title: String?) = Unit
        override fun playbackState(): Flow<PlaybackState> = state
        override fun persistableExtras() = extras
    }

    private class Wifi(val ssid: String?) : NetworkInfo {
        override fun isWifiConnected() = ssid != null
        override fun currentSsid() = ssid
        override fun canReadSsid() = true
    }

    private class Deps(
        val stored: List<Device>,
        override val network: NetworkInfo? = null,
        val make: (Device) -> Ctrl = { Ctrl(it) },
    ) : RemoteDependencies {
        val created = mutableListOf<Ctrl>()
        val merged = mutableListOf<Pair<Map<String, String>, Set<String>>>()
        override suspend fun loadDevice(id: String) = stored.firstOrNull { it.id == id }
        override suspend fun createController(device: Device): RemoteController = make(device).also { created += it }
        override suspend fun saveDevice(device: Device) = Unit
        override suspend fun mergeExtras(connected: Device, changed: Map<String, String>, removed: Set<String>) {
            merged += changed to removed
        }
        override val backgroundScope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined)
        override suspend fun allDevices() = stored
    }

    private fun remote(deps: Deps) = OneShotRemote(deps, Dispatchers.Unconfined, stateTimeoutMs = 50)

    @Test
    fun `connexion le temps du bloc, avec la version enregistree, puis deconnexion`() = runBlocking {
        val saved = kodi.copy(extras = mapOf("password" to "secret"))
        val deps = Deps(listOf(saved))
        val seen = remote(deps).use(kodi) { d, _ -> d }
        assertEquals(saved, seen)
        assertEquals(listOf("connect", "disconnect"), deps.created.single().calls)
    }

    @Test
    fun `la session Chromecast reste ouverte`() = runBlocking {
        val deps = Deps(listOf(cast))
        remote(deps).use(cast) { _, _ -> }
        assertEquals(listOf("connect"), deps.created.single().calls)
    }

    @Test
    fun `jeton obtenu a la connexion enregistre`() = runBlocking {
        val jelly = Device("j", "Jellyfin", DeviceKind.JELLYFIN, "10.0.0.4", extras = mapOf("old" to "x", "token" to "t0"))
        val deps = Deps(listOf(jelly)) { Ctrl(it).apply { extras = mapOf("token" to "t1") } }
        remote(deps).use(jelly) { _, _ -> }
        assertEquals(listOf(mapOf("token" to "t1") to setOf("old")), deps.merged)
    }

    @Test
    fun `echec de connexion signale, bloc non execute, erreur du bloc propagee telle quelle`() = runBlocking {
        val boom = IllegalStateException("refus")
        val deps = Deps(listOf(kodi)) { Ctrl(it).apply { failConnect = boom } }
        val e = runCatching { remote(deps).use(kodi) { _, _ -> error("jamais") } }.exceptionOrNull()
        assertTrue(e is ConnectionFailedException)
        assertEquals(boom, e!!.cause)
        val ok = Deps(listOf(kodi))
        val thrown = runCatching { remote(ok).use(kodi) { _, _ -> throw boom } }.exceptionOrNull()
        assertEquals(boom, thrown)
        assertEquals(listOf("connect", "disconnect"), ok.created.single().calls)
    }

    @Test
    fun `restriction reseau, rien n'est cree hors des reseaux autorises`() = runBlocking {
        val maison = kodi.copy(extras = mapOf(DeviceOptions.WIFI_SSIDS to "Maison"))
        val ailleurs = Deps(listOf(maison), network = Wifi("Bureau"))
        val e = runCatching { remote(ailleurs).use(maison) { _, _ -> } }.exceptionOrNull()
        assertEquals(maison, (e as NetworkBlockedException).device)
        assertTrue(runCatching { remote(ailleurs).useUnconnected(maison) { _, _ -> } }.exceptionOrNull() is NetworkBlockedException)
        assertTrue(ailleurs.created.isEmpty())
        val chezMoi = Deps(listOf(maison), network = Wifi("Maison"))
        remote(chezMoi).use(maison) { _, _ -> }
        assertEquals(1, chezMoi.created.size)
    }

    @Test
    fun `restriction reseau inverifiable - bloquee sans interface, rien n'est cree`() = runBlocking {
        val maison = kodi.copy(extras = mapOf(DeviceOptions.WIFI_SSIDS to "Maison"))
        // Wi-Fi connecté mais SSID illisible (localisation refusée ou coupée).
        val illisible = object : NetworkInfo {
            override fun isWifiConnected() = true
            override fun currentSsid(): String? = null
            override fun canReadSsid() = false
        }
        listOf(Deps(listOf(maison), network = illisible), Deps(listOf(maison), network = null)).forEach { deps ->
            val e = runCatching { remote(deps).use(maison) { _, _ -> } }.exceptionOrNull()
            assertTrue(e is NetworkBlockedException)
            assertTrue(runCatching { remote(deps).useUnconnected(maison) { _, _ -> } }.exceptionOrNull() is NetworkBlockedException)
            assertTrue(deps.created.isEmpty())
        }
    }

    @Test
    fun `controleur sans connexion libere apres usage`() = runBlocking {
        val deps = Deps(listOf(kodi))
        remote(deps).useUnconnected(kodi) { _, _ -> }
        assertEquals(listOf("disconnect"), deps.created.single().calls)
    }

    @Test
    fun `etat de lecture borne dans le temps`() = runBlocking {
        val r = remote(Deps(emptyList()))
        assertEquals("Film", r.playbackState(Ctrl(kodi))?.title)
        assertNull(r.playbackState(Ctrl(kodi, flow { awaitCancellation() })))
        assertNull(r.playbackState(Ctrl(kodi, flow { throw IllegalStateException() })))
    }

    @Test
    fun `controleur libere si la connexion echoue ou est annulee`() = runBlocking {
        val failing = Deps(listOf(kodi)) { Ctrl(it).apply { failConnect = IllegalStateException("refus") } }
        assertTrue(runCatching { remote(failing).use(kodi) { _, _ -> } }.exceptionOrNull() is ConnectionFailedException)
        assertEquals(listOf("disconnect"), failing.created.single().calls)

        val started = CompletableDeferred<Unit>()
        val hanging = Deps(listOf(kodi)) { Ctrl(it).apply { hangConnect = started } }
        val job = launch(start = CoroutineStart.UNDISPATCHED) { remote(hanging).use(kodi) { _, _ -> } }
        started.await()
        job.cancelAndJoin()
        assertEquals(listOf("disconnect"), hanging.created.single().calls)
    }

    @Test
    fun `connexion refermee meme si la coroutine est annulee pendant le bloc`() = runBlocking {
        val deps = Deps(listOf(kodi))
        val inBlock = CompletableDeferred<Unit>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            remote(deps).use(kodi) { _, _ ->
                inBlock.complete(Unit)
                awaitCancellation()
            }
        }
        inBlock.await()
        job.cancelAndJoin()
        assertEquals(listOf("connect", "disconnect"), deps.created.single().calls)
    }

    @Test
    fun `etat de lecture - l'annulation de l'appelant n'est pas avalee`() = runBlocking {
        val r = remote(Deps(emptyList()))
        val waiting = CompletableDeferred<Unit>()
        var result: Result<PlaybackState?>? = null
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            result = runCatching { r.playbackState(Ctrl(kodi, flow { waiting.complete(Unit); awaitCancellation() })) }
        }
        waiting.await()
        job.cancelAndJoin()
        // Avalée, l'annulation rendrait `null` comme un simple délai dépassé.
        assertTrue(result!!.exceptionOrNull() is kotlinx.coroutines.CancellationException)
    }
}
