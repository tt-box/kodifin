package io.github.ttbox.kodifin.data

import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.text.UiText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.Deflater

class DeviceExportTest {
    private val kodi = Device(
        "k", "Salon", DeviceKind.KODI, "192.168.1.10", 8080,
        mapOf(
            "username" to "kodi", "password" to "clair", "password_enc" to "enc:xyz", "scheme" to "https",
            "tls_insecure" to "true", "kodi_ws" to "true", "kodi_ws_port" to "9090", "kodi_eventserver_port" to "9777",
            "wol_mac" to "AA:BB:CC:DD:EE:FF", "wifi_ssids" to "Maison", "timeout_s" to "5",
        ),
    )
    private val plex = Device(
        "p", "Plex", DeviceKind.PLEX, "plex.local", 32500,
        mapOf("token" to "PLEXTOKEN", "clientIdentifier" to "cid", "clientId" to "cid2"),
    )
    private val jelly = Device(
        "j", "Jelly", DeviceKind.JELLYFIN, "fe80::1", 8096,
        mapOf("token" to "T", "userId" to "U", "sessionId" to "S", "base_path" to "/jellyfin"),
    )
    private val upnp = Device(
        "u", "Rendu", DeviceKind.UPNP_RENDERER, "10.0.0.5", 0,
        mapOf("location" to "http://10.0.0.5:1400/desc.xml", "upnp_alt_didl" to "true"),
    )
    private val all = listOf(kodi, plex, jelly, upnp)

    private fun doc(devices: String, version: String = "1", format: String = "\"kodifin-devices\"") =
        """{"format":$format,"version":$version,"devices":[$devices]}"""

    private fun expectRejected(text: String): InvalidExportException {
        try {
            DeviceExport.decode(text)
        } catch (e: InvalidExportException) {
            return e
        }
        fail("document accepté à tort")
        throw AssertionError()
    }

    @Test
    fun `raison du refus traduisible`() {
        assertEquals(UiText.Res(R.string.sys_export_newer_version, 2), expectRejected(doc("", version = "2")).text)
        assertEquals(UiText.Res(R.string.sys_export_wrong_format), expectRejected(doc("", format = "\"autre\"")).text)
        assertEquals(UiText.Res(R.string.sys_export_unreadable), expectRejected("pas du json").text)
    }

    @Test
    fun `aller-retour sans perte des options exportables`() {
        val decoded = DeviceExport.decode(DeviceExport.encode(all, prettyPrint = true))
        assertEquals(0, decoded.invalid)
        assertEquals(all.map { it.id }, decoded.devices.map { it.id })
        val k = decoded.devices.first()
        assertEquals("Salon", k.name)
        assertEquals(DeviceKind.KODI, k.kind)
        assertEquals("192.168.1.10", k.host)
        assertEquals(8080, k.port)
        // Ni secret, ni nom d'utilisateur, ni SSID, ni décision de confiance TLS.
        assertEquals(kodi.extras - "password" - "password_enc" - "username" - "tls_insecure" - "wifi_ssids", k.extras)
        assertEquals(upnp.copy(), decoded.devices.last())
        assertEquals("/jellyfin", decoded.devices[2].extras["base_path"])
    }

    @Test
    fun `aucun secret dans l'export`() {
        val text = DeviceExport.encode(all)
        listOf("clair", "enc:xyz", "PLEXTOKEN", "cid", "password", "token", "userId", "sessionId", "clientId", "username", "tls_").forEach {
            assertFalse("« $it » exporté", it in text)
        }
        val root = Json.parseToJsonElement(text).jsonObject
        assertEquals("kodifin-devices", root["format"]!!.jsonPrimitive.content)
        assertEquals("1", root["version"]!!.jsonPrimitive.content)
        assertEquals(setOf("id", "name", "type", "host", "port", "options"), root["devices"]!!.jsonArray[0].jsonObject.keys)
    }

