package io.github.ttbox.kodifin.controller

import io.github.ttbox.kodifin.data.DeviceRepository
import io.github.ttbox.kodifin.data.FakeSecretStore
import io.github.ttbox.kodifin.data.testStore
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.ControlFeature
import io.github.ttbox.kodifin.model.DeclaresAvailability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.MediaEntry
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.SupportsLibraryMaintenance
import io.github.ttbox.kodifin.model.SupportsQueue
import io.github.ttbox.kodifin.model.UnsupportedAction
import io.github.ttbox.kodifin.model.UnsupportedActionException
import io.github.ttbox.kodifin.testing.assertHonorsCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Contrat des capacités appliqué à chaque contrôleur produit par [ControllerFactory] : ce
 * qu'il annonce ne lève jamais « non pris en charge ». Le contrat couvre aussi les interfaces
 * facultatives `Supports*` implémentées. Fire TV et Chromecast (faux SDK via `CastPlatform`)
 * sont couverts dans leur module.
 *
 * Deux variantes par protocole : appareil injoignable (127.0.0.1:1, refus avant tout échange)
 * et faux serveur qui répond ([ContractServer]), connecté au préalable. Seule la seconde atteint
 * le code exécuté après une réponse : refus selon les commandes déclarées par la session
 * Jellyfin/Emby, services de la description UPnP, lecteur actif de Kodi.
 */
class CapabilityContractTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private val secrets = FakeSecretStore()
    private val http = OkHttpClient.Builder()
        .connectTimeout(1, TimeUnit.SECONDS)
        .readTimeout(1, TimeUnit.SECONDS)
        .build()

    private val platform = object : PlatformControllers {
        override fun fireTv(device: Device): RemoteController = error("hors périmètre")
        override fun cast(device: Device): RemoteController = error("hors périmètre")
    }

    private var server: MockWebServer? = null

    @After
    fun tearDown() {
        scope.cancel()
        server?.close()
    }

    private fun factory() =
        ControllerFactory(http, DeviceRepository(testStore(scope, File(tmp.root, "c.preferences_pb")), secrets), secrets, platform)

    private fun device(kind: DeviceKind) = Device(
        id = "contrat-$kind",
        name = "Contrat",
        kind = kind,
        host = "127.0.0.1",
        port = 1,
        extras = when (kind) {
            DeviceKind.UPNP_RENDERER -> mapOf("location" to "http://127.0.0.1:1/description.xml")
            DeviceKind.JELLYFIN, DeviceKind.EMBY -> mapOf("token" to "t", "userId" to "u")
            DeviceKind.PLEX -> mapOf("token" to "t", "clientIdentifier" to "c")
            else -> emptyMap()
        },
    )

    private fun check(kind: DeviceKind) = runBlocking {
        assertHonorsCapabilities(factory().create(device(kind)))
    }

    @Test fun kodi() = check(DeviceKind.KODI)
    @Test fun jellyfin() = check(DeviceKind.JELLYFIN)
    @Test fun emby() = check(DeviceKind.EMBY)
    @Test fun plex() = check(DeviceKind.PLEX)
    @Test fun upnp() = check(DeviceKind.UPNP_RENDERER)
    @Test fun roku() = check(DeviceKind.ROKU)
    @Test fun airplay() = check(DeviceKind.AIRPLAY)

    /** Contrat après [RemoteController.connect] auprès d'un [ContractServer] ; la connexion doit réussir. */
    private fun checkWithServer(kind: DeviceKind, sessionCommands: List<String>? = null) = runBlocking {
        val mock = MockWebServer().also { server = it }
        mock.dispatcher = ContractServer(kind, sessionCommands)
        mock.start()
        val base = device(kind)
        val extras = if (kind == DeviceKind.UPNP_RENDERER) {
            mapOf("location" to mock.url(ContractServer.UPNP_DESCRIPTION).toString())
        } else {
            base.extras
        }
        val controller = factory().create(base.copy(host = mock.hostName, port = mock.port, extras = extras))
        controller.connect()
        try {
            assertHonorsCapabilities(controller)
        } finally {
            controller.disconnect()
        }
    }

    @Test fun `kodi with responding server`() = checkWithServer(DeviceKind.KODI)
    @Test fun `jellyfin with responding server`() = checkWithServer(DeviceKind.JELLYFIN)
    @Test fun `emby with responding server`() = checkWithServer(DeviceKind.EMBY)
    @Test fun `plex with responding server`() = checkWithServer(DeviceKind.PLEX)
    @Test fun `upnp with responding server`() = checkWithServer(DeviceKind.UPNP_RENDERER)
    @Test fun `roku with responding server`() = checkWithServer(DeviceKind.ROKU)
    @Test fun `airplay with responding server`() = checkWithServer(DeviceKind.AIRPLAY)

    /**
     * Client sans interface (lecteur audio, MPV Shim…) : il ne déclare ni navigation, ni saisie,
     * ni commandes d'interface. Ce qui reste annoncé doit être accepté, le reste masqué.
     */
    @Test
    fun `jellyfin session with restricted commands`() = checkWithServer(DeviceKind.JELLYFIN, RESTRICTED_COMMANDS)

    @Test
    fun `emby session with restricted commands`() = checkWithServer(DeviceKind.EMBY, RESTRICTED_COMMANDS)

    /** Le contrat détecte bien une capacité annoncée mais absente. */
    @Test(expected = AssertionError::class)
    fun `contract catches an advertised but missing capability`() = runBlocking {
        assertHonorsCapabilities(object : RemoteController {
            override val device = device(DeviceKind.ROKU)
            override val capabilities = setOf(Capability.VOLUME)
            override val supportedKeys = emptySet<RemoteKey>()
            override suspend fun send(key: RemoteKey) = Unit
        })
    }

    /** Contrôleur minimal qui implémente la maintenance de bibliothèque et la file d'attente. */
    private open inner class Optional(
        private val cleanUnsupported: Boolean = false,
        private val playUnsupported: Boolean = false,
    ) : RemoteController, SupportsLibraryMaintenance, SupportsQueue {
        override val device = device(DeviceKind.KODI)
        override val capabilities = emptySet<Capability>()
        override val supportedKeys = emptySet<RemoteKey>()
        override suspend fun send(key: RemoteKey) = Unit
        override suspend fun scanLibrary() = Unit
        override suspend fun cleanLibrary() {
            if (cleanUnsupported) throw UnsupportedActionException(UnsupportedAction.CleanLibrary, device.kind)
        }
        override suspend fun queue() = emptyList<MediaEntry>()
        override suspend fun queuePosition(): Int? = null
        override suspend fun playQueueItem(index: Int) {
            // Refus lié au contenu (élément illisible) : toléré par le contrat.
            if (playUnsupported) throw UnsupportedActionException(UnsupportedAction.Play, device.kind)
        }
        override suspend fun removeQueueItem(index: Int) = Unit
        override suspend fun clearQueue() = Unit
    }

    /** Une interface facultative implémentée mais qui refuse « non pris en charge » est détectée. */
    @Test
    fun `contract checks optional interfaces`() = runBlocking {
        val error = assertFailsWith<AssertionError> { assertHonorsCapabilities(Optional(cleanUnsupported = true)) }
        assertTrue("SupportsLibraryMaintenance.cleanLibrary" in error.message.orEmpty())
    }

    /** Une fonction déclarée indisponible ([DeclaresAvailability]) est masquée, donc pas vérifiée. */
    @Test
    fun `feature declared unavailable is not checked`() = runBlocking {
        assertHonorsCapabilities(object : Optional(cleanUnsupported = true), DeclaresAvailability {
            override fun isAvailable(feature: ControlFeature) = feature != ControlFeature.CLEAN_LIBRARY
        })
    }

    /** Les refus liés au contenu (élément visé, média en cours) ne sont pas des manquements. */
    @Test
    fun `content dependent refusal is tolerated`() = runBlocking {
        assertHonorsCapabilities(Optional(playUnsupported = true))
    }

    /** Un manquement connu est toléré ; une exception devenue inutile fait échouer le contrat. */
    @Test
    fun `known gaps are tolerated and must stay necessary`() = runBlocking {
        val gap = setOf("SupportsLibraryMaintenance.cleanLibrary")
        assertHonorsCapabilities(Optional(cleanUnsupported = true), knownGaps = gap)
        val error = assertFailsWith<AssertionError> { assertHonorsCapabilities(Optional(), knownGaps = gap) }
        assertTrue("devenue inutile" in error.message.orEmpty())
    }

    private companion object {
        val RESTRICTED_COMMANDS = listOf(
            "SetVolume", "VolumeUp", "VolumeDown", "ToggleMute", "DisplayMessage",
            "SetAudioStreamIndex", "SetSubtitleStreamIndex", "SetRepeatMode", "SetShuffleQueue",
        )
    }
}

