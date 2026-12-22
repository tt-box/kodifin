package io.github.ttbox.kodifin.ui.adb

import io.github.ttbox.kodifin.discovery.NsdBackend
import io.github.ttbox.kodifin.discovery.NsdResolution
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

@OptIn(ExperimentalCoroutinesApi::class)
class AdbServicesTest {
    private class Backend(private val failing: String? = null) : NsdBackend {
        val events = mutableMapOf<String, NsdBackend.Events>()
        var stopped = 0
        override fun startDiscovery(serviceType: String, events: NsdBackend.Events): AutoCloseable {
            if (serviceType == failing) throw IllegalArgumentException("trop de requêtes")
            this.events[serviceType] = events
            return AutoCloseable { stopped++ }
        }
    }

    private class Service(override val name: String, private val port: Int, private var failures: Int = 0) : NsdBackend.Service {
        override fun watch(onUpdate: (NsdResolution) -> Unit, onLost: () -> Unit): AutoCloseable? = null
        override suspend fun resolve(): NsdResolution? =
            if (failures-- > 0) null else NsdResolution(name, listOf(InetAddress.getByName("192.168.1.20")), port)
    }

    private fun TestScope.collect(backend: Backend): List<List<AdbService>> {
        val seen = mutableListOf<List<AdbService>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { adbServices(backend).collect { seen += it } }
        runCurrent()
        return seen
    }

    @Test
    fun `services d'appairage et de connexion réunis, puis retirés`() = runTest {
        val backend = Backend()
        val seen = collect(backend)
        assertEquals(emptyList<AdbService>(), seen.last())
        backend.events.getValue(AdbServiceTypes.CONNECT).found(Service("tv", 5555))
        backend.events.getValue(AdbServiceTypes.PAIRING).found(Service("tv", 37000))
        runCurrent()
        val pairing = AdbService(AdbServiceTypes.PAIRING, "tv", "192.168.1.20", 37000)
        val connect = AdbService(AdbServiceTypes.CONNECT, "tv", "192.168.1.20", 5555)
        assertEquals(listOf(pairing, connect), seen.last())
        backend.events.getValue(AdbServiceTypes.PAIRING).lost("tv")
        runCurrent()
        assertEquals(listOf(connect), seen.last())
    }

    @Test
    fun `une résolution échouée est retentée`() = runTest {
        val backend = Backend()
        val seen = collect(backend)
        backend.events.getValue(AdbServiceTypes.PAIRING).found(Service("tv", 37000, failures = 1))
        runCurrent()
        assertTrue(seen.last().isEmpty())
        advanceTimeBy(2_001)
        runCurrent()
        assertEquals(37000, seen.last().single().port)
    }

    @Test
    fun `un type dont la découverte échoue ne retient pas l'autre`() = runTest {
        val backend = Backend(failing = AdbServiceTypes.PAIRING)
        val seen = collect(backend)
        backend.events.getValue(AdbServiceTypes.CONNECT).found(Service("tv", 5555))
        runCurrent()
        assertEquals(5555, seen.last().single().port)
    }
}
