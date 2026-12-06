package io.github.ttbox.kodifin.assistant

import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.connection.NetworkCheck
import io.github.ttbox.kodifin.connection.NetworkGuard
import io.github.ttbox.kodifin.model.CertificatePinMismatchException
import io.github.ttbox.kodifin.model.CertificatePinMissingException
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.HttpStatusException
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.remote.ConnectionFailedException
import io.github.ttbox.kodifin.remote.NetworkBlockedException
import io.github.ttbox.kodifin.text.UiText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

/** Raisons d'échec renvoyées à l'assistant : génériques, sans adresse ni empreinte ni texte serveur. */
class AssistantReasonTest {
    private val ip = "192.168.1.20"
    private val pinA = List(32) { "AB" }.joinToString(":")
    private val pinB = List(32) { "CD" }.joinToString(":")
    private val device = Device("k", "Salon", DeviceKind.KODI, ip, 8080)

    private val errors: List<Throwable> = listOf(
        RemoteException(RemoteError.Unreachable(ip)),
        RemoteException(RemoteError.Interrupted(ip)),
        RemoteException(RemoteError.TlsFailed(ip)),
        RemoteException(RemoteError.ResponseTooLarge(ip, 1024)),
        RemoteException(RemoteError.InvalidAddress("http://$ip:8080")),
        RemoteException(RemoteError.DeviceRefused("Erreur interne sur $ip", "-32602")),
        RemoteException(RemoteError.UnexpectedResponse("Kodi $ip")),
        RemoteException(RemoteError.Http(500), HttpStatusException(500)),
        ConnectException("Failed to connect to /$ip:8080"),
        UnknownHostException("kodi-$ip.local"),
        IOException("unexpected end of stream on http://$ip:8080/..."),
        SSLHandshakeException("Échec").apply { initCause(CertificatePinMismatchException(pinA, pinB)) },
        SSLHandshakeException("Échec").apply { initCause(CertificatePinMissingException()) },
        ConnectionFailedException(device, RemoteException(RemoteError.Unreachable(ip), ConnectException("/$ip:8080"))),
        IllegalStateException("état inattendu pour $ip"),
    )

    @Test
    fun `aucune adresse, empreinte ni texte du serveur ne sort`() {
        for (e in errors) {
            val reason = AssistantCommands.reasonOf(e)
            assertTrue("raison vide pour $e", reason.isNotBlank())
            listOf(ip, "8080", pinA, pinB, "AB:AB", "Erreur interne", "-32602", "Failed", "kodi-", "unexpected end").forEach {
                assertFalse("« $it » dans « $reason » ($e)", it in reason)
            }
        }
    }

    @Test
    fun `libelles selon le type d'erreur`() {
        assertEquals("appareil injoignable", AssistantCommands.reasonOf(RemoteException(RemoteError.Unreachable(ip))))
        assertEquals("rien n'est en cours de lecture", AssistantCommands.reasonOf(RemoteException(RemoteError.NothingPlaying)))
        assertEquals("connexion refusée par l'appareil", AssistantCommands.reasonOf(ConnectException("/$ip:8080")))
        assertEquals("adresse de l'appareil introuvable", AssistantCommands.reasonOf(UnknownHostException("kodi.local")))
        assertEquals("erreur de communication avec l'appareil", AssistantCommands.reasonOf(IllegalStateException(ip)))
        assertTrue("certificat" in AssistantCommands.reasonOf(SSLHandshakeException("x").apply { initCause(CertificatePinMissingException()) }))
    }

    @Test
    fun `refus reseau explique selon la cause`() {
        fun msg(text: UiText) = AssistantCommands.networkBlockedMessage(NetworkBlockedException(device, NetworkCheck.Blocked(text)))
        assertTrue("localisation" in msg(NetworkGuard.NETWORK_UNVERIFIED_NEEDS_LOCATION))
        assertTrue("ne peut pas être vérifié" in msg(NetworkGuard.NETWORK_UNVERIFIED))
        assertTrue("Wi-Fi" in msg(NetworkGuard.WIFI_REQUIRED))
        assertTrue("réseaux Wi-Fi autorisés" in msg(UiText.Res(R.string.sys_network_ssid_not_allowed, "Voisin")))
        assertFalse("Voisin" in msg(UiText.Res(R.string.sys_network_ssid_not_allowed, "Voisin")))
    }
}
