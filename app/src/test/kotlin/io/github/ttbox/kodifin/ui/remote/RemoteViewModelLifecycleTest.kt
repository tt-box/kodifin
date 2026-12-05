package io.github.ttbox.kodifin.ui.remote

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.PlaybackState
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.RemoteKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.ConnectException

/** Arrière-plan et retour au premier plan : arrêt du suivi, reprise, reconnexion. */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteViewModelLifecycleTest {
    private val dispatcher = StandardTestDispatcher()
    private val kodi = Device("k", "Salon", DeviceKind.KODI, "10.0.0.2")

    private class Ctrl(override val device: Device, val deps: Deps) : RemoteController {
        override val capabilities = setOf(Capability.NAVIGATION, Capability.NOW_PLAYING)
        override val supportedKeys = setOf(RemoteKey.SELECT)
        var disconnects = 0
        override suspend fun connect() {
            deps.connectFailure?.let { throw it() }
        }
        override suspend fun send(key: RemoteKey) = Unit
        override fun playbackState(): Flow<PlaybackState> = deps.playback(this)
        override suspend fun disconnect() {
            disconnects++
        }
    }

    private class Deps(private val scope: CoroutineScope, val device: Device) : RemoteDependencies {
        val controllers = mutableListOf<Ctrl>()
        var connectFailure: (() -> Exception)? = null
        var subscriptions = 0
        var active = 0
        var title = "A"
        var playback: (Ctrl) -> Flow<PlaybackState> = {
            flow {
                subscriptions++
                active++
                try {
                    emit(PlaybackState(title = title, isPlaying = true))
                    awaitCancellation()
                } finally {
                    active--
                }
            }
        }

        override suspend fun loadDevice(id: String): Device? = device.takeIf { it.id == id }
        override suspend fun createController(device: Device): RemoteController = Ctrl(device, this).also { controllers += it }
        override suspend fun saveDevice(device: Device) = Unit
        override suspend fun wake(device: Device) = Unit
        override val backgroundScope: CoroutineScope get() = scope
    }

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private var now = 0L

    private class Env(val vm: RemoteViewModel, val deps: Deps, val store: ViewModelStore)

    private fun TestScope.start(deps: Deps): Env {
        val store = ViewModelStore()
        val vm = ViewModelProvider.create(
            store,
            viewModelFactory {
                initializer {
                    RemoteViewModel(
                        deps, "k", null, SavedStateHandle(), dispatcher,
                        reconnectAfterBackgroundMs = 60_000L, clock = { now },
                    )
                }
            },
        )[RemoteViewModel::class]
        return Env(vm, deps, store)
    }

    private fun TestScope.close(env: Env) {
        env.store.clear()
        advanceUntilIdle()
    }

    @Test
    fun `short background stops then resumes playback with the current state, without reconnecting`() = runTest(dispatcher) {
        val deps = Deps(this, kodi)
        val env = start(deps)
        advanceUntilIdle()
        assertEquals(1, deps.active)
        assertEquals("A", env.vm.state.value.playback?.title)

        env.vm.onBackground()
        advanceUntilIdle()
        assertEquals(0, deps.active)

        // Chaîne changée sur l'appareil pendant l'absence.
        deps.title = "B"
        now += 10_000L
        env.vm.onForeground()
        advanceUntilIdle()
        assertEquals(1, deps.controllers.size)
        assertEquals(1, deps.active)
        assertEquals(2, deps.subscriptions)
        assertEquals("B", env.vm.state.value.playback?.title)
        assertTrue(env.vm.state.value.connected)
        close(env)
    }

    @Test
    fun `long background reconnects from scratch`() = runTest(dispatcher) {
        val deps = Deps(this, kodi)
        val env = start(deps)
        advanceUntilIdle()
        env.vm.onBackground()
        now += 120_000L
        env.vm.onForeground()
        advanceUntilIdle()
        assertEquals(2, deps.controllers.size)
        assertEquals(1, deps.controllers[0].disconnects)
        assertTrue(env.vm.state.value.connected)
        assertEquals(1, deps.active)
        close(env)
    }

    @Test
    fun `foreground without prior background does nothing`() = runTest(dispatcher) {
        val deps = Deps(this, kodi)
        val env = start(deps)
        advanceUntilIdle()
        env.vm.onForeground()
        advanceUntilIdle()
        assertEquals(1, deps.controllers.size)
        assertEquals(1, deps.subscriptions)
        close(env)
    }

    @Test
    fun `connection that ends while in background starts its playback on return`() = runTest(dispatcher) {
        val deps = Deps(this, kodi)
        val env = start(deps)
        env.vm.onBackground()
        advanceUntilIdle()
        assertTrue(env.vm.state.value.connected)
        assertEquals(0, deps.subscriptions)
        now += 1_000L
        env.vm.onForeground()
        advanceUntilIdle()
        assertEquals(1, deps.controllers.size)
        assertEquals(1, deps.active)
        close(env)
    }

    @Test
    fun `transient connection failure is retried on return, a definitive one is not`() = runTest(dispatcher) {
        val deps = Deps(this, kodi).apply { connectFailure = { ConnectException("ECONNREFUSED") } }
        val env = start(deps)
        advanceUntilIdle()
        assertNotNull(env.vm.state.value.connectionError)

        deps.connectFailure = null
        env.vm.onBackground()
        now += 1_000L
        env.vm.onForeground()
        advanceUntilIdle()
        assertTrue(env.vm.state.value.connected)
        assertNull(env.vm.state.value.connectionError)

        val refused = Deps(this, kodi).apply { connectFailure = { RemoteException(RemoteError.CredentialsRejected) } }
        val other = start(refused)
        advanceUntilIdle()
        other.vm.onBackground()
        other.vm.onForeground()
        advanceUntilIdle()
        assertEquals(1, refused.controllers.size)
        assertFalse(other.vm.state.value.connected)
        close(env)
        close(other)
    }

    @Test
    fun `resumed playback that hits a dead link reconnects at once`() = runTest(dispatcher) {
        val deps = Deps(this, kodi)
        val env = start(deps)
        advanceUntilIdle()
        env.vm.onBackground()
        advanceUntilIdle()
        val normal = deps.playback
        deps.playback = { c -> if (c === deps.controllers.first()) flow { throw IOException("socket morte") } else normal(c) }
        now += 5_000L
        env.vm.onForeground()
        advanceUntilIdle()
        assertEquals(2, deps.controllers.size)
        assertTrue(env.vm.state.value.connected)
        assertNull(env.vm.state.value.connectionError)
        assertEquals(1, deps.active)
        close(env)
    }
}