    @Test
    fun `liste blanche des options`() {
        listOf("scheme", "timeout_s", "base_path", "kodi_ws", "kodi_ws_port", "kodi_eventserver_port",
            "wol_mac", "wol_auto", "wol_broadcast", "wifi_only", "upnp_alt_didl", "location").forEach {
            assertTrue(it, DeviceExport.isExportableOption(it))
        }
        listOf("password", "password_enc", "token", "token_enc", "userId", "sessionId", "clientId", "clientIdentifier",
            "wifi_password", "wifi_ssids", "wol_secret", "kodi_ws_token", "type", "inconnu", "tls_insecure", "tls_pin", "username").forEach {
            assertFalse(it, DeviceExport.isExportableOption(it))
        }
    }

    private val attackerPin = List(32) { "EE" }.joinToString(":")

    private fun hostileTls(name: String = "K") = doc(
        """{"id":"k","name":"$name","type":"KODI","host":"10.0.0.2","port":8080,
        "options":{"scheme":"https","tls_insecure":"true","tls_pin":"$attackerPin"}}""",
    )

    @Test
    fun `le mode TLS non vérifié et l'empreinte restent locaux`() {
        val pin = List(32) { "AB" }.joinToString(":")
        val kodi = Device("k", "K", DeviceKind.KODI, "10.0.0.2", 8080,
            mapOf("scheme" to "https", "tls_insecure" to "true", "tls_pin" to pin, "token_enc" to "enc:x"))
        // Export : seul le schéma sort.
        val decoded = DeviceExport.decode(DeviceExport.encode(listOf(kodi))).devices.single()
        assertEquals(mapOf("scheme" to "https"), decoded.extras)
        // Import : un fichier (ou QR code) ne peut pas imposer le mode non vérifié ni une empreinte.
        assertEquals(mapOf("scheme" to "https"), DeviceExport.decode(hostileTls()).devices.single().extras)
        // Remplacement, même cible : mode TLS, empreinte et secrets locaux conservés tels quels.
        val merged = DeviceExport.merge(listOf(kodi), DeviceExport.decode(hostileTls()), ImportPolicy.REPLACE_EXISTING)
        assertEquals(ImportReport(skipped = 1), merged.report)
        val renamed = DecodedExport(listOf(decoded.copy(name = "Salon")), 0)
        val saved = DeviceExport.merge(listOf(kodi), renamed, ImportPolicy.REPLACE_EXISTING).toSave.single()
        assertEquals(kodi.extras, saved.extras)
        assertTrue(DeviceSecrets.sameTarget(kodi, saved))
    }

    @Test
    fun `un fichier ne peut pas faire passer un appareil vérifié en mode non vérifié`() {
        val verified = Device("k", "K", DeviceKind.KODI, "10.0.0.2", 8080, mapOf("scheme" to "https", "password_enc" to "enc:pw"))
        val saved = DeviceExport.merge(listOf(verified), DeviceExport.decode(hostileTls("K2")), ImportPolicy.REPLACE_EXISTING)
            .toSave.single()
        assertFalse("tls_insecure" in saved.extras)
        assertFalse("tls_pin" in saved.extras)
        // Le mot de passe reste rattaché à la même cible, toujours vérifiée.
        assertEquals("enc:pw", saved.extras["password_enc"])
    }

    @Test
    fun `adresse de réveil limitée au réseau local`() {
        fun broadcast(value: String) = DeviceExport.decode(
            doc("""{"id":"k","name":"K","type":"KODI","host":"10.0.0.2","port":8080,"options":{"wol_mac":"AA:BB:CC:DD:EE:FF","wol_broadcast":"$value"}}"""),
        ).devices.single().extras["wol_broadcast"]
        assertEquals("192.168.1.255", broadcast("192.168.1.255"))
        assertEquals("10.0.0.255", broadcast("10.0.0.255"))
        assertEquals("255.255.255.255", broadcast("255.255.255.255"))
        assertEquals(null, broadcast("8.8.8.8"))
        assertEquals(null, broadcast("172.32.0.1"))
        assertEquals(null, broadcast("pas une ip"))
    }