/**
 * Faux appareil minimal mais valide pour [kind] : un média en lecture, réponses positives aux
 * commandes. [sessionCommands] : commandes déclarées par la session Jellyfin/Emby (`null` :
 * liste absente, tout est permis).
 */
private class ContractServer(
    private val kind: DeviceKind,
    private val sessionCommands: List<String>?,
) : Dispatcher() {

    override fun dispatch(request: RecordedRequest): MockResponse = when (kind) {
        DeviceKind.KODI -> kodi(request)
        DeviceKind.JELLYFIN, DeviceKind.EMBY -> mediaServer(request)
        DeviceKind.UPNP_RENDERER -> upnp(request)
        DeviceKind.PLEX -> if (request.url.encodedPath == "/player/timeline/poll") {
            xml("""<MediaContainer><Timeline type="video" state="playing" volume="40" time="1000" duration="60000"/></MediaContainer>""")
        } else {
            ok()
        }
        DeviceKind.ROKU -> if (request.url.encodedPath == "/query/device-info") {
            xml("<device-info><model-name>Roku</model-name></device-info>")
        } else {
            ok()
        }
        DeviceKind.AIRPLAY -> when (request.url.encodedPath) {
            "/playback-info" -> xml(PLIST_PLAYING)
            "/scrub" -> MockResponse.Builder().body("duration: 60.0\nposition: 10.0").build()
            "/server-info" -> xml("""<plist version="1.0"><dict><key>model</key><string>AppleTV2,1</string></dict></plist>""")
            else -> ok()
        }
        DeviceKind.FIRE_TV, DeviceKind.CHROMECAST -> MockResponse.Builder().code(404).build()
    }

    private fun ok() = MockResponse.Builder().code(200).build()

    private fun json(body: String) = MockResponse.Builder().addHeader("Content-Type", "application/json").body(body).build()

    private fun xml(body: String) = MockResponse.Builder().addHeader("Content-Type", "text/xml; charset=utf-8").body(body).build()

    private fun kodi(request: RecordedRequest): MockResponse {
        val call = Json.parseToJsonElement(request.body?.utf8().orEmpty()).jsonObject
        val method = (call["method"] as? JsonPrimitive)?.content
        val result = when (method) {
            "JSONRPC.Ping" -> "\"pong\""
            "JSONRPC.Version" -> """{"version":{"major":13,"minor":5,"patch":0}}"""
            "Player.GetActivePlayers" -> """[{"playerid":1,"type":"video"}]"""
            "Player.GetProperties" -> """{"speed":1,"time":{"hours":0,"minutes":0,"seconds":10,"milliseconds":0},""" +
                """"totaltime":{"hours":0,"minutes":1,"seconds":0,"milliseconds":0},"percentage":10,"repeat":"off",""" +
                """"shuffled":false,"playlistid":1,"position":0,"subtitleenabled":true,""" +
                """"subtitles":[{"index":0,"name":"Français","language":"fre"}],"currentsubtitle":{"index":0,"name":"Français","language":"fre"},""" +
                """"audiostreams":[{"index":0,"name":"Français","language":"fre"}],"currentaudiostream":{"index":0,"name":"Français","language":"fre"}}"""
            "Player.GetItem" -> """{"item":{"id":1,"label":"Film","type":"movie","title":"Film","file":"http://127.0.0.1:1/video.mp4"}}"""
            "Application.GetProperties" -> """{"volume":50,"muted":false,"name":"Kodi","version":{"major":21,"minor":2}}"""
            "System.GetProperties" -> """{"canshutdown":true,"canreboot":true,"cansuspend":true,"canhibernate":true}"""
            "GUI.GetProperties" -> """{"fullscreen":true}"""
            "Playlist.GetItems" -> """{"items":[{"id":1,"label":"Film","type":"movie"}],"limits":{"start":0,"end":1,"total":1}}"""
            "Settings.GetSettingValue" -> """{"value":true}"""
            else -> "\"OK\""
        }
        return json("""{"jsonrpc":"2.0","id":${call["id"] ?: JsonNull},"result":$result}""")
    }

    private fun mediaServer(request: RecordedRequest): MockResponse {
        val path = request.url.encodedPath
        return when {
            path == "/Sessions" -> json(sessions())
            path.startsWith("/System/Info") ->
                json("""{"Id":"serveur","ServerName":"Contrat","Version":"10.10.3","ProductName":"Jellyfin Server"}""")
            "/Images/" in path -> MockResponse.Builder().code(404).build()
            request.method != "GET" -> MockResponse.Builder().code(204).build()
            SINGLE_ITEM.containsMatchIn(path) -> json(ITEM)
            else -> json("""{"Items":[$ITEM],"TotalRecordCount":1}""")
        }
    }

    /** Emby publie les commandes à la racine de la session, Jellyfin dans `Capabilities`. */
    private fun sessions(): String {
        val commands = sessionCommands?.joinToString(",", "[", "]") { "\"$it\"" }
        val declared = when {
            commands == null -> ""
            kind == DeviceKind.EMBY -> ""","SupportedCommands":$commands"""
            else -> ""","Capabilities":{"PlayableMediaTypes":["Video","Audio"],"SupportedCommands":$commands}"""
        }
        return """[{"Id":"s1","DeviceId":"tv-contrat","DeviceName":"TV","Client":"Jellyfin Web","UserName":"u",""" +
            """"SupportsRemoteControl":true,"PlayableMediaTypes":["Video","Audio"]$declared,""" +
            """"NowPlayingItem":{"Id":"1","Name":"Film","Type":"Movie","RunTimeTicks":600000000,"Container":"mkv",""" +
            """"MediaStreams":$STREAMS,"Chapters":$CHAPTERS},""" +
            """"PlayState":{"PositionTicks":100000000,"IsPaused":false,"VolumeLevel":50,"MediaSourceId":"1",""" +
            """"AudioStreamIndex":1,"SubtitleStreamIndex":2,"RepeatMode":"RepeatNone","PlaybackOrder":"Default"},""" +
            """"NowPlayingQueue":[{"Id":"1","PlaylistItemId":"p1"}],"PlaylistItemId":"p1"}]"""
    }

    private fun upnp(request: RecordedRequest): MockResponse {
        if (request.url.encodedPath == UPNP_DESCRIPTION) return xml(UPNP_DEVICE)
        val action = request.headers["SOAPACTION"]?.substringAfter('#')?.trim('"')
            ?: return MockResponse.Builder().code(404).build()
        // Tous les arguments de sortie usuels à chaque fois : chaque action y lit les siens.
        return xml(
            """<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>""" +
                """<u:${action}Response xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">""" +
                "<CurrentTransportState>PLAYING</CurrentTransportState><CurrentTransportStatus>OK</CurrentTransportStatus>" +
                "<PlayMode>NORMAL</PlayMode><RelTime>00:00:10</RelTime><TrackDuration>00:01:00</TrackDuration>" +
                "<CurrentURI>http://127.0.0.1:1/video.mp4</CurrentURI><CurrentVolume>20</CurrentVolume><CurrentMute>0</CurrentMute>" +
                "</u:${action}Response></s:Body></s:Envelope>",
        )
    }

    companion object {
        const val UPNP_DESCRIPTION = "/description.xml"

        private val SINGLE_ITEM = Regex("/Items/[^/]+$")

        private const val STREAMS = """[{"Type":"Video","Index":0},{"Type":"Audio","Index":1,"Language":"fre"},""" +
            """{"Type":"Subtitle","Index":2,"Language":"fre"}]"""

        private const val CHAPTERS = """[{"StartPositionTicks":0},{"StartPositionTicks":300000000}]"""

        private val ITEM = """{"Id":"1","Name":"Film","Type":"Movie","MediaType":"Video","RunTimeTicks":600000000,""" +
            """"MediaSources":[{"Id":"1","MediaStreams":$STREAMS}],"MediaStreams":$STREAMS,"Chapters":$CHAPTERS}"""

        private const val PLIST_PLAYING = """<plist version="1.0"><dict><key>rate</key><real>1</real>""" +
            """<key>position</key><real>10</real><key>duration</key><real>60</real></dict></plist>"""

        private const val UPNP_DEVICE = """<?xml version="1.0"?><root xmlns="urn:schemas-upnp-org:device-1-0"><device>""" +
            "<deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType><friendlyName>Contrat</friendlyName>" +
            "<UDN>uuid:contrat</UDN><serviceList>" +
            "<service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType><controlURL>/AVT/control</controlURL></service>" +
            "<service><serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType><controlURL>/RC/control</controlURL></service>" +
            "</serviceList></device></root>"
    }
}
