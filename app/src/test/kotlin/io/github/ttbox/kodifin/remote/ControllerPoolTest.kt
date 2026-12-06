package io.github.ttbox.kodifin.remote

import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.PlaybackState
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
        /** Panne simulée de la connexion gardée (appareil en veille…), levée à l'envoi. */
        var broken: Exception? = null
        override val supportedKeys: Set<RemoteKey> = setOf(RemoteKey.UP)
        override val capabilities: Set<Capability> = emptySet()
        override suspend fun connect() { connects++ }
        override suspend fun disconnect() { disconnects++ }
        override suspend fun send(key: RemoteKey) {
            broken?.let { throw it }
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
        val remote = OneShotRemote(deps, dispatcher, keepAliveScope = backgroundScope, keepAliveMs = 1_000, keepAliveClock = { testScheduler.currentTime })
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
        val remote = OneShotRemote(deps, dispatcher, keepAliveScope = backgroundScope, keepAliveMs = 10_000, keepAliveClock = { testScheduler.currentTime })
        runCatching { remote.use(kodi) { _, c -> c.send(RemoteKey.HOME) } }
        assertEquals(0, deps.created.single().disconnects)
        // Réglages modifiés : la connexion gardée est refermée, une autre est ouverte.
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
        val pool = ControllerPool(backgroundScope, 1_000, { testScheduler.currentTime }) { d, _ -> released += d.name }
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

    @Test
    fun `connexion reprise rompue avant envoi - refermee et commande rejouee une fois sur une connexion neuve`() = runTest(dispatcher) {
        val deps = Deps(kodi)
        val remote = OneShotRemote(deps, dispatcher, keepAliveScope = backgroundScope, keepAliveMs = 10_000, keepAliveClock = { testScheduler.currentTime })
        remote.use(kodi) { _, c -> c.send(RemoteKey.UP) }
        // Appareil devenu injoignable : rien n'a pu lui parvenir, le rejeu est sans risque.
        deps.created.single().broken = RemoteException(RemoteError.Unreachable("10.0.0.2"))
        var attempts = 0
        remote.use(kodi) { _, c ->
            attempts++
            c.send(RemoteKey.UP)
        }
        assertEquals(2, attempts)
        assertEquals(2, deps.created.size)
        assertEquals(1, deps.created[0].disconnects)
        assertEquals(0, deps.created[1].disconnects)
        // Sur une connexion neuve, l'erreur est propagée sans rejeu.
        remote.close()
        attempts = 0
        val thrown = runCatching { remote.use(kodi) { _, _ -> attempts++; error("panne") } }.exceptionOrNull()
        assertTrue(thrown is IllegalStateException)
        assertEquals("connexion neuve non rejouée", 1, attempts)
        assertEquals(3, deps.created.size)
        // Refus de commande sur une connexion reprise : propagé, sans rejeu ni nouvelle connexion.
        remote.use(kodi) { _, _ -> }
        attempts = 0
        runCatching { remote.use(kodi) { _, c -> attempts++; c.send(RemoteKey.HOME) } }
        assertEquals(1, attempts)
        assertEquals(4, deps.created.size)
        remote.close()
    }

    @Test
    fun `delai depasse sur une connexion reprise - commande non rejouee, sauf simple lecture`() = runTest(dispatcher) {
        val deps = Deps(kodi)
        val remote = OneShotRemote(deps, dispatcher, keepAliveScope = backgroundScope, keepAliveMs = 10_000, keepAliveClock = { testScheduler.currentTime })
        remote.use(kodi) { _, _ -> }
        // Réponse jamais arrivée : la commande a pu être appliquée (lecture/pause rejouée l'annulerait).
        deps.created.single().broken = RemoteException(RemoteError.Timeout)
        var attempts = 0
        val thrown = runCatching { remote.use(kodi) { _, c -> attempts++; c.send(RemoteKey.UP) } }.exceptionOrNull()
        assertEquals(RemoteError.Timeout, (thrown as RemoteException).reason)
        assertEquals("commande jamais rejouée", 1, attempts)
        assertEquals(1, deps.created.size)
        assertEquals("connexion douteuse refermée", 1, deps.created[0].disconnects)
        // Simple lecture de l'état (idempotente) : rejouée sur une connexion neuve.
        remote.use(kodi) { _, _ -> }
        deps.created[1].broken = RemoteException(RemoteError.Timeout)
        attempts = 0
        remote.use(kodi, idempotent = true) { _, c -> attempts++; c.send(RemoteKey.UP) }
        assertEquals(2, attempts)
        assertEquals(3, deps.created.size)
        remote.close()
    }

    @Test
    fun `jeton reecrit apres la connexion - la connexion est reutilisee`() = runTest(dispatcher) {
        val jelly = Device("j", "Jellyfin", DeviceKind.JELLYFIN, "10.0.0.4", extras = mapOf("token_enc" to "a"))
        val deps = Deps(jelly)
        val remote = OneShotRemote(deps, dispatcher, keepAliveScope = backgroundScope, keepAliveMs = 10_000, keepAliveClock = { testScheduler.currentTime })
        remote.use(jelly) { _, _ -> }
        // Jeton renouvelé et chiffré à nouveau : même cible, mêmes réglages.
        deps.device = jelly.copy(extras = mapOf("token_enc" to "b", "token" to "t"))
        remote.use(jelly) { _, _ -> }
        assertEquals(1, deps.created.size)
        remote.close()
    }

    @Test
    fun `meme connexion en ignorant seulement les secrets`() {
        val base = kodi.copy(extras = mapOf("password_enc" to "x", "scheme" to "http"))
        assertTrue(ControllerPool.sameConnection(base, base.copy(extras = mapOf("password_enc" to "y", "scheme" to "http"))))
        assertTrue(ControllerPool.sameConnection(base, base.copy(extras = base.extras + ("token" to "t"))))
        assertFalse(ControllerPool.sameConnection(base, base.copy(extras = mapOf("password_enc" to "x", "scheme" to "https"))))
        assertFalse(ControllerPool.sameConnection(base, base.copy(port = 8081)))
        assertFalse(ControllerPool.sameConnection(base, base.copy(extras = base.extras + ("sessionId" to "tv"))))
    }

    @Test
    fun `echeance depassee sans minuteur - connexion perimee refermee a la reprise`() = runTest {
        // Processus gelé ou veille profonde : le minuteur n'a pas tourné, seule l'horloge a avancé.
        var now = 0L
        val released = mutableListOf<String>()
        val pool = ControllerPool(backgroundScope, 1_000, { now }) { d, _ -> released += d.name }
        val c = Ctrl(kodi)
        pool.give(kodi, c)
        now = 999
        assertSame(c, pool.take(kodi))
        pool.give(kodi, c)
        now += 1_000
        assertNull(pool.take(kodi))
        assertEquals(listOf("Kodi"), released)
        assertEquals(0, pool.size())
    }

    @Test
    fun `portee terminee - connexion rendue refermee aussitot`() = runTest {
        val released = mutableListOf<String>()
        val scope = CoroutineScope(kotlinx.coroutines.Job().apply { cancel() })
        val pool = ControllerPool(scope, 1_000, { 0L }) { d, _ -> released += d.name }
        pool.give(kodi, Ctrl(kodi))
        assertEquals(listOf("Kodi"), released)
        assertEquals(0, pool.size())
    }
}
