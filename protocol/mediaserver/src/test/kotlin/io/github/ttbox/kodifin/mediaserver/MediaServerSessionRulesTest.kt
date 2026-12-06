package io.github.ttbox.kodifin.mediaserver

import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.HttpStatusException
import io.github.ttbox.kodifin.model.MediaEntry
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.TransferableMedia
import io.github.ttbox.kodifin.model.UnsupportedAction
import io.github.ttbox.kodifin.model.UnsupportedActionException
import io.github.ttbox.kodifin.testing.awaitRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.Dispatcher
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MediaServerSessionRulesTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() = server.close()

    private fun controller(extras: Map<String, String> = mapOf("token" to "tok", "userId" to "u1", "sessionId" to "s1")) =
        MediaServerController.create(Device("srv", "Serveur", DeviceKind.JELLYFIN, server.hostName, server.port, extras), OkHttpClient(), "dev-1")

    private fun json(body: String) = server.enqueue(MockResponse.Builder().body(body).build())

    private fun session(commands: String) =
        """[{"Id":"s1","Client":"Lecteur","DeviceName":"Salon","SupportsRemoteControl":true,"PlayState":{},""" +
            """"Capabilities":{"SupportedCommands":[$commands]}}]"""

    @Test
    fun `pinned session commands are read at connect rather than at the first poll`() = runTest {
        val c = controller()
        json(session(""""VolumeUp","VolumeDown","ToggleMute""""))
        c.connect()
        assertEquals("/Sessions", server.awaitRequest().url.encodedPath)
        assertFalse("lecteur sans interface", Capability.NAVIGATION in c.capabilities)
        assertFalse(Capability.TEXT_INPUT in c.capabilities)
        assertFalse("SetVolume non déclaré", Capability.VOLUME in c.capabilities)
        assertFalse(RemoteKey.UP in c.supportedKeys)
        assertTrue(RemoteKey.VOLUME_UP in c.supportedKeys)

        val e = expectFailure<UnsupportedActionException> { c.setVolume(40) }
        assertEquals(UnsupportedAction.Volume, e.action)
        assertEquals("aucune requête pour un volume refusé", 1, server.requestCount)
    }

    @Test
    fun `absolute volume is offered and sent when SetVolume is declared`() = runTest {
        val c = controller()
        json(session(""""SetVolume""""))
        c.connect()
        server.awaitRequest()
        assertTrue(Capability.VOLUME in c.capabilities)
        server.enqueue(MockResponse.Builder().code(204).build())
        c.setVolume(140)
        val r = server.awaitRequest()
        assertEquals("/Sessions/s1/Command", r.url.encodedPath)
        assertEquals("""{"Name":"SetVolume","Arguments":{"Volume":"100"}}""", r.body!!.utf8())
    }

    @Test
    fun `pinned session missing at connect is kept until a command proves it gone`() = runTest {
        val c = controller()
        json("""[{"Id":"autre","SupportsRemoteControl":true}]""")
        c.connect()
        assertEquals("s1", c.currentTargetId)
        // Commandes inconnues : rien n'est masqué.
        assertTrue(Capability.VOLUME in c.capabilities)
    }

    private fun noContent() = server.enqueue(MockResponse.Builder().code(204).build())
    private fun notFound() = server.enqueue(MockResponse.Builder().code(404).build())
    private val auto = mapOf("token" to "tok", "userId" to "u1")

    @Test
    fun `vanished session is found again on the same machine under a new id`() = runTest {
        val c = controller(auto)
        json("""[{"Id":"tv","DeviceId":"d-tv","SupportsRemoteControl":true}]""")
        notFound()
        json(
            """[{"Id":"web","DeviceId":"d-web","SupportsRemoteControl":true,"NowPlayingItem":{"Name":"x"}},
                {"Id":"tv-2","DeviceId":"d-tv","SupportsRemoteControl":true}]""",
        )
        noContent()
        c.send(RemoteKey.STOP)
        assertEquals(
            listOf("/Sessions", "/Sessions/tv/Playing/Stop", "/Sessions", "/Sessions/tv-2/Playing/Stop"),
            List(4) { server.awaitRequest().url.encodedPath },
        )
        assertEquals("tv-2", c.currentTargetId)
    }

    @Test
    fun `vanished session is never replaced by another machine for the command in flight`() = runTest {
        val c = controller(auto)
        json("""[{"Id":"tv","DeviceId":"d-tv","SupportsRemoteControl":true}]""")
        notFound()
        json("""[{"Id":"web","DeviceId":"d-web","SupportsRemoteControl":true,"NowPlayingItem":{"Name":"x"}}]""")
        val e = expectFailure<RemoteException> { c.seekTo(60_000) }
        assertEquals(RemoteError.NoControllableClient, e.reason)
        assertEquals(listOf("/Sessions", "/Sessions/tv/Playing/Seek", "/Sessions"), List(3) { server.awaitRequest().url.encodedPath })
        assertEquals("aucune commande vers web", 3, server.requestCount)
        assertNull(c.currentTargetId)
    }

    @Test
    fun `a command whose session vanished follows the session another command already chose`() = runTest {
        val c = controller(auto)
        val sessionLists = AtomicInteger()
        val stops = AtomicInteger()
        val pauseReceived = CountDownLatch(1)
        val pauseRelease = CountDownLatch(1)
        val paths = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                paths += path
                return when (path) {
                    // Machines inconnues (pas de DeviceId) : rien ne distingue « tv » de « web ».
                    "/Sessions" -> MockResponse.Builder().body(
                        if (sessionLists.getAndIncrement() == 0) """[{"Id":"tv","SupportsRemoteControl":true}]"""
                        else """[{"Id":"web","SupportsRemoteControl":true}]""",
                    ).build()
                    "/Sessions/tv/Playing/Stop" ->
                        MockResponse.Builder().code(if (stops.getAndIncrement() == 0) 204 else 404).build()
                    "/Sessions/tv/Playing/PlayPause" -> {
                        pauseReceived.countDown()
                        pauseRelease.await(5, TimeUnit.SECONDS)
                        MockResponse.Builder().code(404).build()
                    }
                    "/Sessions/web/Playing/Stop", "/Sessions/web/Playing/PlayPause" -> MockResponse.Builder().code(204).build()
                    else -> MockResponse.Builder().code(500).build()
                }
            }
        }
        c.send(RemoteKey.STOP)
        // Commande lente, encore adressée à « tv » quand celle-ci disparaît.
        val slow = async(Dispatchers.IO) { c.send(RemoteKey.PLAY_PAUSE) }
        assertTrue(pauseReceived.await(5, TimeUnit.SECONDS))
        val e = expectFailure<RemoteException> { c.send(RemoteKey.STOP) }
        assertEquals(RemoteError.NoControllableClient, e.reason)
        c.send(RemoteKey.STOP)
        assertEquals("web", c.currentTargetId)
        pauseRelease.countDown()
        slow.await()
        assertEquals("/Sessions/web/Playing/PlayPause", paths.last())
        assertEquals("web", c.currentTargetId)
    }

    @Test
    fun `session chosen by the user stays the only target while its machine is away`() = runTest {
        val c = controller(auto)
        json("""[{"Id":"tv","DeviceId":"d-tv","SupportsRemoteControl":true},{"Id":"web","DeviceId":"d-web","SupportsRemoteControl":true}]""")
        c.selectTarget("tv")
        server.awaitRequest()
        val away = """[{"Id":"web","DeviceId":"d-web","SupportsRemoteControl":true,"NowPlayingItem":{"Name":"x"}}]"""

        notFound()
        json(away)
        assertEquals(RemoteError.NoControllableClient, expectFailure<RemoteException> { c.send(RemoteKey.STOP) }.reason)
        server.awaitRequest()
        server.awaitRequest()
        // Toujours imposée, avec sa machine, pour la retrouver après un redémarrage de l'application.
        assertEquals("tv", c.persistableExtras()[MediaServerController.EXTRA_SESSION_ID])
        assertEquals("d-tv", c.persistableExtras()[MediaServerController.EXTRA_SESSION_DEVICE_ID])

        // Commande suivante : la machine est cherchée, la session web n'est pas choisie à sa place.
        json(away)
        assertEquals(RemoteError.NoControllableClient, expectFailure<RemoteException> { c.send(RemoteKey.UP) }.reason)
        assertEquals("/Sessions", server.awaitRequest().url.encodedPath)
        assertEquals("aucune commande vers web", 4, server.requestCount)

        // La TV revient sous un nouvel identifiant.
        json("""[{"Id":"tv-3","DeviceId":"d-tv","SupportsRemoteControl":true}]""")
        noContent()
        c.send(RemoteKey.UP)
        server.awaitRequest()
        assertEquals("/Sessions/tv-3/Command", server.awaitRequest().url.encodedPath)
        assertEquals("tv-3", c.persistableExtras()[MediaServerController.EXTRA_SESSION_ID])
    }

    @Test
    fun `playback polling follows the pinned machine under a new id`() = runTest {
        val c = controller(auto + mapOf("sessionId" to "tv", MediaServerController.EXTRA_SESSION_DEVICE_ID to "d-tv"))
        json("""[{"Id":"web","DeviceId":"d-web","SupportsRemoteControl":true,"NowPlayingItem":{"Name":"Autre"}},
                 {"Id":"tv-2","DeviceId":"d-tv","SupportsRemoteControl":true,"NowPlayingItem":{"Name":"Film"}}]""")
        assertEquals("Film", c.playbackState().first().title)
        assertEquals("tv-2", c.currentTargetId)
    }

    @Test
    fun `library 404 while listing the queue does not forget the session`() = runTest {
        val c = controller()
        json(
            """[{"Id":"s1","SupportsRemoteControl":true,"NowPlayingItem":{"Id":"a"},
                "NowPlayingQueue":[{"Id":"a","PlaylistItemId":"p1"}]}]""",
        )
        server.enqueue(MockResponse.Builder().code(404).build())
        assertEquals(listOf(MediaEntry("a", "a")), c.queue())
        assertEquals("/Sessions", server.awaitRequest().url.encodedPath)
        assertEquals("/Items", server.awaitRequest().url.encodedPath)
        assertEquals("aucune resélection de session", 2, server.requestCount)
        assertEquals("s1", c.currentTargetId)
        assertEquals("s1", c.persistableExtras()[MediaServerController.EXTRA_SESSION_ID])
    }

    @Test
    fun `other library failures while listing the queue are still reported`() = runTest {
        val c = controller()
        json("""[{"Id":"s1","SupportsRemoteControl":true,"NowPlayingQueue":[{"Id":"a"}]}]""")
        server.enqueue(MockResponse.Builder().code(500).build())
        assertEquals(500, expectFailure<HttpStatusException> { c.queue() }.code)
    }

    @Test
    fun `resume without a server item is a typed error`() = runTest {
        val c = controller()
        val e = expectFailure<RemoteException> { c.resume(TransferableMedia(url = "http://nas/a.mkv"), "tv") }
        assertEquals(RemoteError.ItemNotFound, e.reason)
        assertEquals(0, server.requestCount)
    }
}
