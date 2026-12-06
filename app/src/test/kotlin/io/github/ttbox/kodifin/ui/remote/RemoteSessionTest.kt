package io.github.ttbox.kodifin.ui.remote

import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.text.UiText
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Exécution des commandes : erreurs remontées, sauf celles d'une connexion déjà remplacée. */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteSessionTest {
    private class Ctrl(name: String) : RemoteController {
        override val device = Device(name, name, DeviceKind.KODI, "10.0.0.2")
        override val capabilities = setOf(Capability.NAVIGATION)
        override val supportedKeys = setOf(RemoteKey.SELECT)
        override suspend fun send(key: RemoteKey) = throw RemoteException(RemoteError.Timeout)
    }

    private class Env(scope: TestScope, dispatcher: TestDispatcher) {
        var current: RemoteController? = Ctrl("ancien")
        val messages = Channel<UiText>(Channel.UNLIMITED)
        val closed = mutableListOf<RemoteController>()
        val quits = mutableListOf<Boolean>()
        var allowed = true
        val session = RemoteSession(
            MutableStateFlow(RemoteUiState(connected = true)), messages, scope, dispatcher,
            disconnect = { c, quit -> closed += c; quits += quit },
            networkAllowed = { allowed },
        ) { current }
    }

    @Test
    fun `a failed command is reported`() = runTest {
        val env = Env(this, StandardTestDispatcher(testScheduler))
        env.session.run { it.send(RemoteKey.SELECT) }
        advanceUntilIdle()
        assertEquals(UiText.Res(R.string.error_timeout), env.messages.tryReceive().getOrNull())
    }

    @Test
    fun `a command failing after a reconnection is not reported`() = runTest {
        val env = Env(this, StandardTestDispatcher(testScheduler))
        env.session.run { it.send(RemoteKey.SELECT) }
        // Reconnexion pendant que la commande est en vol : l'ancienne connexion est fermée.
        env.current = Ctrl("nouveau")
        advanceUntilIdle()
        assertNull(env.messages.tryReceive().getOrNull())
    }

    @Test
    fun `a released controller that is not retained is closed at once`() = runTest {
        val env = Env(this, StandardTestDispatcher(testScheduler))
        val c = env.current!!
        env.session.release(c)
        assertEquals(listOf(c), env.closed)
    }

    @Test
    fun `a retained controller is closed only when its last use ends`() = runTest {
        val env = Env(this, StandardTestDispatcher(testScheduler))
        val c = env.current!!
        env.session.retain(c)
        env.session.retain(c)
        env.session.release(c)
        assertEquals(emptyList<RemoteController>(), env.closed)
        env.session.releaseRetained(c)
        assertEquals(emptyList<RemoteController>(), env.closed)
        env.session.releaseRetained(c)
        assertEquals(listOf(c), env.closed)
        // Usage terminé en double : sans effet, pas de seconde fermeture.
        env.session.releaseRetained(c)
        assertEquals(listOf(c), env.closed)
    }

    @Test
    fun `a deferred release keeps whether the user was quitting`() = runTest {
        val env = Env(this, StandardTestDispatcher(testScheduler))
        val c = env.current!!
        env.session.retain(c)
        env.session.release(c)
        env.session.release(c, quit = true)
        env.session.releaseRetained(c)
        assertEquals(listOf(true), env.quits)
        env.session.release(c)
        assertEquals(listOf(true, false), env.quits)
    }

    @Test
    fun `nothing is sent when the network is no longer allowed`() = runTest {
        val env = Env(this, StandardTestDispatcher(testScheduler))
        env.allowed = false
        var sent = false
        env.session.run { sent = true }
        assertNull(env.session.load { sent = true })
        advanceUntilIdle()
        assertEquals(false, sent)
        assertNull(env.messages.tryReceive().getOrNull())
    }

    @Test
    fun `a use ending without release leaves the controller open`() = runTest {
        val env = Env(this, StandardTestDispatcher(testScheduler))
        val c = env.current!!
        env.session.retain(c)
        env.session.releaseRetained(c)
        assertEquals(emptyList<RemoteController>(), env.closed)
        env.session.release(c)
        assertEquals(listOf(c), env.closed)
    }
}