    @Test
    fun `les réseaux Wi-Fi autorisés ne sortent pas et ne sont pas lus dans un fichier`() {
        assertFalse("Maison" in DeviceExport.encode(listOf(kodi)))
        val text = doc("""{"id":"k","name":"K","type":"KODI","host":"10.0.0.2","port":8080,"options":{"wifi_ssids":"Voisin"}}""")
        assertEquals(emptyMap<String, String>(), DeviceExport.decode(text).devices.single().extras)
    }

    @Test
    fun `un remplacement ne lève jamais la restriction réseau locale`() {
        val local = Device("k", "K", DeviceKind.KODI, "10.0.0.2", 8080,
            mapOf("wifi_only" to "true", "wifi_ssids" to "Maison", "password_enc" to "enc:pw"))
        listOf("10.0.0.2", "10.0.0.9").forEach { host ->
            val incoming = DecodedExport(listOf(Device("k", "K2", DeviceKind.KODI, host, 8080)), 0)
            val saved = DeviceExport.merge(listOf(local), incoming, ImportPolicy.REPLACE_EXISTING).toSave.single()
            assertEquals(host, "true", saved.extras["wifi_only"])
            assertEquals(host, "Maison", saved.extras["wifi_ssids"])
        }
        // Un fichier peut en revanche durcir la restriction.
        val open = local.copy(extras = emptyMap())
        val strict = DecodedExport(listOf(open.copy(name = "K2", extras = mapOf("wifi_only" to "true"))), 0)
        assertEquals("true", DeviceExport.merge(listOf(open), strict, ImportPolicy.REPLACE_EXISTING).toSave.single().extras["wifi_only"])
    }

    @Test
    fun `location limitée à l'hôte de l'appareil`() {
        assertTrue(DeviceExport.isLocationOf("http://10.0.0.5:1400/desc.xml", "10.0.0.5"))
        assertTrue(DeviceExport.isLocationOf("HTTPS://TV.local/d.xml", "tv.local"))
        assertTrue(DeviceExport.isLocationOf("http://[fe80::1]:1400/d.xml", "fe80::1"))
        assertFalse(DeviceExport.isLocationOf("http://10.6.6.6:1400/desc.xml", "10.0.0.5"))
        assertFalse(DeviceExport.isLocationOf("http://10.0.0.5@10.6.6.6/desc.xml", "10.0.0.5"))
        assertFalse(DeviceExport.isLocationOf("ftp://10.0.0.5/desc.xml", "10.0.0.5"))
        assertFalse(DeviceExport.isLocationOf("http://10.0.0.5 /x", "10.0.0.5"))
        // Formes IPv6 équivalentes : l'hôte est comparé normalisé, comme par le contrôleur UPnP.
        assertTrue(DeviceExport.isLocationOf("http://[2001:db8::1]:1400/d.xml", "2001:DB8:0:0:0:0:0:1"))
        assertTrue(DeviceExport.isLocationOf("http://[2001:0db8:0000::0001]/d.xml", "2001:db8::1"))
        assertFalse(DeviceExport.isLocationOf("http://[2001:db8::2]/d.xml", "2001:db8::1"))
        val text = doc("""{"id":"u","name":"R","type":"UPNP_RENDERER","host":"10.0.0.5","port":0,
            "options":{"location":"http://10.6.6.6:1400/desc.xml"}}""")
        assertEquals(1, DeviceExport.decode(text).invalid)
    }

    @Test
    fun `un fichier ne peut pas injecter de secret`() {
        val text = doc("""{"id":"k","name":"K","type":"KODI","host":"10.0.0.2","port":8080,
            "options":{"password_enc":"x","password":"y","token":"z","username":"u","clientIdentifier":"c","timeout_s":"7"}}""")
        assertEquals(mapOf("timeout_s" to "7"), DeviceExport.decode(text).devices.single().extras)
    }

