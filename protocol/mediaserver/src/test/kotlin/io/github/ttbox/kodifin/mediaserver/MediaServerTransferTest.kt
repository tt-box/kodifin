package io.github.ttbox.kodifin.mediaserver

import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.TransferableMedia
import io.github.ttbox.kodifin.testing.awaitRequest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class MediaServerTransferTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() = server.close()

    private fun controller(kind: DeviceKind = DeviceKind.JELLYFIN) = MediaServerController.create(
        Device("srv", "Serveur", kind, server.hostName, server.port, mapOf("token" to "tok", "userId" to "u1", "sessionId" to "s1")),
        OkHttpClient(),
        "dev-1",
    )

    private fun sessions(nowPlaying: String?, playState: String = """{"PositionTicks":6000000000,"MediaSourceId":"ms1"}""") =
        server.enqueue(
            MockResponse.Builder().body(
                """[{"Id":"s1","Client":"Web","DeviceName":"Salon","SupportsRemoteControl":true""" +
                    (nowPlaying?.let { ""","NowPlayingItem":$it""" } ?: "") + ""","PlayState":$playState}]""",
            ).build(),
        )

    @Test
    fun `video gives a static stream with its container and a transcoded mp4 from the position`() = runTest {
        sessions("""{"Id":"i1","Name":"Film","Type":"Movie","Container":"mkv,webm"}""")
        val media = controller().currentMedia()!!
        assertEquals("Film", media.title)
        assertEquals(600_000L, media.positionMs)
        val direct = media.url.toHttpUrl()
        assertEquals("/Videos/i1/stream.mkv", direct.encodedPath)
        assertEquals("true", direct.queryParameter("static"))
        assertEquals("tok", direct.queryParameter("ApiKey"))
        assertNull("Jellyfin 12 refuse api_key", direct.queryParameter("api_key"))
        assertEquals("ms1", direct.queryParameter("MediaSourceId"))
        val converted = media.transcodedUrl!!.toHttpUrl()
        assertEquals("/Videos/i1/stream.mp4", converted.encodedPath)
        assertEquals("h264", converted.queryParameter("VideoCodec"))
        assertEquals("aac", converted.queryParameter("AudioCodec"))
        assertEquals("6000000000", converted.queryParameter("StartTimeTicks"))
        assertEquals("false", converted.queryParameter("static"))
        assertEquals("tok", converted.queryParameter("ApiKey"))
    }

    @Test
    fun `emby stream urls carry the token as api_key`() = runTest {
        sessions("""{"Id":"i1","Name":"Film","Type":"Movie","Container":"mkv"}""")
        val media = controller(DeviceKind.EMBY).currentMedia()!!
        for (url in listOf(media.url, media.transcodedUrl!!)) {
            assertEquals("tok", url.toHttpUrl().queryParameter("api_key"))
            assertNull(url.toHttpUrl().queryParameter("ApiKey"))
        }
    }

    @Test
    fun `audio converts to mp3 and an unsafe container is ignored`() = runTest {
        sessions("""{"Id":"a1","Name":"Titre","Type":"Audio","Container":"../x"}""", playState = """{"PositionTicks":0}""")
        val media = controller().currentMedia()!!
        assertEquals("/Audio/a1/stream", media.url.toHttpUrl().encodedPath)
        val converted = media.transcodedUrl!!.toHttpUrl()
        assertEquals("/Audio/a1/stream.mp3", converted.encodedPath)
        assertNull(converted.queryParameter("StartTimeTicks"))
        assertNull(media.url.toHttpUrl().queryParameter("MediaSourceId"))
    }

    @Test
    fun `media carries its item id, resumed on another session at the same position`() = runTest {
        sessions("""{"Id":"i1","Name":"Film","Type":"Movie"}""")
        val c = controller()
        val media = c.currentMedia()!!
        assertEquals("i1", media.itemId)
        server.enqueue(
            MockResponse.Builder().body(
                """[{"Id":"s1","Client":"Web","SupportsRemoteControl":true},{"Id":"tv","Client":"Tizen","SupportsRemoteControl":true}]""",
            ).build(),
        )
        server.enqueue(MockResponse.Builder().code(204).build())
        c.resume(media, "tv")
        server.awaitRequest()
        server.awaitRequest()
        val play = server.awaitRequest().url
        assertEquals("/Sessions/tv/Playing", play.encodedPath)
        assertEquals("PlayNow", play.queryParameter("playCommand"))
        assertEquals("i1", play.queryParameter("itemIds"))
        assertEquals("6000000000", play.queryParameter("startPositionTicks"))
    }

    @Test
    fun `resume refuses a session that cannot be controlled`() = runTest {
        server.enqueue(MockResponse.Builder().body("""[{"Id":"tv","SupportsRemoteControl":false}]""").build())
        val e = runCatching { controller().resume(TransferableMedia("u", itemId = "i1"), "tv") }.exceptionOrNull()
        assertEquals(RemoteError.NoControllableClient, (e as RemoteException).reason)
    }

    @Test
    fun `backdrop missing from the session is read from the item then the series, once per item`() = runTest {
        // Lecture lancée par un autre client : la session ne publie aucun fanart.
        val episode = """{"Id":"e1","Name":"Épisode","Type":"Episode","SeriesId":"ser"}"""
        sessions(episode)
        server.enqueue(MockResponse.Builder().body("""{"Id":"e1","Type":"Episode","SeriesId":"ser"}""").build())
        server.enqueue(MockResponse.Builder().body("""{"Id":"ser","Type":"Series","BackdropImageTags":["bt"]}""").build())
        val c = controller()
        assertEquals("ser/Backdrop/bt", c.playbackState().first().backdropKey)
        sessions(episode)
        assertEquals("ser/Backdrop/bt", c.playbackState().first().backdropKey)
        assertEquals(4, server.requestCount)
    }

    @Test
    fun `item without readable details is not requested again`() = runTest {
        val movie = """{"Id":"m1","Name":"Film","Type":"Movie"}"""
        sessions(movie)
        // Route récente puis ancienne.
        repeat(2) { server.enqueue(MockResponse.Builder().code(404).build()) }
        val c = controller()
        assertNull(c.playbackState().first().backdropKey)
        sessions(movie)
        assertEquals("Film", c.playbackState().first().title)
        assertEquals(4, server.requestCount)
    }

    @Test
    fun `backdrop of the parent given by the item`() = runTest {
        sessions("""{"Id":"e1","Name":"Épisode","Type":"Episode","SeriesId":"ser"}""")
        server.enqueue(MockResponse.Builder().body("""{"Id":"e1","ParentBackdropItemId":"p","ParentBackdropImageTags":["pt"]}""").build())
        assertEquals("p/Backdrop/pt", controller().playbackState().first().backdropKey)
    }

    @Test
    fun `nothing playing gives null`() = runTest {
        sessions(null)
        assertNull(controller().currentMedia())
    }
}
