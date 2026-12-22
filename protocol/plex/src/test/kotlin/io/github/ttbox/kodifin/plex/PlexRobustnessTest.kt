package io.github.ttbox.kodifin.plex

import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.testing.awaitRequest
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

class PlexRobustnessTest {
    private lateinit var server: MockWebServer
    private val identity = PlexIdentity("kodifin-test")

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() = server.close()

    private val time = TestTimeSource()

    private fun player(extras: Map<String, String> = mapOf("clientIdentifier" to "abc"), id: String = "PLEX:abc") =
        PlexController(
            Device(id, "HTPC", DeviceKind.PLEX, server.hostName, server.port, extras),
            OkHttpClient(),
            identity,
            timeSource = time,
        )

    private fun timeline(volume: Int) = MockResponse.Builder().body(
        """<MediaContainer commandID="1"><Timeline type="video" state="playing" volume="$volume" time="0"/></MediaContainer>""",
    ).build()

    @Test
    fun `playback commands carry the media type, navigation commands do not`() = runTest {
        server.enqueue(timeline(20))
        repeat(2) { server.enqueue(MockResponse.Builder().build()) }
        val controller = player()
        controller.send(RemoteKey.STOP)
        controller.send(RemoteKey.LEFT)
        assertEquals("/player/timeline/poll", server.awaitRequest().url.encodedPath)
        assertEquals("video", server.awaitRequest().url.queryParameter("type"))
        assertNull(server.awaitRequest().url.queryParameter("type"))
    }

    @Test
    fun `playback commands target the playing timeline, read again after expiry`() = runTest {
        val music = """<MediaContainer><Timeline type="music" state="playing" volume="20"/><Timeline type="video" state="stopped"/></MediaContainer>"""
        server.enqueue(MockResponse.Builder().body(music).build())
        repeat(2) { server.enqueue(MockResponse.Builder().build()) }
        val controller = player()
        controller.send(RemoteKey.NEXT)
        controller.seekTo(1_000)
        server.awaitRequest()
        repeat(2) { assertEquals("music", server.awaitRequest().url.queryParameter("type")) }

        time += PlexController.VOLUME_CACHE * 2
        server.enqueue(timeline(20))
        server.enqueue(MockResponse.Builder().build())
        controller.setVolume(40)
        server.awaitRequest()
        assertEquals("video", server.awaitRequest().url.queryParameter("type"))
    }

    @Test
    fun `unreadable timeline falls back to video without delaying the next commands`() = runTest {
        server.enqueue(MockResponse.Builder().code(404).build())
        repeat(2) { server.enqueue(MockResponse.Builder().build()) }
        val controller = player()
        controller.send(RemoteKey.PLAY_PAUSE)
        time += PlexController.VOLUME_CACHE * 2
        controller.send(RemoteKey.PLAY_PAUSE)
        server.awaitRequest()
        repeat(2) { assertEquals("video", server.awaitRequest().url.queryParameter("type")) }
    }

    @Test
    fun `relative volume starts from the volume read on the player timeline`() = runTest {
        server.enqueue(
            MockResponse.Builder().body(
                """<MediaContainer commandID="1"><Timeline type="music" state="stopped" volume="80"/>""" +
                    """<Timeline type="video" state="playing" volume="20" time="0"/></MediaContainer>""",
            ).build(),
        )
        repeat(2) { server.enqueue(MockResponse.Builder().build()) }
        val controller = player()
        controller.send(RemoteKey.VOLUME_UP)
        controller.send(RemoteKey.VOLUME_UP)
        assertEquals("/player/timeline/poll", server.awaitRequest().url.encodedPath)
        assertEquals("30", server.awaitRequest().url.queryParameter("volume"))
        assertEquals("40", server.awaitRequest().url.queryParameter("volume"))
    }

    @Test
    fun `remembered volume expires and is read again on the player`() = runTest {
        server.enqueue(timeline(20))
        server.enqueue(MockResponse.Builder().build())
        // Volume changé entre-temps à la télécommande physique du lecteur.
        server.enqueue(timeline(70))
        server.enqueue(MockResponse.Builder().build())
        val controller = player()
        controller.send(RemoteKey.VOLUME_UP)
        time += PlexController.VOLUME_CACHE
        controller.send(RemoteKey.VOLUME_DOWN)
        assertEquals("/player/timeline/poll", server.awaitRequest().url.encodedPath)
        assertEquals("30", server.awaitRequest().url.queryParameter("volume"))
        assertEquals("/player/timeline/poll", server.awaitRequest().url.encodedPath)
        assertEquals("60", server.awaitRequest().url.queryParameter("volume"))
    }

