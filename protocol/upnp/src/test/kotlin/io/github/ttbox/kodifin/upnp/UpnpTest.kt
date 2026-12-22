package io.github.ttbox.kodifin.upnp

import io.github.ttbox.kodifin.model.ControlFeature
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.HttpStatusException
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.RepeatMode
import io.github.ttbox.kodifin.model.UnsupportedActionException
import io.github.ttbox.kodifin.model.SsdpResponse
import io.github.ttbox.kodifin.model.sameHostRedirectsOnly
import io.github.ttbox.kodifin.testing.awaitRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.xml.sax.SAXException
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class UpnpXmlTest {
    private fun assertRefused(xml: String, reason: String) {
        val e = assertThrows(SAXException::class.java) { UpnpXml.parseDocument(xml) }
        assertTrue("motif « $reason » attendu : ${e.message}", e.message!!.contains(reason))
    }

    @Test
    fun `doctype declaring entities is refused whatever its spelling or position`() {
        val xxe = """<?xml version="1.0"?><!DOCTYPE r [<!ENTITY x SYSTEM "file:///etc/hostname">]><root>&x;</root>"""
        assertRefused(xxe, "DOCTYPE")
        assertRefused("""<!doctype r [<!ENTITY a "aaaa"><!ENTITY b "&a;&a;&a;">]><root>&b;</root>""", "DOCTYPE")
        assertRefused("""<!DOCTYPE r [<!ELEMENT r ANY> %ext;]><r/>""", "DOCTYPE")
        assertRefused("""<!DOCTYPE r [ <! ENTITY x "y"> ]><r/>""", "DOCTYPE")
        assertRefused("""<!DOCTYPE a><!DOCTYPE b><a/>""", "DOCTYPE")
        assertRefused("""<root/><!DOCTYPE root>""", "DOCTYPE")
        assertRefused("""<!DOCTYPE root [<!ELEMENT root ANY>""", "DOCTYPE")
        assertRefused("﻿<!DOCTYPE r [<!ENTITY x SYSTEM \"file:///etc/passwd\">]><root>&x;</root>", "DOCTYPE")
    }

    @Test
    fun `doctype without entity declaration is tolerated and never loaded`() {
        assertEquals("root", UpnpXml.parseDocument("""<?xml version="1.0"?><!DOCTYPE root><root><a>1</a></root>""").nodeName)
        // Identifiant externe : la DTD n'est jamais chargée (déclaration retirée avant l'analyse).
        val external = "  \n\t<!DocType root SYSTEM \"http://evil.invalid/x.dtd\">  \n<root/>"
        assertEquals("root", UpnpXml.parseDocument(external).nodeName)
        val plist = """<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd"><plist/>"""
        assertEquals("plist", UpnpXml.parseDocument(plist).nodeName)
        // Sous-ensemble interne sans entité : accepté ; une référence d'entité non déclarée reste une erreur.
        assertEquals("r", UpnpXml.parseDocument("""<!DOCTYPE r [<!ELEMENT r ANY><!ATTLIST r a CDATA "x">]><r/>""").nodeName)
        assertThrows(SAXException::class.java) { UpnpXml.parseDocument("""<!DOCTYPE r><r>&x;</r>""") }
    }

    @Test
    fun `volume range is read from the rendering control scpd`() {
        fun scpd(range: String) = """<?xml version="1.0"?><scpd xmlns="urn:schemas-upnp-org:service-1-0"><serviceStateTable>
            <stateVariable sendEvents="no"><name>Mute</name><dataType>boolean</dataType></stateVariable>
            <stateVariable sendEvents="no"><name>Volume</name><dataType>ui2</dataType>$range</stateVariable>
            </serviceStateTable></scpd>"""
        assertEquals(
            VolumeRange(0, 30, 1),
            UpnpXml.parseVolumeRange(scpd("<allowedValueRange><minimum>0</minimum><maximum>30</maximum></allowedValueRange>")),
        )
        assertEquals(
            VolumeRange(10, 60, 5),
            UpnpXml.parseVolumeRange(scpd("<allowedValueRange><minimum>10</minimum><maximum>60</maximum><step>5</step></allowedValueRange>")),
        )
        assertNull(UpnpXml.parseVolumeRange(scpd("")))
        assertNull(UpnpXml.parseVolumeRange(scpd("<allowedValueRange><minimum>5</minimum><maximum>5</maximum></allowedValueRange>")))
        assertNull(UpnpXml.parseVolumeRange(scpd("<allowedValueRange><minimum>0</minimum><maximum>9</maximum><step>0</step></allowedValueRange>")))
        assertNull(UpnpXml.parseVolumeRange(scpd("<allowedValueRange><minimum>a</minimum><maximum>9</maximum></allowedValueRange>")))
    }

    @Test
    fun `volume range converts percentages both ways`() {
        val small = VolumeRange(0, 30, 1)
        assertEquals(30, small.fromPercent(100))
        assertEquals(15, small.fromPercent(50))
        assertEquals(0, small.fromPercent(-4))
        assertEquals(50, small.toPercent(15))
        assertEquals(100, small.toPercent(99))
        val stepped = VolumeRange(10, 60, 5)
        assertEquals(30, stepped.fromPercent(42)) // 31 aligné sur le pas de 5
        assertEquals(40, stepped.toPercent(30))
        // Un pas de touche avance d'au moins un cran, même sur une plage étroite.
        val narrow = VolumeRange(0, 4, 1)
        assertEquals(3, narrow.adjust(2, 5))
        assertEquals(1, narrow.adjust(2, -5))
        assertEquals(4, narrow.adjust(4, 5))
        assertEquals(17, small.adjust(15, 5))
        assertEquals(VolumeRange(0, 100, 1), VolumeRange.DEFAULT)
    }

    @Test
    fun `scpd url is resolved on the described host only`() {
        val xml = """<root><device><serviceList>
            <service><serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType><controlURL>/rc</controlURL><SCPDURL>rc.xml</SCPDURL></service>
            <service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType><controlURL>/avt</controlURL><SCPDURL>http://203.0.113.9/avt.xml</SCPDURL></service>
            </serviceList></device></root>"""
        val d = UpnpXml.parseDescription(xml, "http://10.0.0.5:1400/xml/desc.xml")
        assertEquals("http://10.0.0.5:1400/xml/rc.xml", d.service(UpnpXml.RENDERING_CONTROL)!!.scpdUrl)
        assertNull(d.service(UpnpXml.AV_TRANSPORT)!!.scpdUrl)
    }

    @Test
    fun `oversized or deeply nested documents are bounded`() {
        assertRefused("<root>" + "a".repeat(UpnpXml.MAX_DOCUMENT_CHARS) + "</root>", "volumineux")
        val deep = "<a>".repeat(UpnpXml.MAX_DEPTH + 1) + "</a>".repeat(UpnpXml.MAX_DEPTH + 1)
        assertRefused(deep, "imbriqué")
        // Éléments vides, commentaires, CDATA et instructions ne comptent pas dans la profondeur.
        val wide = "<?xml version=\"1.0\"?><root>" + "<a/><!-- <b> --><![CDATA[<c><d>]]>".repeat(200) + "</root>"
        assertEquals("root", UpnpXml.parseDocument(wide).nodeName)
        // Un « > » entre guillemets, dans un commentaire ou une instruction ne ferme pas la balise.
        for (open in listOf("<a b=\"/>\">", "<a b='/>'>", "<a><!--></a>-->", "<a><?x ></a>?>")) {
            assertRefused(open.repeat(UpnpXml.MAX_DEPTH + 1) + "</a>".repeat(UpnpXml.MAX_DEPTH + 1), "imbriqué")
        }
        val quoted = "<root>" + "<a b=\"x>\"/>".repeat(200) + "</root>"
        assertEquals("root", UpnpXml.parseDocument(quoted).nodeName)
        val ok = "<a>".repeat(UpnpXml.MAX_DEPTH) + "</a>".repeat(UpnpXml.MAX_DEPTH)
        assertEquals("a", UpnpXml.parseDocument(ok).nodeName)
    }

    private fun desc(urlBase: String = "", vararg controls: String) =
        """<root xmlns="urn:schemas-upnp-org:device-1-0">$urlBase<device><serviceList>""" +
            controls.mapIndexed { i, c ->
                "<service><serviceType>urn:schemas-upnp-org:service:S$i:1</serviceType><controlURL>$c</controlURL></service>"
            }.joinToString("") +
            "</serviceList></device></root>"

    @Test
    fun `url base is honoured and invalid url base falls back to location`() {
        val location = "http://10.0.0.5:1400/d.xml"
        val withBase = UpnpXml.parseDescription(desc("<URLBase>http://10.0.0.5:2869/upnp/</URLBase>", "ctl/avt"), location)
        assertEquals(listOf("http://10.0.0.5:2869/upnp/ctl/avt"), withBase.services.map { it.controlUrl })
        val badBase = UpnpXml.parseDescription(desc("<URLBase>http://</URLBase>", "ctl/avt"), location)
        assertEquals(listOf("http://10.0.0.5:1400/ctl/avt"), badBase.services.map { it.controlUrl })
    }

    @Test
    fun `url base pointing to another host falls back to location`() {
        val location = "http://10.0.0.5:1400/xml/d.xml"
        for (base in listOf("http://203.0.113.9/", "https://evil.example:443/", "//10.0.0.66/", "ftp://10.0.0.5/")) {
            val d = UpnpXml.parseDescription(desc("<URLBase>$base</URLBase>", "ctl"), location)
            assertEquals(base, listOf("http://10.0.0.5:1400/xml/ctl"), d.services.map { it.controlUrl })
        }
    }

    @Test
    fun `control urls must stay on the described host and use http`() {
        val d = UpnpXml.parseDescription(
            desc(
                "",
                "http://203.0.113.9/ctl",
                "//evil.example/ctl",
                "file:///etc/passwd",
                "ftp://10.0.0.5/ctl",
                "javascript:alert(1)",
                "http://10.0.0.5:8080/same-host-other-port",
                "/abs/path",
            ),
            "http://10.0.0.5:1400/d.xml",
        )
        assertEquals(
            listOf("http://10.0.0.5:8080/same-host-other-port", "http://10.0.0.5:1400/abs/path"),
            d.services.map { it.controlUrl },
        )
        assertEquals(listOf("urn:schemas-upnp-org:service:S5:1", "urn:schemas-upnp-org:service:S6:1"), d.services.map { it.serviceType })
    }

    @Test
    fun `invalid location or missing device is a parse error`() {
        val noDevice = assertThrows(SAXException::class.java) { UpnpXml.parseDescription("<root/>", "http://10.0.0.5/d.xml") }
        assertTrue(noDevice.message!!.contains("<device>"))
        val badLocation = assertThrows(SAXException::class.java) { UpnpXml.parseDescription(desc("", "c"), "file:///d.xml") }
        assertTrue(badLocation.message!!.contains("URL de description invalide"))
    }

    @Test
    fun `upnp booleans and didl title`() {
        assertEquals(true, UpnpRendererController.parseUpnpBoolean("True"))
        assertEquals(true, UpnpRendererController.parseUpnpBoolean(" yes "))
        assertEquals(false, UpnpRendererController.parseUpnpBoolean("0"))
        assertEquals(false, UpnpRendererController.parseUpnpBoolean("no"))
        assertNull(UpnpRendererController.parseUpnpBoolean("peut-être"))
        assertNull(UpnpRendererController.parseUpnpBoolean(null))
        val didl = UpnpRendererController.didlMetadata("http://nas/a.wav", "Titre & co")
        assertEquals("Titre & co", UpnpRendererController.didlInfo(didl)?.title)
        assertTrue(didl.contains("http-get:*:audio/wav:*"))
        assertTrue(didl.contains("object.item.audioItem.musicTrack"))
        assertTrue(UpnpRendererController.didlMetadata("http://nas/p.jpg", null).contains("<dc:title>p.jpg</dc:title>"))
        assertNull(UpnpRendererController.didlInfo("NOT_IMPLEMENTED"))
        assertNull(UpnpRendererController.didlInfo(""))
        assertNull(UpnpRendererController.didlInfo("<pas fermé"))
    }

    @Test
    fun `device is built from location and udn, skipped without valid location`() {
        val d = UpnpDeviceDescription("TV", "", "uuid:1", null, null, emptyList())
        assertNull(UpnpRendererController.deviceFrom(SsdpResponse(emptyMap(), "10.0.0.9"), d))
        assertNull(UpnpRendererController.deviceFrom(SsdpResponse(mapOf("LOCATION" to "pas une url"), "10.0.0.9"), d))
        val device = UpnpRendererController.deviceFrom(SsdpResponse(mapOf("LOCATION" to "http://10.0.0.9:1400/d.xml"), "10.0.0.9"), d)!!
        assertEquals("UPNP:uuid:1", device.id)
        assertEquals("10.0.0.9", device.host)
        assertEquals(1400, device.port)
        assertEquals("http://10.0.0.9:1400/d.xml", device.extras[UpnpRendererController.EXTRA_LOCATION])
    }
}

