package io.github.ttbox.kodifin

import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.cash.turbine.test
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.text.UiText
import io.github.ttbox.kodifin.ui.devices.Adoption
import io.github.ttbox.kodifin.ui.devices.DevicesDependencies
import io.github.ttbox.kodifin.ui.devices.DevicesUiState
import io.github.ttbox.kodifin.ui.devices.DevicesViewModel
import io.github.ttbox.kodifin.ui.devices.compactDeviceRow
import io.github.ttbox.kodifin.ui.devices.devicesUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

class DevicesUiStateTest {
    private val saved = Device("k", "Kodi", DeviceKind.KODI, "10.0.0.2")
    private val tv = Device("r", "Roku", DeviceKind.ROKU, "10.0.0.3")

    @Test
    fun `discovery failing after a first result keeps it and stops scanning`() = runTest {
        val discovered = flow {
            emit(listOf(tv))
            throw IOException("multicast perdu")
        }
        val last = devicesUiState(flowOf(listOf(saved)), discovered).toList().last()
        assertEquals(DevicesUiState(saved = listOf(saved), discovered = listOf(tv), scanning = false), last)
    }

    @Test
    fun `discovery that ends normally stops scanning`() = runTest {
        val last = devicesUiState(flowOf(emptyList()), flowOf(listOf(tv))).toList().last()
        assertEquals(listOf(tv), last.discovered)
        assertFalse(last.scanning)
    }

    @Test
    fun `endless discovery stops scanning after the first pass`() = runTest {
        val discovered = MutableStateFlow(emptyList<Device>())
        devicesUiState(flowOf(emptyList()), discovered, scanWindowMs = 1_000).test {
            var done = awaitItem()
            assertTrue(done.scanning)
            while (done.scanning) done = awaitItem()
            assertTrue(done.discovered.isEmpty())
            assertEquals(1_000L, testScheduler.currentTime)
            // Les passages suivants mettent la liste à jour sans relancer l'indicateur.
            discovered.value = listOf(tv)
            assertEquals(DevicesUiState(saved = emptyList(), discovered = listOf(tv), scanning = false), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a saved renderer announced at another ip is offered again, not at another port`() = runTest {
        val renderer = Device("UPNP:uuid:1", "Salon", DeviceKind.UPNP_RENDERER, "10.0.0.5", 1400)
        val moved = renderer.copy(host = "10.0.0.9")
        val states = devicesUiState(flowOf(listOf(renderer)), flowOf(listOf(renderer.copy(port = 1500)), listOf(moved))).toList()
        assertEquals(listOf(moved), states.last().discovered)
        assertTrue(states.none { state -> state.discovered.any { it.port == 1500 } })
    }

    @Test
    fun `saving a discovered device removes it from the discovered list`() = runTest {
        val savedFlow = MutableStateFlow(emptyList<Device>())
        val discovered = MutableStateFlow(listOf(saved, tv))
        devicesUiState(savedFlow, discovered).test {
            var state = awaitItem()
            while (state.discovered.size != 2) state = awaitItem()
            assertTrue(state.scanning)
            savedFlow.value = listOf(saved)
            state = awaitItem()
            assertEquals(listOf(saved), state.saved)
            assertEquals(listOf(tv), state.discovered)
            cancelAndIgnoreRemainingEvents()
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DevicesViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val roku = Device("r", "Roku", DeviceKind.ROKU, "10.0.0.3")
    private val jelly = Device("j", "Jelly", DeviceKind.JELLYFIN, "10.0.0.4")

    private class Deps : DevicesDependencies {
        override val saved = MutableStateFlow(emptyList<Device>())
        val found = MutableStateFlow(emptyList<Device>())
        override fun scan(): Flow<List<Device>> = found
        var writeFailure: Exception? = null
        override suspend fun save(device: Device) {
            writeFailure?.let { throw it }
            saved.value = saved.value.filterNot { it.id == device.id } + device
        }
        val followed = mutableListOf<List<Device>>()
        var followFailure: Exception? = null
        override suspend fun followPorts(found: List<Device>) {
            followed += found
            followFailure?.let { throw it }
        }
        var relocates = false
        override suspend fun relocate(found: Device) = relocates
        override suspend fun delete(id: String) {
            writeFailure?.let { throw it }
            saved.value = saved.value.filterNot { it.id == id }
        }
    }

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() {
        store.clear()
        Dispatchers.resetMain()
    }

    private fun newVm(deps: Deps) = ViewModelProvider.create(
        store,
        viewModelFactory { initializer { DevicesViewModel(deps) } },
    )[DevicesViewModel::class]

    @Test
    fun `saved devices are unknown until they are read`() = runTest(dispatcher) {
        val vm = newVm(Deps())
        assertNull(vm.state.value.saved)
        vm.state.test {
            var state = awaitItem()
            while (state.saved == null) state = awaitItem()
            assertEquals(emptyList<Device>(), state.saved)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `ports are followed at each result and a failed write keeps the discovery running`() = runTest(dispatcher) {
        val deps = Deps().apply {
            found.value = listOf(roku)
            followFailure = IOException("disque plein")
        }
        newVm(deps).state.test {
            var state = awaitItem()
            while (state.discovered.isEmpty()) state = awaitItem()
            assertEquals(listOf(roku), state.discovered)
            assertTrue(state.scanning)
            assertEquals(listOf(listOf(roku)), deps.followed)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `adopting a moved device does not overwrite its settings`() = runTest(dispatcher) {
        val deps = Deps().apply { relocates = true }
        assertEquals(Adoption.SAVED, newVm(deps).adopt(roku))
        assertTrue(deps.saved.value.isEmpty())
    }

    @Test
    fun `a failed write is reported and neither opens nor deletes the device`() = runTest(dispatcher) {
        val deps = Deps().apply { saved.value = listOf(jelly); writeFailure = IOException("disque plein") }
        val vm = newVm(deps)
        val message = UiText.Res(R.string.config_save_failed, UiText.Res(R.string.transfer_error_io_generic))
        vm.messages.test {
            assertEquals(Adoption.FAILED, vm.adopt(roku))
            assertEquals(message, awaitItem())
            vm.delete(jelly)
            assertEquals(message, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(listOf(jelly), deps.saved.value)
    }

    @Test
    fun `row actions move to a menu on phones`() {
        assertTrue(compactDeviceRow(360.dp))
        assertFalse(compactDeviceRow(600.dp))
    }

    @Test
    fun `adopting a device moves it to saved devices`() = runTest(dispatcher) {
        val deps = Deps().apply { found.value = listOf(roku, jelly) }
        val vm = newVm(deps)
        vm.state.test {
            var state = awaitItem()
            while (state.discovered.size != 2) state = awaitItem()
            assertEquals(Adoption.SAVED, vm.adopt(roku))
            state = awaitItem()
            assertEquals(listOf(roku), state.saved)
            assertEquals(listOf(jelly), state.discovered)

            // Jellyfin sans identifiants : configuration requise, rien n'est enregistré.
            assertEquals(Adoption.SETUP_REQUIRED, vm.adopt(jelly))
            vm.delete(roku)
            state = awaitItem()
            assertEquals(emptyList<Device>(), state.saved)
            assertEquals(listOf(roku, jelly), state.discovered)
            cancelAndIgnoreRemainingEvents()
        }
        advanceUntilIdle()
        assertTrue(deps.saved.value.isEmpty())
    }
}
