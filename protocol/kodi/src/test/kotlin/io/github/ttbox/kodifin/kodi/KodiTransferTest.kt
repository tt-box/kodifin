package io.github.ttbox.kodifin.kodi

import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.testing.release
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class KodiTransferTest {
    private lateinit var server: MockWebServer
    private val http = OkHttpClient()
    private val stub = KodiStub()
    private val device = Device("k", "Salon", DeviceKind.KODI, "10.0.0.2")

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = stub
        server.start()
        stub.results[KodiMethod.PLAYER_GET_ACTIVE] = """[{"playerid":1,"type":"video"}]"""
        stub.results[KodiMethod.APP_GET_PROPERTIES] = """{"volume":10,"muted":false}"""
        stub.results[KodiMethod.PLAYER_GET_PROPERTIES] = """{"speed":1,"time":{"hours":0,"minutes":10,"seconds":0,"milliseconds":0}}"""
    }

    @After
    fun tearDown() {
        server.close()
        http.release()
    }

    private fun controller(web: String? = "http://kodi:secret@10.0.0.2:8080/") = KodiController(
        device, KodiClient(KodiHttpTransport(http, server.url("/").toString(), null, null)), webBaseUrl = web,
    )

    private fun item(file: String) {
        stub.results[KodiMethod.PLAYER_GET_ITEM] = """{"item":{"id":7,"type":"movie","label":"x","title":"Film","file":"$file"}}"""
    }

    @Test
    fun `library file is served through the vfs path with credentials`() = runTest {
        item("smb://nas/films/film.mkv")
        stub.results[KodiMethod.FILES_PREPARE_DOWNLOAD] = """{"details":{"path":"vfs/smb%3a%2f%2fnas%2ffilms%2ffilm.mkv"},"mode":"redirect","protocol":"http"}"""
        val media = controller().currentMedia()!!
        assertEquals("http://kodi:secret@10.0.0.2:8080/vfs/smb%3a%2f%2fnas%2ffilms%2ffilm.mkv", media.url)
        assertEquals("Film", media.title)
        assertEquals(600_000L, media.positionMs)
    }

    @Test
    fun `file download goes through the web server when the transport cannot prepare it`() = runTest {
        item("smb://nas/film.mkv")
        stub.results[KodiMethod.FILES_PREPARE_DOWNLOAD] = """{"details":{"path":"vfs/film"},"mode":"redirect","protocol":"http"}"""
        val web = KodiHttpTransport(http, server.url("/").toString())
        // Kodi ne propose pas cette méthode sur son WebSocket.
        val webSocket = object : KodiTransport {
            override suspend fun call(method: String, params: JsonObject?): JsonElement {
                if (method == KodiMethod.FILES_PREPARE_DOWNLOAD) throw KodiRpcException(KodiClient.METHOD_NOT_FOUND, null)
                return web.call(method, params)
            }
        }
        val base = "http://10.0.0.2:8080/"
        assertEquals(
            base + "vfs/film",
            KodiController(device, KodiClient(webSocket), webClient = KodiClient(web), webBaseUrl = base).currentMedia()!!.url,
        )
        assertNull(KodiController(device, KodiClient(webSocket), webBaseUrl = base).currentMedia())
    }

    @Test
    fun `kodi header suffix of an http stream is never passed on`() = runTest {
        item("https://cdn/flux.m3u8|User-Agent=Kodi&Authorization=Bearer%20secret")
        assertEquals("https://cdn/flux.m3u8", controller(web = null).currentMedia()!!.url)
    }

    @Test
    fun `http streams are passed through, other cases give null`() = runTest {
        item("https://cdn/flux.m3u8")
        assertEquals("https://cdn/flux.m3u8", controller(web = null).currentMedia()!!.url)

        item("plugin://plugin.video.x/play")
        stub.results[KodiMethod.FILES_PREPARE_DOWNLOAD] = """{"details":{},"mode":"direct","protocol":"plugin"}"""
        assertNull(controller().currentMedia())

        item("/storage/film.mkv")
        assertNull(controller(web = null).currentMedia())

        stub.errors[KodiMethod.FILES_PREPARE_DOWNLOAD] = -32602
        assertNull(controller().currentMedia())

        stub.results[KodiMethod.PLAYER_GET_ACTIVE] = "[]"
        assertNull(controller().currentMedia())
    }
}