class UpnpRendererTest {
    private lateinit var server: MockWebServer

    /** Écrite par les threads de MockWebServer. */
    private val soapRequests = CopyOnWriteArrayList<RecordedRequest>()

    @Volatile private var transportState = "PAUSED_PLAYBACK"

    @Volatile private var volumeBody = "<CurrentVolume>40</CurrentVolume>"

    @Volatile private var muteValue = "1"

    @Volatile private var renderingFails = false

    @Volatile private var transportFails = false

    @Volatile private var transportGate: CountDownLatch? = null

    @Volatile private var avtControl = "/AVT/control"

    /** Simule un renderer qui refuse toute métadonnée DIDL non vide (faute UPnP 714). */
    @Volatile private var rejectMetadata = false

    /** Servi sur /RC/scpd.xml (et annoncé) s'il n'est pas nul. */
    @Volatile private var rcScpd: String? = null

    @Volatile private var scpdFetches = 0

    /** SCPD annoncé mais en erreur (500) : erreur de transport lors de sa lecture. */
    @Volatile private var scpdFails = false

    /** Servi sur /AVT/scpd.xml (et annoncé) s'il n'est pas nul. */
    @Volatile private var avtScpd: String? = null

    /** Code de la faute UPnP renvoyée à SetPlayMode ; `null` : action acceptée. */
    @Volatile private var playModeFault: String? = null