    @Test
    fun `unreadable timeline after expiry keeps the last known volume`() = runTest {
        server.enqueue(timeline(20))
        server.enqueue(MockResponse.Builder().build())
        server.enqueue(MockResponse.Builder().code(500).build())
        server.enqueue(MockResponse.Builder().build())
        val controller = player()
        controller.send(RemoteKey.VOLUME_UP)
        time += PlexController.VOLUME_CACHE
        controller.send(RemoteKey.VOLUME_UP)
        server.awaitRequest()
        assertEquals("30", server.awaitRequest().url.queryParameter("volume"))
        server.awaitRequest()
        assertEquals("40", server.awaitRequest().url.queryParameter("volume"))
    }

    @Test
    fun `unreadable timeline falls back to a neutral volume`() = runTest {
        server.enqueue(MockResponse.Builder().code(500).build())
        server.enqueue(MockResponse.Builder().build())
        val controller = player()
        controller.send(RemoteKey.VOLUME_DOWN)
        server.awaitRequest()
        assertEquals("40", server.awaitRequest().url.queryParameter("volume"))
    }

    @Test
    fun `unreadable timeline is not read again at each volume key`() = runTest {
        server.enqueue(MockResponse.Builder().code(404).build())
        repeat(2) { server.enqueue(MockResponse.Builder().build()) }
        val controller = player()
        controller.send(RemoteKey.VOLUME_UP)
        time += PlexController.VOLUME_CACHE * 2
        controller.send(RemoteKey.VOLUME_UP)
        assertEquals("/player/timeline/poll", server.awaitRequest().url.encodedPath)
        assertEquals("60", server.awaitRequest().url.queryParameter("volume"))
        assertEquals("70", server.awaitRequest().url.queryParameter("volume"))
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `silent timeline delays a volume key for a short time only`() = runTest {
        server.enqueue(MockResponse.Builder().headersDelay(8, TimeUnit.SECONDS).build())
        server.enqueue(MockResponse.Builder().build())
        val start = TimeSource.Monotonic.markNow()
        player().send(RemoteKey.VOLUME_UP)
        assertTrue("touche retardée de ${start.elapsedNow()}", start.elapsedNow() < 6.seconds)
        server.awaitRequest()
        assertEquals("60", server.awaitRequest().url.queryParameter("volume"))
    }

    @Test
    fun `known player switched off fails to connect`() = runTest {
        val controller = player()
        server.close()
        val e = expectFailure<RemoteException> { controller.connect() }
        assertTrue("${e.reason}", e.reason is RemoteError.Unreachable)
    }

    @Test
    fun `known player is connected as soon as it answers`() = runTest {
        server.enqueue(MockResponse.Builder().code(404).build())
        server.enqueue(MockResponse.Builder().body("<MediaContainer/>").build())
        server.enqueue(MockResponse.Builder().build())
        val controller = player()
        repeat(2) { controller.connect() }
        controller.send(RemoteKey.SELECT)
        repeat(2) { assertEquals("/resources", server.awaitRequest().url.encodedPath) }
        assertEquals("abc", server.awaitRequest().headers["X-Plex-Target-Client-Identifier"])
    }

    @Test
    fun `unknown player needs a usable identifier`() = runTest {
        val controller = player(extras = emptyMap(), id = "PLEX:10.0.0.8:32500")
        for (body in listOf("<MediaContainer/>", """<MediaContainer><Player machineIdentifier="télé"/></MediaContainer>""")) {
            server.enqueue(MockResponse.Builder().body(body).build())
            assertEquals(RemoteError.UnexpectedResponse("Plex"), expectFailure<RemoteException> { controller.connect() }.reason)
        }
        server.enqueue(MockResponse.Builder().code(404).build())
        assertEquals(RemoteError.Http(404), expectFailure<RemoteException> { controller.connect() }.reason)
    }

    @Test
    fun `identifier or token refused by http headers is a typed error without the token`() = runTest {
        val identifier = expectFailure<RemoteException> { player(mapOf("clientIdentifier" to "télé")).send(RemoteKey.SELECT) }
        assertEquals(RemoteError.UnexpectedResponse("Plex"), identifier.reason)

        val account = PlexAccount(OkHttpClient(), identity, server.url("/").toString())
        val calls = listOf<suspend () -> Unit>(
            { player(mapOf("clientIdentifier" to "abc", "token" to "jetoné")).send(RemoteKey.SELECT) },
            { account.homeUsers("jetoné") },
            { account.switchHomeUser("jetoné", "aa11") },
        )
        for (call in calls) {
            val e = expectFailure<RemoteException> { call() }
            assertEquals(RemoteError.SessionExpired, e.reason)
            assertFalse(generateSequence<Throwable>(e) { it.cause }.any { "jeton" in it.toString() })
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `negative seek is clamped`() = runTest {
        server.enqueue(timeline(20))
        server.enqueue(MockResponse.Builder().build())
        player().seekTo(-1)
        server.awaitRequest()
        val request = server.awaitRequest()
        assertEquals("0", request.url.queryParameter("offset"))
        assertEquals("video", request.url.queryParameter("type"))
    }

    @Test
    fun `manual device resolves the player identifier before sending commands`() = runTest {
        server.enqueue(
            MockResponse.Builder().body(
                """<MediaContainer><Player title="Salon" machineIdentifier="m-42" protocolCapabilities="navigation,playback"/></MediaContainer>""",
            ).build(),
        )
        server.enqueue(MockResponse.Builder().build())
        val controller = player(extras = emptyMap(), id = "PLEX:10.0.0.8:32500")
        controller.connect()
        controller.send(RemoteKey.SELECT)
        assertEquals("/resources", server.awaitRequest().url.encodedPath)
        assertEquals("m-42", server.awaitRequest().headers["X-Plex-Target-Client-Identifier"])
    }

    @Test
    fun `manual device id is never used as a client identifier`() = runTest {
        server.enqueue(MockResponse.Builder().build())
        player(extras = emptyMap(), id = "PLEX:10.0.0.8:32500").send(RemoteKey.SELECT)
        assertNull(server.awaitRequest().headers["X-Plex-Target-Client-Identifier"])
    }

    @Test
    fun `gdm parsing rejects blank identifiers and invalid ports`() {
        val base = "HTTP/1.0 200 OK\r\nContent-Type: plex/media-player\r\nName: TV\r\n"
        assertNull(PlexController.parseGdm(base + "Resource-Identifier: \r\n", "10.0.0.8"))
        assertNull(PlexController.parseGdm(base + "Resource-Identifier: télé\r\n", "10.0.0.8"))
        val device = PlexController.parseGdm(base + "Resource-Identifier: id1\r\nPort: 99999\r\n", "10.0.0.8")!!
        assertEquals(32500, device.port)
    }

    @Test
    fun `timeline volume parsing`() {
        assertEquals(65, PlexController.parseTimelineVolume("""<MediaContainer><Timeline state="paused" volume="65" type="video"/></MediaContainer>"""))
        assertNull(PlexController.parseTimelineVolume("<MediaContainer/>"))
    }

    @Test
    fun `timeline type prefers what is playing`() {
        val paused = """<Timeline type="photo" state="paused"/>"""
        val playing = """<Timeline type="music" state="playing"/>"""
        assertEquals("music", PlexController.parseTimelineType("<MediaContainer>$paused$playing</MediaContainer>"))
        assertEquals("photo", PlexController.parseTimelineType("<MediaContainer>$paused</MediaContainer>"))
        assertNull(PlexController.parseTimelineType("""<MediaContainer><Timeline type="video" state="stopped"/></MediaContainer>"""))
    }

    @Test
    fun `plex account refuses clear http outside loopback`() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            PlexAccount(OkHttpClient(), identity, "http://plex.example.com")
        }
        assertEquals("L'API plex.tv doit être jointe en HTTPS", e.message)
        // HTTPS et boucle locale sont acceptés.
        PlexAccount(OkHttpClient(), identity, "https://plex.tv")
        PlexAccount(OkHttpClient(), identity, "http://127.0.0.1:1234")
    }

    @Test
    fun `unexpected pin json becomes a RemoteException`() = runTest {
        server.enqueue(MockResponse.Builder().body("""{"errors":[{"code":1020}]}""").build())
        val e = expectFailure<RemoteException> { PlexAccount(OkHttpClient(), identity, server.url("/").toString()).createPin() }
        assertEquals(RemoteError.UnexpectedResponse("plex.tv"), e.reason)
        assertTrue("cause : ${e.cause}", e.cause is kotlinx.serialization.SerializationException)
    }
}
