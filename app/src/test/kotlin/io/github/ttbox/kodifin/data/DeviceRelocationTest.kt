package io.github.ttbox.kodifin.data

import io.github.ttbox.kodifin.discovery.NsdMapping
import io.github.ttbox.kodifin.firetv.DadbShell
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.upnp.UpnpRendererController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DeviceRelocationTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private val secrets = FakeSecretStore()

    @After
    fun tearDown() = scope.cancel()

    private fun repo() = DeviceRepository(testStore(scope, File(tmp.root, "kodifin.preferences_pb")), secrets)

    private fun renderer(host: String, port: Int, name: String = "Enceinte") = Device(
        "UPNP:uuid:1", name, DeviceKind.UPNP_RENDERER, host, port,
        extras = mapOf(UpnpRendererController.EXTRA_LOCATION to "http://$host:$port/desc.xml"),
    )

    private val saved = renderer("10.0.0.5", 1400, "Salon").let { it.copy(extras = it.extras + ("wifi_only" to "true")) }

    private fun tv(host: String, port: Int, vararg extras: Pair<String, String>) =
        Device("FIRE_TV:$host:$port", "TV", DeviceKind.FIRE_TV, host, port, mapOf(*extras))

    @Test
    fun `a new port on the same ip is followed silently, name and settings are kept`() = runBlocking {
        val repo = repo()
        repo.save(saved)
        repo.followPorts(listOf(renderer("10.0.0.5", 1500)))
        val now = repo.saved.first().single()
        assertEquals(1500, now.port)
        assertEquals("http://10.0.0.5:1500/desc.xml", now.extras[UpnpRendererController.EXTRA_LOCATION])
        assertEquals("Salon", now.name)
        assertEquals("true", now.extras["wifi_only"])
    }

    @Test
    fun `another ip announcing the same id is only adopted on request`() = runBlocking {
        val repo = repo()
        repo.save(saved)
        val found = renderer("10.0.0.9", 1400)
        repo.followPorts(listOf(found))
        assertEquals(listOf(saved), repo.saved.first())
        assertTrue(repo.relocate(found))
        val now = repo.saved.first().single()
        assertEquals("10.0.0.9", now.host)
        assertEquals("http://10.0.0.9:1400/desc.xml", now.extras[UpnpRendererController.EXTRA_LOCATION])
        assertEquals("Salon", now.name)
        assertEquals("true", now.extras["wifi_only"])
    }

    @Test
    fun `an unknown device is not relocated`() = runBlocking {
        val repo = repo()
        assertFalse(repo.relocate(renderer("10.0.0.9", 1400)))
        assertTrue(repo.saved.first().isEmpty())
    }

    @Test
    fun `a device holding a secret never moves`() {
        for (key in DeviceSecrets.SECRET_KEYS) {
            val secret = saved.copy(extras = saved.extras + (key to "x"))
            assertFalse(DeviceRelocation.hasMoved(secret, renderer("10.0.0.9", 1400)))
            assertNull(DeviceRelocation.withCurrentPort(secret, renderer("10.0.0.5", 1500)))
        }
        // Type à identifiants : jamais déplacé, même sans secret enregistré.
        val jelly = Device("j", "Jelly", DeviceKind.JELLYFIN, "10.0.0.4")
        assertFalse(DeviceRelocation.hasMoved(jelly, jelly.copy(host = "10.0.0.9")))
        assertNull(DeviceRelocation.withCurrentPort(jelly, jelly.copy(port = 1)))
    }

    @Test
    fun `a host name or another ip family is not a move`() {
        assertFalse(DeviceRelocation.hasMoved(saved.copy(host = "salon.lan"), renderer("10.0.0.9", 1400)))
        assertFalse(DeviceRelocation.hasMoved(saved, saved.copy(host = "2001:db8::1")))
        assertTrue(DeviceRelocation.hasMoved(saved.copy(host = "2001:db8::2"), saved.copy(host = "2001:db8::1")))
        assertNull(DeviceRelocation.withCurrentPort(saved, saved))
    }

    @Test
    fun `wireless debugging follows the announced tls port of the same television only`() {
        val paired = tv("10.0.0.7", 41234, DadbShell.EXTRA_TLS to "true")
        val announced = tv("10.0.0.7", 5555, NsdMapping.EXTRA_ADB_TLS_PORT to "37155")
        assertEquals(paired.copy(port = 37155), DeviceRelocation.withCurrentPort(paired, announced))
        assertNull(DeviceRelocation.withCurrentPort(paired, tv("10.0.0.8", 5555, NsdMapping.EXTRA_ADB_TLS_PORT to "37155")))
        assertNull(DeviceRelocation.withCurrentPort(paired, tv("10.0.0.7", 5555)))
        // ADB classique : le port 5555 ne dépend pas du débogage sans fil.
        assertNull(DeviceRelocation.withCurrentPort(tv("10.0.0.7", 5555), announced))
    }
}