    /** Débloqué quand GetTransportInfo atteint le serveur ; [transportReleased] : réponse partie. */
    private val transportArrived = CountDownLatch(1)

    @Volatile private var transportReleased = false

    private fun description() = """<?xml version="1.0"?>
        <root xmlns="urn:schemas-upnp-org:device-1-0">
          <device>
            <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
            <friendlyName>TV &amp; Salon</friendlyName>
            <UDN>uuid:1234</UDN>
            <serviceList>
              <service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType><controlURL>$avtControl</controlURL>${if (avtScpd != null) "<SCPDURL>/AVT/scpd.xml</SCPDURL>" else ""}</service>
              <service><serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType><controlURL>RC/control</controlURL>${if (rcScpd != null) "<SCPDURL>/RC/scpd.xml</SCPDURL>" else ""}</service>
            </serviceList>
          </device>
        </root>"""

    private fun soapResponse(action: String, body: String) =
        """<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>""" +
            """<u:${action}Response xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">$body</u:${action}Response>""" +
            "</s:Body></s:Envelope>"

    private fun error500() = MockResponse.Builder().code(500).body("Internal error").build()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.url.encodedPath == "/desc.xml") return MockResponse.Builder().body(description()).build()
                if (request.url.encodedPath == "/bad.xml") return MockResponse.Builder().body("<root><!-- tronqué").build()
                if (request.url.encodedPath == "/RC/scpd.xml") {
                    scpdFetches++
                    if (scpdFails) return error500()
                    return MockResponse.Builder().body(rcScpd.orEmpty()).build()
                }
                if (request.url.encodedPath == "/AVT/scpd.xml") return MockResponse.Builder().body(avtScpd.orEmpty()).build()
                soapRequests += request
                val action = request.headers["SOAPACTION"]!!.substringAfter('#').trim('"')
                return when (action) {
                    "SetAVTransportURI" -> if (rejectMetadata && "<CurrentURIMetaData></CurrentURIMetaData>" !in request.body!!.utf8()) {
                        MockResponse.Builder().code(500).body(
                            """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><s:Fault>""" +
                                """<detail><UPnPError xmlns="urn:schemas-upnp-org:control-1-0"><errorCode>714</errorCode>""" +
                                "<errorDescription>Illegal MIME-type</errorDescription></UPnPError></detail>" +
                                "</s:Fault></s:Body></s:Envelope>",
                        ).build()
                    } else {
                        MockResponse.Builder().body(soapResponse(action, "")).build()
                    }
                    "GetTransportInfo" -> {
                        transportArrived.countDown()
                        transportGate?.let {
                            it.await(5, TimeUnit.SECONDS)
                            transportReleased = true
                        }
                        if (transportFails) return error500()
                        MockResponse.Builder()
                            .body(soapResponse(action, "<CurrentTransportState>$transportState</CurrentTransportState>")).build()
                    }
                    "GetPositionInfo" -> MockResponse.Builder().body(
                        soapResponse(
                            action,
                            "<RelTime>00:01:05</RelTime><TrackDuration>01:00:00</TrackDuration><TrackMetaData>" +
                                xmlEscape(UpnpRendererController.didlMetadata("http://nas/f.mkv", "Film")) + "</TrackMetaData>",
                        ),
                    ).build()
                    "GetVolume" -> if (renderingFails) error500() else MockResponse.Builder().body(soapResponse(action, volumeBody)).build()
                    "GetMute" -> if (renderingFails) {
                        error500()
                    } else {
                        MockResponse.Builder().body(soapResponse(action, "<CurrentMute>$muteValue</CurrentMute>")).build()
                    }
                    "Stop" -> MockResponse.Builder().build()
                    "Next" -> error500()
                    "Previous" -> MockResponse.Builder().code(500).body(soapResponse(action, "")).build()
                    "Seek" -> MockResponse.Builder().code(500).body(
                        """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><s:Fault>""" +
                            """<detail><UPnPError xmlns="urn:schemas-upnp-org:control-1-0"><errorCode>710</errorCode>""" +
                            "<errorDescription>Seek mode not supported</errorDescription></UPnPError></detail>" +
                            "</s:Fault></s:Body></s:Envelope>",
                    ).build()
                    "Pause" -> MockResponse.Builder().code(403).build()
                    "SetPlayMode" -> playModeFault?.let { code ->
                        MockResponse.Builder().code(500).body(
                            """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><s:Fault>""" +
                                """<detail><UPnPError xmlns="urn:schemas-upnp-org:control-1-0"><errorCode>$code</errorCode>""" +
                                "<errorDescription>Invalid Action</errorDescription></UPnPError></detail>" +
                                "</s:Fault></s:Body></s:Envelope>",
                        ).build()
                    } ?: MockResponse.Builder().body(soapResponse(action, "")).build()
                    else -> MockResponse.Builder().body(soapResponse(action, "")).build()
                }
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        transportGate?.countDown()
        server.close()
    }

    private fun controller(
        location: String = "/desc.xml",
        pollIntervalMs: Long = 0,
        extras: Map<String, String> = emptyMap(),
    ) = UpnpRendererController(
        Device(
            "u", "TV", DeviceKind.UPNP_RENDERER, server.hostName, server.port,
            mapOf("location" to server.url(location).toString()) + extras,
        ),
        OkHttpClient(),
        pollIntervalMs = pollIntervalMs,
    )

    private fun actions() = soapRequests.map { it.headers["SOAPACTION"]!!.substringAfter('#').trim('"') }

    @Test
    fun `description parsing resolves relative control urls and unescapes names`() {
        val d = UpnpXml.parseDescription(description(), "http://10.0.0.5:1400/xml/desc.xml")
        assertEquals("TV & Salon", d.friendlyName)
        assertEquals("urn:schemas-upnp-org:device:MediaRenderer:1", d.deviceType)
        assertEquals("uuid:1234", d.udn)
        assertNull(d.manufacturer)
        assertEquals("http://10.0.0.5:1400/AVT/control", d.service(UpnpXml.AV_TRANSPORT)!!.controlUrl)
        assertEquals("http://10.0.0.5:1400/xml/RC/control", d.service(UpnpXml.RENDERING_CONTROL)!!.controlUrl)
    }

    @Test
    fun `play pause resumes when paused`() = runTest {
        controller().send(RemoteKey.PLAY_PAUSE)
        assertEquals(listOf("GetTransportInfo", "Play"), actions())
        val body = soapRequests.last().body!!.utf8()
        assertTrue(body.contains("<Speed>1</Speed>"))
        assertTrue(body.contains("<InstanceID>0</InstanceID>"))
        assertEquals("\"urn:schemas-upnp-org:service:AVTransport:1#Play\"", soapRequests.last().headers["SOAPACTION"])
        assertEquals("/AVT/control", soapRequests.last().url.encodedPath)
    }

    @Test
    fun `play pause pauses when playing and surfaces http errors`() = runTest {
        transportState = "PLAYING"
        val e = expectFailure<HttpStatusException> { controller().send(RemoteKey.PLAY_PAUSE) }
        assertEquals(403, e.code)
        assertEquals(listOf("GetTransportInfo", "Pause"), actions())
    }

    @Test
    fun `play pause stops a renderer whose scpd lacks the optional Pause action`() = runTest {
        transportState = "PLAYING"
        avtScpd = avtScpdWith("Play", "Stop", "GetTransportInfo")
        val c = controller().also { it.connect() }
        c.send(RemoteKey.PLAY_PAUSE)
        assertEquals(listOf("GetTransportInfo", "Stop"), actions())
    }

    @Test
    fun `play pause pauses when the scpd declares Pause`() = runTest {
        transportState = "PLAYING"
        avtScpd = avtScpdWith("Play", "Pause", "Stop")
        val c = controller().also { it.connect() }
        expectFailure<HttpStatusException> { c.send(RemoteKey.PLAY_PAUSE) }
        assertEquals(listOf("GetTransportInfo", "Pause"), actions())
    }

    @Test
    fun `volume up and down add a step to current volume`() = runTest {
        val c = controller()
        c.send(RemoteKey.VOLUME_UP)
        assertTrue(soapRequests.last().body!!.utf8().contains("<DesiredVolume>45</DesiredVolume>"))
        c.send(RemoteKey.VOLUME_DOWN)
        assertTrue(soapRequests.last().body!!.utf8().contains("<DesiredVolume>35</DesiredVolume>"))
        c.setVolume(150)
        assertTrue(soapRequests.last().body!!.utf8().contains("<DesiredVolume>100</DesiredVolume>"))
        assertEquals(listOf("GetVolume", "SetVolume", "GetVolume", "SetVolume", "SetVolume"), actions())
        assertTrue(soapRequests.last().body!!.utf8().contains("<Channel>Master</Channel>"))
        assertEquals("/RC/control", soapRequests.last().url.encodedPath)
    }

    @Test
    fun `volume percentages are converted to the range announced by the scpd`() = runTest {
        rcScpd = """<?xml version="1.0"?><scpd xmlns="urn:schemas-upnp-org:service-1-0"><serviceStateTable>
            <stateVariable sendEvents="no"><name>Volume</name><dataType>ui2</dataType>
            <allowedValueRange><minimum>0</minimum><maximum>30</maximum><step>1</step></allowedValueRange></stateVariable>
            </serviceStateTable></scpd>"""
        volumeBody = "<CurrentVolume>15</CurrentVolume>"
        val c = controller()
        c.setVolume(100)
        assertTrue(soapRequests.last().body!!.utf8().contains("<DesiredVolume>30</DesiredVolume>"))
        c.setVolume(50)
        assertTrue(soapRequests.last().body!!.utf8().contains("<DesiredVolume>15</DesiredVolume>"))
        c.send(RemoteKey.VOLUME_UP)
        assertTrue(soapRequests.last().body!!.utf8().contains("<DesiredVolume>17</DesiredVolume>"))
        // L'état publié est exprimé en pourcentage de la plage.
        assertEquals(50, c.playbackState().first().volumePercent)
        assertEquals(1, scpdFetches)
    }

    @Test
    fun `unreadable scpd falls back to a 0-100 range`() = runTest {
        rcScpd = "<scpd><pas-fermé>"
        val c = controller()
        c.setVolume(70)
        assertTrue(soapRequests.last().body!!.utf8().contains("<DesiredVolume>70</DesiredVolume>"))
        c.setVolume(20)
        assertEquals(1, scpdFetches)
    }

    @Test
    fun `scpd transport error is remembered for the session`() = runTest {
        rcScpd = "<scpd/>"
        scpdFails = true
        val c = controller()
        c.setVolume(70)
        assertTrue(soapRequests.last().body!!.utf8().contains("<DesiredVolume>70</DesiredVolume>"))
        // Chaque sondage lit le volume : le SCPD en échec ne doit pas être relu à chaque fois.
        c.playbackState().take(3).toList()
        c.setVolume(20)
        assertEquals(1, scpdFetches)
    }

    @Test
    fun `all actions target the default instance 0`() = runTest {
        val c = controller()
        c.send(RemoteKey.STOP)
        c.setVolume(10)
        assertTrue(soapRequests.all { "<InstanceID>0</InstanceID>" in it.body!!.utf8() })
    }

    @Test
    fun `playUrl escapes metadata inside the soap envelope`() = runTest {
        controller().playUrl("http://nas/film.mkv?a=1&b=2", "Film <1>")
        assertEquals(listOf("SetAVTransportURI", "Play"), actions())
        val body = soapRequests.first().body!!.utf8()
        assertTrue(body.contains("<CurrentURI>http://nas/film.mkv?a=1&amp;b=2</CurrentURI>"))
        assertTrue(body.contains("&lt;dc:title&gt;Film &amp;lt;1&amp;gt;&lt;/dc:title&gt;"))
        assertTrue(body.contains("video/x-matroska"))
    }

    @Test
    fun `the default title never contains the token of the url`() {
        val url = "http://nas/Videos/1/stream.mkv?ApiKey=SECRET"
        for (didl in listOf(UpnpRendererController.didlMetadata(url, null), UpnpRendererController.didlMetadataAlternative(url, null))) {
            assertTrue(didl.contains("<dc:title>stream.mkv</dc:title>"))
        }
    }

    @Test
    fun `alternative didl uses a generic protocolInfo without dlna flags`() = runTest {
        controller(extras = mapOf(UpnpRendererController.EXTRA_ALT_DIDL to "true")).playUrl("http://nas/film.mkv", "Film")
        assertEquals(listOf("SetAVTransportURI", "Play"), actions())
        val body = soapRequests.first().body!!.utf8()
        assertTrue(body.contains("<CurrentURI>http://nas/film.mkv</CurrentURI>"))
        assertTrue(body, body.contains("protocolInfo=&quot;http-get:*:*:*&quot;"))
        assertFalse(body.contains("video/x-matroska"))
        assertFalse(body.contains("DLNA.ORG"))
        assertTrue(body.contains("&lt;upnp:class&gt;object.item.videoItem&lt;/upnp:class&gt;"))
        assertTrue(body.contains("&lt;dc:title&gt;Film&lt;/dc:title&gt;"))
    }

    @Test
    fun `alternative didl retries with empty metadata when the renderer refuses it`() = runTest {
        rejectMetadata = true
        controller(extras = mapOf(UpnpRendererController.EXTRA_ALT_DIDL to "true")).playUrl("http://nas/a.mp3", null)
        assertEquals(listOf("SetAVTransportURI", "SetAVTransportURI", "Play"), actions())
        assertTrue(soapRequests[0].body!!.utf8().contains("object.item.audioItem"))
        assertTrue(soapRequests[1].body!!.utf8().contains("<CurrentURIMetaData></CurrentURIMetaData>"))
    }

    @Test
    fun `standard mode keeps the typed metadata and surfaces the fault`() = runTest {
        rejectMetadata = true
        val fault = expectFailure<UpnpSoapFault> {
            controller(extras = mapOf(UpnpRendererController.EXTRA_ALT_DIDL to "false")).playUrl("http://nas/film.mkv", "Film")
        }
        assertEquals("714", fault.errorCode)
        assertEquals(listOf("SetAVTransportURI"), actions())
        assertTrue(soapRequests.single().body!!.utf8().contains("http-get:*:video/x-matroska:*"))
    }

    @Test
    fun `soap faults are surfaced`() = runTest {
        val fault = expectFailure<UpnpSoapFault> { controller().seekTo(90_000) }
        assertEquals("710", fault.errorCode)
        assertEquals(RemoteError.DeviceRefused(detail = "Seek mode not supported", code = "710"), fault.reason)
        assertTrue(soapRequests.single().body!!.utf8().contains("<Target>00:01:30</Target>"))
    }

    @Test
    fun `unreadable volume does not reset volume to zero`() = runTest {
        volumeBody = ""
        val e = expectFailure<RemoteException> { controller().send(RemoteKey.VOLUME_UP) }
        assertEquals(RemoteError.UnexpectedResponse("UPnP"), e.reason)
        assertEquals(listOf("GetVolume"), actions())
    }

    @Test
    fun `mute accepts textual upnp booleans and refuses unreadable ones`() = runTest {
        muteValue = "true"
        controller().send(RemoteKey.MUTE)
        assertEquals(listOf("GetMute", "SetMute"), actions())
        assertTrue(soapRequests.last().body!!.utf8().contains("<DesiredMute>0</DesiredMute>"))
        muteValue = "?"
        val e = expectFailure<RemoteException> { controller().send(RemoteKey.MUTE) }
        assertEquals(RemoteError.UnexpectedResponse("UPnP"), e.reason)
    }

    @Test
    fun `empty 200 response is accepted`() = runTest {
        controller().send(RemoteKey.STOP)
        assertEquals(listOf("Stop"), actions())
    }

    @Test
    fun `http 500 without soap fault is an error`() = runTest {
        for (key in listOf(RemoteKey.NEXT, RemoteKey.PREVIOUS)) {
            val e = expectFailure<HttpStatusException> { controller().send(key) }
            assertEquals(500, e.code)
        }
    }

    @Test
    fun `invalid description is reported as remote exception caused by the parser`() = runTest {
        val e = expectFailure<RemoteException> { controller("/bad.xml").connect() }
        assertEquals(RemoteError.UnexpectedResponse("UPnP"), e.reason)
        assertTrue("cause : ${e.cause}", e.cause is SAXException)
    }

    @Test
    fun `missing location is reported`() = runTest {
        val c = UpnpRendererController(Device("u", "TV", DeviceKind.UPNP_RENDERER, "10.0.0.9", 1400), OkHttpClient())
        val e = expectFailure<RemoteException> { c.connect() }
        assertEquals(RemoteError.UnexpectedResponse("UPnP"), e.reason)
    }

    @Test
    fun `control url on another host is never called`() = runTest {
        avtControl = "http://203.0.113.9:${server.port}/AVT/control"
        val e = expectFailure<RemoteException> { controller().send(RemoteKey.STOP) }
        assertEquals(RemoteError.UnexpectedResponse("UPnP"), e.reason)
        assertEquals(1, server.requestCount) // la description seulement
        assertTrue(soapRequests.isEmpty())
    }

    @Test
    fun `navigation keys are rejected`() = runTest {
        expectFailure<UnsupportedOperationException> { controller().send(RemoteKey.UP) }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `playback state is polled without delay when the interval is zero`() = runTest {
        val states = controller().playbackState().take(3).toList()
        assertEquals(3, states.size)
        val s = states.first()
        assertEquals("Film", s.title)
        assertFalse(s.isPlaying)
        assertEquals(65_000L, s.positionMs)
        assertEquals(3_600_000L, s.durationMs)
        assertEquals(40, s.volumePercent)
        assertTrue(s.muted)
        assertEquals(12, actions().size)
    }

    @Test
    fun `playback state is still emitted when volume and mute fail`() = runTest {
        renderingFails = true
        transportState = "PLAYING"
        val s = controller().playbackState().first()
        assertTrue(s.isPlaying)
        assertNull(s.volumePercent)
        assertFalse(s.muted)
        assertEquals(listOf("GetTransportInfo", "GetPositionInfo", "GetVolume", "GetMute"), actions())
    }

    @Test
    fun `transport error terminates the playback flow with the http error`() = runTest {
        transportFails = true
        val e = expectFailure<HttpStatusException> { controller().playbackState().first() }
        assertEquals(500, e.code)
        assertEquals(listOf("GetTransportInfo"), actions())
    }

    private fun avtScpdWith(vararg actions: String) =
        """<?xml version="1.0"?><scpd xmlns="urn:schemas-upnp-org:service-1-0"><actionList>""" +
            actions.joinToString("") { "<action><name>$it</name></action>" } +
            "</actionList></scpd>"

    @Test
    fun `play mode is hidden when the avtransport scpd does not declare SetPlayMode`() = runTest {
        avtScpd = avtScpdWith("Play", "Stop", "GetTransportSettings")
        val c = controller()
        assertTrue("disponible tant que le SCPD n'est pas lu", c.isAvailable(ControlFeature.PLAY_MODE))
        c.connect()
        assertFalse(c.isAvailable(ControlFeature.PLAY_MODE))
        assertTrue(c.isAvailable(ControlFeature.TRACKS))
    }

    @Test
    fun `play mode stays available when the scpd declares it or cannot be read`() = runTest {
        avtScpd = avtScpdWith("Play", "SetPlayMode")
        val declared = controller().also { it.connect() }
        assertTrue(declared.isAvailable(ControlFeature.PLAY_MODE))
        avtScpd = null
        val unknown = controller().also { it.connect() }
        assertTrue(unknown.isAvailable(ControlFeature.PLAY_MODE))
        avtScpd = "<scpd><pas-fermé>"
        val unreadable = controller().also { it.connect() }
        assertTrue(unreadable.isAvailable(ControlFeature.PLAY_MODE))
    }

    @Test
    fun `a renderer answering invalid action hides play mode`() = runTest {
        val c = controller()
        playModeFault = "712"
        expectFailure<UnsupportedActionException> { c.setShuffle(true) }
        assertTrue("712 ne refuse que ce mode", c.isAvailable(ControlFeature.PLAY_MODE))
        playModeFault = "401"
        expectFailure<UnsupportedActionException> { c.setRepeat(RepeatMode.ALL) }
        assertFalse(c.isAvailable(ControlFeature.PLAY_MODE))
    }

    @Test
    fun `a location on another host than the device is never fetched`() = runTest {
        val c = UpnpRendererController(
            Device("u", "TV", DeviceKind.UPNP_RENDERER, "10.0.0.9", server.port, mapOf("location" to server.url("/desc.xml").toString())),
            OkHttpClient(),
        )
        val e = expectFailure<RemoteException> { c.connect() }
        assertEquals(RemoteError.InvalidAddress(server.url("/desc.xml").toString()), e.reason)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `cancelling the playback flow aborts the pending soap call`() = runBlocking {
        val gate = CountDownLatch(1).also { transportGate = it }
        val job = launch(Dispatchers.IO) { controller().playbackState().collect {} }
        assertTrue(transportArrived.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("GetTransportInfo"), actions())
        job.cancelAndJoin()
        // La porte est encore fermée : seule l'annulation de l'appel SOAP a pu rendre la main.
        assertFalse("réponse du serveur attendue malgré l'annulation", transportReleased)
        assertTrue(job.isCancelled)
        gate.countDown()
    }
}

class SoapClientTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private val avt = "urn:schemas-upnp-org:service:AVTransport:1"

    @Test
    fun `connection failures are told apart`() = runTest {
        fun failingWith(e: IOException) = OkHttpClient.Builder().addInterceptor { throw e }.build()
        val timeout = expectFailure<RemoteException> {
            SoapClient(failingWith(SocketTimeoutException())).invoke(server.url("/c").toString(), avt, "Stop")
        }
        assertEquals(RemoteError.Timeout, timeout.reason)
        val refused = expectFailure<RemoteException> {
            SoapClient(failingWith(IOException("refusée"))).invoke(server.url("/c").toString(), avt, "Stop")
        }
        assertEquals(RemoteError.Unreachable(server.hostName), refused.reason)
    }

    @Test
    fun `oversized response is refused without being read whole`() = runTest {
        // Corps sans Content-Length (fragmenté) : seule la lecture bornée le détecte.
        server.enqueue(MockResponse.Builder().chunkedBody("x".repeat(5_000), 512).build())
        val e = expectFailure<RemoteException> { SoapClient(OkHttpClient(), maxBodyBytes = 1_000).invoke(server.url("/c").toString(), avt, "Stop") }
        assertEquals(RemoteError.ResponseTooLarge(server.hostName, 1_000), e.reason)
        // Taille annoncée trop grande : refus immédiat.
        server.enqueue(MockResponse.Builder().body("y".repeat(2_000)).build())
        val announced = expectFailure<RemoteException> { SoapClient(OkHttpClient(), maxBodyBytes = 1_000).invoke(server.url("/c").toString(), avt, "Stop") }
        assertEquals(RemoteError.ResponseTooLarge(server.hostName, 1_000), announced.reason)
    }

    @Test
    fun `soap fault of a 500 status is still read within the limit`() = runTest {
        server.enqueue(
            MockResponse.Builder().code(500).body(
                "﻿<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><s:Fault><detail>" +
                    "<UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>701</errorCode>" +
                    "<errorDescription>Transition not available</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>",
            ).build(),
        )
        val fault = expectFailure<UpnpSoapFault> { SoapClient(OkHttpClient(), maxBodyBytes = 4_096).invoke(server.url("/c").toString(), avt, "Play") }
        assertEquals("701", fault.errorCode)
        assertEquals("Transition not available", fault.description)
    }

    @Test
    fun `invalid service type from the device is refused before any request`() = runTest {
        val client = SoapClient(OkHttpClient())
        for (bad in listOf("urn:é:service:AVTransport:1", "urn:a:service:AVT\r\nX: y:1", "urn:a\" onload=\"x:service:A:1", "AVTransport")) {
            val e = expectFailure<RemoteException> { client.invoke(server.url("/c").toString(), bad, "Play") }
            assertEquals(RemoteError.UnexpectedResponse("UPnP"), e.reason)
        }
        assertEquals(0, server.requestCount)
        server.enqueue(MockResponse.Builder().build())
        client.invoke(server.url("/c").toString(), "urn:schemas-sony-com:service:IRCC:1", "X_SendIRCC")
        assertEquals("\"urn:schemas-sony-com:service:IRCC:1#X_SendIRCC\"", server.awaitRequest().headers["SOAPACTION"])
    }

    @Test
    fun `envelope escapes the namespace attribute`() {
        val xml = SoapClient(OkHttpClient()).envelope("urn:a\"b<c", "Play", emptyList())
        assertTrue(xml, xml.contains("xmlns:u=\"urn:a&quot;b&lt;c\""))
    }

    @Test
    fun `cross host redirect is reported as refused`() = runTest {
        server.enqueue(MockResponse.Builder().code(307).addHeader("Location", "http://203.0.113.9/c").build())
        val http = OkHttpClient.Builder().sameHostRedirectsOnly().build()
        val e = expectFailure<RemoteException> { SoapClient(http).invoke(server.url("/c").toString(), avt, "Play") }
        assertEquals(RemoteError.RedirectRefused, e.reason)
        assertEquals(1, server.requestCount)
    }
}
