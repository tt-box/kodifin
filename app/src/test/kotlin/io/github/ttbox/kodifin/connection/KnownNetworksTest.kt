package io.github.ttbox.kodifin.connection

import io.github.ttbox.kodifin.data.AppSettings
import io.github.ttbox.kodifin.data.SettingsStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class KnownNetworksTest {
    private fun ip(literal: String): InetAddress = InetAddress.getByName(literal)

    private val home = NetworkLink(
        gateways = listOf(ip("192.168.1.1"), ip("fe80::1")),
        addresses = listOf(ip("192.168.1.42") to 24, ip("fe80::42") to 64, ip("2001:db8:1:2:aaaa::1") to 64),
        dnsServers = listOf(ip("192.168.1.1"), ip("9.9.9.9")),
        domains = "maison.lan,iot.lan",
    )

    @Test
    fun `bail, adresse IPv6 temporaire et ordre des listes ne changent pas l'empreinte`() {
        val expected = home.fingerprint()
        assertNotNull(expected)
        val later = NetworkLink(
            gateways = home.gateways.reversed(),
            addresses = listOf(
                ip("2001:db8:1:2:bbbb::9") to 64, ip("2001:db8:1:2:aaaa::1") to 64, ip("fe80::77") to 64, ip("192.168.1.107") to 24,
            ),
            dnsServers = home.dnsServers.reversed(),
            domains = "IOT.lan, maison.lan",
        )
        assertEquals(expected, later.fingerprint())
        // Préfixe public renouvelé par le fournisseur d'accès.
        assertEquals(expected, home.copy(addresses = listOf(ip("192.168.1.42") to 24, ip("2a01:e0a:9::1") to 64)).fingerprint())
    }

    @Test
    fun `passerelle, préfixe, DNS et domaine distinguent les réseaux`() {
        val others = listOf(
            home.copy(gateways = listOf(ip("192.168.1.254"), ip("fe80::1"))),
            home.copy(gateways = listOf(ip("192.168.1.1"), ip("fe80::2"))),
            home.copy(addresses = listOf(ip("192.168.2.42") to 24)),
            home.copy(addresses = listOf(ip("192.168.1.42") to 16)),
            home.copy(dnsServers = listOf(ip("192.168.1.1"))),
            home.copy(domains = null),
        )
        others.forEach { assertNotEquals(it.toString(), home.fingerprint(), it.fingerprint()) }
        assertTrue(home.fingerprint()!!.matches(Regex("[0-9a-f]{64}")))
    }

    @Test
    fun `réseau en IPv6 seul reconnu par son préfixe`() {
        fun link(address: String) = NetworkLink(addresses = listOf(ip(address) to 64))
        assertEquals(link("2001:db8:1:2::1").fingerprint(), link("2001:db8:1:2:ffff::9").fingerprint())
        assertNotEquals(link("2001:db8:1:2::1").fingerprint(), link("2001:db8:1:3::1").fingerprint())
    }

    @Test
    fun `sans préfixe exploitable, pas d'empreinte`() {
        assertNull(NetworkLink().fingerprint())
        assertNull(NetworkLink(gateways = home.gateways, addresses = listOf(ip("fe80::42") to 64)).fingerprint())
    }

    private class Store : SettingsStore {
        override val settings = MutableStateFlow(AppSettings())
        var writes = 0
        override suspend fun update(transform: (AppSettings) -> AppSettings) {
            writes++
            settings.value = transform(settings.value)
        }
    }

    private class Net(var link: NetworkLink?) : NetworkInfo {
        override fun isWifiConnected() = link != null
        override fun currentSsid(): String? = null
        override fun canReadSsid() = false
        override fun link() = link
    }

    @Test
    fun `un réseau retenu est reconnu, un autre ou un réseau non identifié jamais`() = runBlocking {
        val store = Store()
        val net = Net(home)
        val known = KnownNetworks(store, net)
        assertFalse(known.isCurrentKnown())
        known.rememberCurrent()
        assertTrue(known.isCurrentKnown())
        known.rememberCurrent()
        assertEquals(1, store.writes)

        net.link = home.copy(domains = "hotel")
        assertFalse(known.isCurrentKnown())
        net.link = null
        known.rememberCurrent()
        assertFalse(known.isCurrentKnown())
        assertFalse(KnownNetworks(store, null).isCurrentKnown())
        assertEquals(1, store.settings.value.knownNetworks.size)
    }

    @Test
    fun `liste bornée, le plus ancien est oublié`() = runBlocking {
        val store = Store()
        val net = Net(home)
        val known = KnownNetworks(store, net)
        known.rememberCurrent()
        fun other(i: Int) = NetworkLink(addresses = listOf(ip("10.0.$i.2") to 24))
        repeat(KnownNetworks.MAX_NETWORKS - 1) { net.link = other(it); known.rememberCurrent() }
        // Revu : redevient le plus récent.
        net.link = home
        known.rememberCurrent()
        net.link = other(200)
        known.rememberCurrent()
        assertEquals(KnownNetworks.MAX_NETWORKS, store.settings.value.knownNetworks.size)
        net.link = home
        assertTrue(known.isCurrentKnown())
        net.link = other(0)
        assertFalse(known.isCurrentKnown())
    }
}