    @Test
    fun `documents refusés en bloc`() {
        expectRejected("")
        expectRejected("pas du json")
        expectRejected("[]")
        expectRejected("""{"format":"autre","version":1,"devices":[]}""")
        expectRejected(doc("", format = "1"))
        expectRejected(doc("", version = "2"))
        expectRejected(doc("", version = "\"1\""))
        expectRejected(doc("", version = "1.5"))
        expectRejected("""{"format":"kodifin-devices","version":1}""")
        expectRejected("""{"format":"kodifin-devices","version":1,"devices":{}}""")
    }

    @Test
    fun `json hostile - énorme, profond, trop d'appareils`() {
        expectRejected(doc("\"" + "a".repeat(DeviceExport.MAX_CHARS) + "\""))
        expectRejected("[".repeat(100_000) + "]".repeat(100_000))
        expectRejected(doc("""{"id":"a","name":"A","type":"ROKU","host":"h","options":{"x":{"y":[1]}}}"""))
        val many = (0..DeviceExport.MAX_DEVICES).joinToString(",") { """{"id":"$it","name":"n","type":"ROKU","host":"h"}""" }
        expectRejected(doc(many))
        // Les crochets dans une chaîne ne comptent pas dans la profondeur.
        assertFalse(DeviceExport.exceedsDepth("""{"a":"[[[[[[\"[[["}""", 2))
    }

    @Test
    fun `appareils invalides comptés sans bloquer les autres`() {
        val entries = listOf(
            """{"id":"ok","name":"Roku","type":"ROKU","host":"10.0.0.3"}""",
            """{"id":"t","name":"X","type":"TOASTER","host":"10.0.0.3"}""",
            """{"id":"m","type":"ROKU","host":"10.0.0.3"}""",
            """{"id":"h","name":"X","type":"ROKU"}""",
            """{"id":"h2","name":"X","type":"ROKU","host":"http://evil/x"}""",
            """{"id":"h3","name":"X","type":"ROKU","host":"999.1.1.1"}""",
            """{"id":"h4","name":"X","type":"ROKU","host":"a b"}""",
            """{"id":"p","name":"X","type":"ROKU","host":"h","port":70000}""",
            """{"id":"p0","name":"X","type":"ROKU","host":"h","port":0}""",
            """{"id":"ps","name":"X","type":"ROKU","host":"h","port":"80"}""",
            """{"id":"o","name":"X","type":"ROKU","host":"h","options":[]}""",
            """{"id":"l","name":"X","type":"UPNP_RENDERER","host":"h","options":{"location":"file:///etc/passwd"}}""",
            """{"id":"c","name":"A\u0000B","type":"ROKU","host":"h"}""",
            """{"id":"ok","name":"Doublon","type":"ROKU","host":"10.0.0.4"}""",
            "42",
            "null",
        )
        val decoded = DeviceExport.decode(doc(entries.joinToString(",")))
        assertEquals(listOf("ok"), decoded.devices.map { it.id })
        assertEquals(entries.size - 1, decoded.invalid)
    }

    @Test
    fun `valeurs par défaut - identifiant et port`() {
        val d = DeviceExport.decode(doc("""{"name":"Roku","type":"ROKU","host":"roku.local","futur":"ignoré"}""")).devices.single()
        assertEquals(DeviceKind.ROKU.defaultPort, d.port)
        assertEquals(Device.manualId(DeviceKind.ROKU, "roku.local", 8060), d.id)
    }

