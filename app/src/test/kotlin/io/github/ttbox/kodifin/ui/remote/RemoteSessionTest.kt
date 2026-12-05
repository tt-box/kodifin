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
        val session = RemoteSession(MutableStateFlow(RemoteUiState(connected = true)), messages, scope, dispatcher) { current }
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
}
