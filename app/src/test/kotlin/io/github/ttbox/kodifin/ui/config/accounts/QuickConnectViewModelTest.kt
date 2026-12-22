package io.github.ttbox.kodifin.ui.config.accounts

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class QuickConnectViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val approval = CompletableDeferred<QuickConnectLogin?>()
    private var cancelled = false

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() {
        store.clear()
        Dispatchers.resetMain()
    }

    /** Même instance d'un appel à l'autre, comme après une rotation. */
    private fun vm() = ViewModelProvider.create(
        store,
        viewModelFactory { initializer { QuickConnectViewModel() } },
    )[QuickConnectViewModel::class]

    private suspend fun request(onState: (QuickConnectState) -> Unit): QuickConnectLogin? {
        onState(QuickConnectState.WaitingForApproval("123456"))
        return try {
            approval.await()
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        }
    }

    @Test
    fun `a request survives the recreation of the screen and gives its login once`() = runTest(dispatcher) {
        vm().start("http://a") { request(it) }
        advanceUntilIdle()
        val vm = vm()
        vm.onTarget("http://a")
        assertEquals(QuickConnectState.WaitingForApproval("123456"), vm.state.value)
        val login = QuickConnectLogin("tok", "u1", "Alice")
        approval.complete(login)
        advanceUntilIdle()
        assertEquals(login, vm.login.value)
        vm.consumeLogin()
        assertNull(vm.login.value)
    }

    @Test
    fun `another address abandons the request`() = runTest(dispatcher) {
        val vm = vm()
        vm.start("http://a") { request(it) }
        advanceUntilIdle()
        vm.onTarget("http://b")
        advanceUntilIdle()
        assertTrue(cancelled)
        assertEquals(QuickConnectState.Idle, vm.state.value)
    }

    @Test
    fun `leaving the screen for good cancels the request`() = runTest(dispatcher) {
        vm().start("http://a") { request(it) }
        advanceUntilIdle()
        store.clear()
        advanceUntilIdle()
        assertTrue(cancelled)
    }
}
