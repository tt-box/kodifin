package io.github.ttbox.kodifin.remote

import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.PlaybackState
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.UnsupportedAction
import io.github.ttbox.kodifin.model.UnsupportedActionException
import io.github.ttbox.kodifin.ui.remote.RemoteDependencies
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ControllerPoolTest {
    private val kodi = Device("k", "Kodi", DeviceKind.KODI, "10.0.0.2")
    private val dispatcher = StandardTestDispatcher()

    private class Ctrl(override val device: Device) : RemoteController {
        var connects = 0
        var disconnects = 0
        override val supportedKeys: Set<RemoteKey> = setOf(RemoteKey.UP)
        override val capabilities: Set<Capability> = emptySet()
        override suspend fun connect() { connects++ }
        override suspend fun disconnect() { disconnects++ }
        override suspend fun send(key: RemoteKey) {
            if (key !in supportedKeys) throw UnsupportedActionException(UnsupportedAction.Key(key), device.kind)
            if (key == RemoteKey.UP && device.name == "panne") error("rompue")
        }
        override suspend fun setVolume(percent: Int) = Unit
        override suspend fun seekTo(positionMs: Long) = Unit
        override suspend fun playUrl(url: String, title: String?) = Unit
        override fun playbackState(): Flow<PlaybackState> = emptyFlow()
    }

    private class Deps(var device: Device) : RemoteDependencies {
        val created = mutableListOf<Ctrl>()
        override suspend fun loadDevice(id: String) = device
        override suspend fun createController(device: Device): RemoteController = Ctrl(device).also { created += it }
        override suspend fun saveDevice(device: Device) = Unit
        override val backgroundScope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined)
        override suspend fun allDevices() = listOf(device)
    }

    @Test
    fun `connexion reutilisee entre deux appuis puis refermee apres inactivite`() = runTest(dispatcher) {
        val deps = Deps(kodi)
        val remote = OneShotRemote(deps, dispatcher, keepAliveScope = backgroundScope, keepAliveMs = 1_000)
        remote.use(kodi) { _, c -> c.send(RemoteKey.UP) }
        advanceTimeBy(500)
        remote.use(kodi) { _, c -> c.send(RemoteKey.UP) }
        val c = deps.created.single()
        assertEquals(1, c.connects)
        assertEquals(0, c.disconnects)
        advanceTimeBy(1_500)
        runCurrent()
        assertEquals(1, c.disconnects)
        // Nouvel appui : nouvelle connexion.
        remote.use(kodi) { _, _ -> }
        assertEquals(2, deps.created.size)
        remote.close()
        assertEquals(1, deps.created[1].disconnects)
    }

    @Test
    fun `refus garde la connexion, erreur la referme, appareil modifie en ouvre une autre`() = runTest(dispatcher) {
        val deps = Deps(kodi)
        val remote = OneShotRemote(deps, dispatcher, keepAliveScope = backgroundScope, keepAliveMs = 10_000)
        runCatching { remote.use(kodi) { _, c -> c.send(RemoteKey.HOME) } }
        assertEquals(0, deps.created.single().disconnects)
        // Réglages modifiés : l'ancienne connexion est refermée, une nouvelle est ouverte.
        val renamed = kodi.copy(name = "panne")
        deps.device = renamed
        runCatching { remote.use(renamed) { _, c -> c.send(RemoteKey.UP) } }
        assertEquals(1, deps.created[0].disconnects)
        // Erreur quelconque : connexion refermée, pas remise dans le pool.
        assertEquals(1, deps.created[1].disconnects)
        remote.use(renamed) { _, _ -> }
        assertEquals(3, deps.created.size)
    }

    @Test
    fun `pool vide ou appareil different`() = runTest {
        val released = mutableListOf<String>()
        val pool = ControllerPool(backgroundScope, 1_000) { d, _ -> released += d.name }
        assertNull(pool.take(kodi))
        val c = Ctrl(kodi)
        pool.give(kodi, c)
        pool.give(kodi, c)
        assertEquals(1, pool.size())
        assertSame(c, pool.take(kodi))
        pool.give(kodi, c)
        pool.give(kodi, Ctrl(kodi))
        assertEquals(listOf("Kodi"), released)
        assertNull(pool.take(kodi.copy(port = 1)))
        assertEquals(listOf("Kodi", "Kodi"), released)
        assertEquals(0, pool.size())
    }
}
