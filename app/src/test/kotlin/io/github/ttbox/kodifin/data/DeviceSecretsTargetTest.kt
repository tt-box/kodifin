package io.github.ttbox.kodifin.data

import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** La cible à laquelle un secret est rattaché inclut le mode TLS (non vérifié, empreinte). */
class DeviceSecretsTargetTest {
    private val pin = List(32) { "AB" }.joinToString(":")
    private val other = List(32) { "EE" }.joinToString(":")
    private val kodi = Device("k", "K", DeviceKind.KODI, "10.0.0.2", 8443, mapOf("scheme" to "https", "password_enc" to "enc:pw"))
    private val pinned = kodi.copy(extras = kodi.extras + ("tls_insecure" to "true") + ("tls_pin" to pin))

    @Test
    fun `même cible, mode TLS compris`() {
        assertTrue(DeviceSecrets.sameTarget(kodi, kodi.copy(name = "Autre nom", host = "10.0.0.2")))
        assertTrue(DeviceSecrets.sameTarget(pinned, pinned.copy(extras = pinned.extras - "password_enc")))
    }

    @Test
    fun `un changement de mode TLS ou d'empreinte sépare les cibles`() {
        assertFalse("passage en non vérifié", DeviceSecrets.sameTarget(kodi, kodi.copy(extras = kodi.extras + ("tls_insecure" to "true"))))
        assertFalse("ajout d'une empreinte", DeviceSecrets.sameTarget(kodi.copy(extras = kodi.extras + ("tls_insecure" to "true")), pinned))
        assertFalse("autre empreinte", DeviceSecrets.sameTarget(pinned, pinned.copy(extras = pinned.extras + ("tls_pin" to other))))
        assertFalse("retour en vérifié", DeviceSecrets.sameTarget(pinned, kodi))
    }
}
