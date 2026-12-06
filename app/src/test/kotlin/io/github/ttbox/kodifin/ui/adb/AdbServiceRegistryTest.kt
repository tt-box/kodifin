package io.github.ttbox.kodifin.ui.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AdbServiceRegistryTest {
    private val tv = AdbService(AdbServiceTypes.CONNECT, "tv", "192.168.1.20", 5555)

    @Test
    fun `service résolu ajouté à la liste`() {
        val registry = AdbServiceRegistry()
        val token = registry.found("c/tv")
        assertEquals(listOf(tv), registry.resolved("c/tv", token, tv))
    }

    @Test
    fun `service perdu pendant sa résolution non réinséré`() {
        val registry = AdbServiceRegistry()
        val token = registry.found("c/tv")
        assertNull(registry.lost("c/tv"))
        assertNull(registry.resolved("c/tv", token, tv))
    }

    @Test
    fun `seule la dernière annonce est retenue`() {
        val registry = AdbServiceRegistry()
        val first = registry.found("c/tv")
        registry.lost("c/tv")
        val second = registry.found("c/tv")
        assertNull(registry.resolved("c/tv", first, tv))
        val moved = tv.copy(port = 6666)
        assertEquals(listOf(moved), registry.resolved("c/tv", second, moved))
    }

    @Test
    fun `service perdu après résolution retiré`() {
        val registry = AdbServiceRegistry()
        registry.resolved("c/tv", registry.found("c/tv"), tv)
        assertEquals(emptyList<AdbService>(), registry.lost("c/tv"))
        assertNull(registry.lost("c/tv"))
    }
}
