package io.github.ttbox.kodifin.ui.remote

import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.MediaEntry
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.SupportsQueue
import io.github.ttbox.kodifin.text.UiText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class QueueFeatureTest {
    private class Ctrl : RemoteController, SupportsQueue {
        override val device = Device("k", "Kodi", DeviceKind.KODI, "10.0.0.2")
        override val capabilities = emptySet<Capability>()
        override val supportedKeys = emptySet<RemoteKey>()
        override suspend fun send(key: RemoteKey) = Unit

        val items = mutableListOf("a", "b", "c", "d")
        val played = mutableListOf<Int>()
        var reads = 0
        var readFailure: Exception? = null
        var removeFailure: Exception? = null
        var removals = 0

        /** Non complété : retrait en cours de traitement. */
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun queue(): List<MediaEntry> {
            reads++
            readFailure?.let { throw it }
            return items.map { MediaEntry(it, it) }
        }
        override suspend fun queuePosition(): Int? = null
        override suspend fun playQueueItem(index: Int) { played += index }
        override suspend fun removeQueueItem(index: Int) {
            removals++
            gate?.await()
            removeFailure?.let { throw it }
            items.removeAt(index)
        }
        override suspend fun clearQueue() = items.clear()
    }

    private class Env(scope: TestScope, dispatcher: TestDispatcher) {
        val ctrl = Ctrl()
        val messages = Channel<UiText>(Channel.UNLIMITED)
        val state = MutableStateFlow(RemoteUiState(connected = true))
        val queue = QueueFeature(RemoteSession(state, messages, scope, dispatcher) { ctrl })
        val shown get() = state.value.queue.items.map { it.id }
    }

    private fun TestScope.env() = Env(this, StandardTestDispatcher(testScheduler)).also {
        it.queue.refresh()
        advanceUntilIdle()
    }

    @Test
    fun `two quick removals only remove the item that was shown`() = runTest {
        val env = env()
        env.queue.remove(0)
        env.queue.remove(0)
        env.queue.play(2)
        advanceUntilIdle()
        assertEquals(listOf("b", "c", "d"), env.shown)
        assertEquals(emptyList<Int>(), env.ctrl.played)
        // File relue : les index sont de nouveau fiables.
        env.queue.remove(0)
        advanceUntilIdle()
        env.queue.play(1)
        advanceUntilIdle()
        assertEquals(listOf("c", "d"), env.shown)
        assertEquals(listOf(1), env.ctrl.played)
    }

    @Test
    fun `a failed removal is reported, the queue is read again and unblocked`() = runTest {
        val env = env()
        env.ctrl.removeFailure = RemoteException(RemoteError.Timeout)
        env.queue.remove(0)
        advanceUntilIdle()
        assertEquals(UiText.Res(R.string.error_timeout), env.messages.tryReceive().getOrNull())
        assertEquals(2, env.ctrl.reads)
        env.ctrl.removeFailure = null
        env.queue.remove(0)
        advanceUntilIdle()
        assertEquals(listOf("b", "c", "d"), env.shown)
    }

    @Test
    fun `after a failed reading, a tap reads the queue again instead of using an old index`() = runTest {
        val env = env()
        env.ctrl.readFailure = RemoteException(RemoteError.Timeout)
        env.queue.remove(0)
        advanceUntilIdle()
        assertEquals(listOf("a", "b", "c", "d"), env.shown)
        env.ctrl.readFailure = null
        env.queue.remove(0)
        advanceUntilIdle()
        assertEquals(1, env.ctrl.removals)
        assertEquals(listOf("b", "c", "d"), env.shown)
        env.queue.remove(0)
        advanceUntilIdle()
        assertEquals(listOf("c", "d"), env.shown)
    }

    @Test
    fun `a reading finished before the removal does not unblock`() = runTest {
        val env = env()
        val gate = CompletableDeferred<Unit>()
        env.ctrl.gate = gate
        env.queue.remove(0)
        runCurrent()
        env.queue.refresh()
        runCurrent()
        env.queue.remove(0)
        runCurrent()
        assertEquals(1, env.ctrl.removals)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("b", "c", "d"), env.shown)
    }

    @Test
    fun `a reconnection forgets the pending removal`() = runTest {
        val env = env()
        val gate = CompletableDeferred<Unit>()
        env.ctrl.gate = gate
        env.queue.remove(0)
        runCurrent()
        env.queue.cancel()
        env.ctrl.gate = null
        env.queue.remove(3)
        advanceUntilIdle()
        assertEquals(listOf("a", "b", "c"), env.shown)
        val reads = env.ctrl.reads
        // L'ancienne commande se termine enfin : ni relecture ni blocage.
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(reads, env.ctrl.reads)
        env.queue.play(0)
        advanceUntilIdle()
        assertEquals(listOf(0), env.ctrl.played)
    }

    @Test
    fun `once disconnected, a tap says so even if the queue was never read again`() = runTest {
        val env = env()
        env.ctrl.readFailure = RemoteException(RemoteError.Timeout)
        env.queue.remove(0)
        advanceUntilIdle()
        env.messages.tryReceive()
        env.state.value = env.state.value.copy(connected = false)
        env.queue.remove(0)
        advanceUntilIdle()
        assertEquals(UiText.Res(R.string.remote_not_connected), env.messages.tryReceive().getOrNull())
        assertNull(env.messages.tryReceive().getOrNull())
        assertEquals(1, env.ctrl.removals)
    }
}