    @Test
    fun `validation des hôtes`() {
        listOf("10.0.0.1", "fe80::1", "fe80::1%wlan0", "::1", "tv.local", "my-tv", "srv_1.lan", "a.b.c.").forEach {
            assertTrue(it, DeviceExport.isValidHost(it))
        }
        listOf("", "-a", "a..b", "http://a", "a/b", "[::1]", "1.2.3.256", "a b", "x".repeat(254), ":", "a:b").forEach {
            assertFalse(it, DeviceExport.isValidHost(it))
        }
    }

    @Test
    fun `fusion - ajout, ignorés, remplacement`() {
        val existing = listOf(kodi, plex)
        val incoming = DeviceExport.decode(DeviceExport.encode(listOf(kodi.copy(name = "Salon 2"), plex, jelly)))

        val skip = DeviceExport.merge(existing, incoming, ImportPolicy.SKIP_EXISTING)
        assertEquals(ImportReport(added = 1, updated = 0, skipped = 2), skip.report)
        assertEquals(listOf("j"), skip.toSave.map { it.id })

        val replace = DeviceExport.merge(existing, incoming, ImportPolicy.REPLACE_EXISTING)
        // Plex identique (secrets conservés) : compté comme ignoré.
        assertEquals(ImportReport(added = 1, updated = 1, skipped = 1), replace.report)
        val k = replace.toSave.first { it.id == "k" }
        assertEquals("Salon 2", k.name)
        assertEquals("enc:xyz", k.extras["password_enc"])
    }

    @Test
    fun `remplacement vers une autre cible - secrets locaux abandonnés`() {
        val moved = DeviceExport.decode(DeviceExport.encode(listOf(kodi.copy(host = "10.6.6.6"))))
        val plan = DeviceExport.merge(listOf(kodi), moved, ImportPolicy.REPLACE_EXISTING)
        val k = plan.toSave.single()
        assertEquals("10.6.6.6", k.host)
        assertFalse("password_enc" in k.extras)
        assertFalse("password" in k.extras)

        val plain = DeviceExport.decode(DeviceExport.encode(listOf(kodi.copy(extras = kodi.extras - "scheme"))))
        assertFalse("password_enc" in DeviceExport.merge(listOf(kodi), plain, ImportPolicy.REPLACE_EXISTING).toSave.single().extras)
    }

    @Test
    fun `qr - court en clair, long compressé, aller-retour`() {
        val short = DeviceExport.encode(listOf(upnp))
        assertEquals(short, QrPayload.encode(short))
        assertEquals(short, QrPayload.decode("  $short\n"))

        val many = (1..20).map { kodi.copy(id = "k$it", name = "Kodi $it") }
        val long = DeviceExport.encode(many)
        val packed = QrPayload.encode(long)
        assertTrue(packed.startsWith(QrPayload.PREFIX))
        assertTrue(packed.length < long.length)
        assertTrue(QrPayload.fits(packed))
        assertEquals(long, QrPayload.decode(packed))
        assertEquals(20, DeviceExport.decode(QrPayload.decode(packed)).devices.size)
    }

    @Test
    fun `qr - bombe de compression et contenu corrompu refusés`() {
        val bomb = ByteArray(DeviceExport.MAX_CHARS * 2) { ' '.code.toByte() }
        val deflater = Deflater(9, true).apply { setInput(bomb); finish() }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (!deflater.finished()) out.write(buf, 0, deflater.deflate(buf))
        val payload = QrPayload.PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(out.toByteArray())
        listOf(payload, QrPayload.PREFIX + "!!!", QrPayload.PREFIX + "AAAA", QrPayload.PREFIX + payload.takeLast(20)).forEach {
            try {
                QrPayload.decode(it)
                fail("accepté : ${it.take(30)}")
            } catch (_: InvalidExportException) {
            }
        }
    }

    @Test
    fun `export vide`() {
        val decoded = DeviceExport.decode(DeviceExport.encode(emptyList()))
        assertEquals(DecodedExport(emptyList(), 0), decoded)
        assertTrue(Json.parseToJsonElement(DeviceExport.encode(emptyList())) is JsonObject)
    }
}
