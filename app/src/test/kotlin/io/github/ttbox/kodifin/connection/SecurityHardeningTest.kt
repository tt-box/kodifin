package io.github.ttbox.kodifin.connection

import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.CertificatePinMissingException
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.UnpinnedTrustManager
import io.github.ttbox.kodifin.model.kodifinHttpClient
import io.github.ttbox.kodifin.text.UiText
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.net.ssl.SSLHandshakeException

/** Mode TLS non vérifié sans empreinte : connexion refusée, diagnostic dédié. */
class UnpinnedTlsTest {
    private val legacy = Device("k", "Kodi", DeviceKind.KODI, "10.0.0.2", 8443, mapOf("scheme" to "https", "tls_insecure" to "true"))

    private class Fake(override val device: Device, val onConnect: suspend () -> Unit) : RemoteController {
        override val capabilities = setOf(Capability.NAVIGATION)
        override val supportedKeys = setOf(RemoteKey.UP)
        override suspend fun connect() = onConnect()
        override suspend fun send(key: RemoteKey) = Unit
    }

    private fun unpinnedFailure() = RemoteException(
        RemoteError.TlsFailed("10.0.0.2"),
        SSLHandshakeException("Échec").apply { initCause(CertificatePinMissingException()) },
    )

    @Test
    fun `un appareil non vérifié sans empreinte n'accepte aucun certificat`() {
        assertNull(DeviceOptions.tlsPin(legacy))
        assertSame(UnpinnedTrustManager, kodifinHttpClient().forDevice(legacy).x509TrustManager)
    }

    @Test
    fun `l'absence d'empreinte a un diagnostic dédié, classé certificat`() {
        val d = diagnose(unpinnedFailure())
        assertEquals(Problem.CERTIFICATE, d.problem)
        assertEquals(UiText.Res(R.string.diag_certificate_untrusted_title), d.title)
        assertEquals(UiText.Res(R.string.diag_certificate_untrusted_advice), d.advice)
    }

    @Test
    fun `le test de connexion joint l'empreinte pour refaire confiance`() = runTest {
        val result = testConnection(legacy, fingerprint = { "AB:CD" }) { Fake(it) { throw unpinnedFailure() } }
        result as ConnectionTestResult.Failure
        assertEquals(Problem.CERTIFICATE, result.problem)
        assertEquals(UiText.Res(R.string.diag_certificate_untrusted_title), result.message)
        assertEquals("AB:CD", result.certificateSha256)
    }
}

/** Garde réseau stricte des chemins sans interface (assistant, widgets). */
class StrictNetworkGuardTest {
    private class Net(val wifi: Boolean, val ssid: String?, val readable: Boolean = true) : NetworkInfo {
        override fun isWifiConnected() = wifi
        override fun currentSsid() = ssid
        override fun canReadSsid() = readable
    }

    private val home = NetworkPolicy(allowedSsids = setOf("Maison"))

    @Test
    fun `SSID illisible bloque en mode strict`() {
        assertEquals(
            NetworkCheck.Blocked(NetworkGuard.NETWORK_UNVERIFIED_NEEDS_LOCATION),
            NetworkGuard.check(home, Net(true, null, readable = false), strict = true),
        )
        assertEquals(NetworkCheck.Blocked(NetworkGuard.NETWORK_UNVERIFIED), NetworkGuard.check(home, Net(true, null), strict = true))
        assertEquals(UiText.Res(R.string.sys_network_unverified_blocked), NetworkGuard.NETWORK_UNVERIFIED)
        assertEquals(UiText.Res(R.string.sys_network_unverified_needs_location_blocked), NetworkGuard.NETWORK_UNVERIFIED_NEEDS_LOCATION)
    }

    @Test
    fun `etat reseau inconnu bloque en mode strict si une restriction existe`() {
        assertEquals(NetworkCheck.Blocked(NetworkGuard.NETWORK_UNVERIFIED), NetworkGuard.check(home, null, strict = true))
        assertEquals(NetworkCheck.Blocked(NetworkGuard.NETWORK_UNVERIFIED), NetworkGuard.check(NetworkPolicy(wifiOnly = true), null, strict = true))
        // Aucune restriction : rien à vérifier.
        assertEquals(NetworkCheck.Allowed(), NetworkGuard.check(NetworkPolicy(), null, strict = true))
    }

    @Test
    fun `verdicts verifiables identiques en mode strict`() {
        assertEquals(NetworkCheck.Allowed(), NetworkGuard.check(home, Net(true, "Maison"), strict = true))
        assertEquals(
            NetworkCheck.Blocked(UiText.Res(R.string.sys_network_ssid_not_allowed, "Voisin")),
            NetworkGuard.check(home, Net(true, "Voisin"), strict = true),
        )
        assertEquals(NetworkCheck.Blocked(NetworkGuard.WIFI_REQUIRED), NetworkGuard.check(home, Net(false, null), strict = true))
        assertEquals(NetworkCheck.Allowed(), NetworkGuard.check(NetworkPolicy(wifiOnly = true), Net(true, null, readable = false), strict = true))
    }

    @Test
    fun `mode interactif inchange - avertissement sans blocage`() {
        assertEquals(
            NetworkCheck.Allowed(UiText.Res(R.string.sys_network_ssid_needs_location)),
            NetworkGuard.check(home, Net(true, null, readable = false)),
        )
        assertEquals(NetworkCheck.Allowed(), NetworkGuard.check(home, null))
    }
}

/** Wake-on-LAN : le paquet magique ne quitte jamais le réseau local. */
class LocalBroadcastTest {
    private val mac = "58:47:CA:7E:0D:48"

    @Test
    fun `adresses locales acceptees, publiques refusees`() {
        listOf("255.255.255.255", "192.168.1.255", "10.255.255.255", "172.16.0.255", "172.31.255.255", "169.254.255.255", "10.0.0.5")
            .forEach { assertTrue(it, DeviceOptions.isLocalBroadcast(it)) }
        listOf("8.8.8.8", "172.32.0.1", "172.15.255.255", "192.169.1.255", "100.64.0.1", "127.0.0.1", "224.0.0.1", "300.1.1.1", "", "nas.local")
            .forEach { assertFalse(it, DeviceOptions.isLocalBroadcast(it)) }
    }

    @Test
    fun `le formulaire refuse une adresse de diffusion publique`() {
        assertEquals(
            UiText.Res(R.string.sys_options_broadcast_not_local),
            DeviceOptions.error(DeviceKind.KODI, AdvancedOptions(wolMac = mac, wolBroadcast = "8.8.8.8")),
        )
        assertNull(DeviceOptions.error(DeviceKind.KODI, AdvancedOptions(wolMac = mac, wolBroadcast = "192.168.1.255")))
    }

    @Test
    fun `une adresse publique enregistree est ignoree au reveil`() {
        val device = Device("k", "Kodi", DeviceKind.KODI, "10.0.0.2", 8080, mapOf("wol_mac" to mac, "wol_broadcast" to "8.8.8.8"))
        assertEquals(DeviceOptions.DEFAULT_BROADCAST, DeviceOptions.wakeTarget(device)?.broadcast)
        val local = device.copy(extras = device.extras + ("wol_broadcast" to "192.168.1.255"))
        assertEquals("192.168.1.255", DeviceOptions.wakeTarget(local)?.broadcast)
    }
}
