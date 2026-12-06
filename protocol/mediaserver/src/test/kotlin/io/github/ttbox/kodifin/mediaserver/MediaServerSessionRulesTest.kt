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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Session imposée lue dès la connexion, volume absolu soumis à `SetVolume`, 404 de bibliothèque
 * sans effet sur la session cible, erreurs typées du transfert.
 */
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
        assertEquals("/Sessions", server.next().url.encodedPath)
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
        server.next()
        assertTrue(Capability.VOLUME in c.capabilities)
        server.enqueue(MockResponse.Builder().code(204).build())
        c.setVolume(140)
        val r = server.next()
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
            List(4) { server.next().url.encodedPath },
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
        assertEquals(listOf("/Sessions", "/Sessions/tv/Playing/Seek", "/Sessions"), List(3) { server.next().url.encodedPath })
        assertEquals("aucune commande vers web", 3, server.requestCount)
        assertNull(c.currentTargetId)
    }

    @Test
    fun `session chosen by the user stays the only target while its machine is away`() = runTest {
        val c = controller(auto)
        json("""[{"Id":"tv","DeviceId":"d-tv","SupportsRemoteControl":true},{"Id":"web","DeviceId":"d-web","SupportsRemoteControl":true}]""")
        c.selectTarget("tv")
        server.next()
        val away = """[{"Id":"web","DeviceId":"d-web","SupportsRemoteControl":true,"NowPlayingItem":{"Name":"x"}}]"""

        notFound()
        json(away)
        assertEquals(RemoteError.NoControllableClient, expectFailure<RemoteException> { c.send(RemoteKey.STOP) }.reason)
        server.next()
        server.next()
        // Toujours imposée, avec sa machine, pour la retrouver après un redémarrage de l'application.
        assertEquals("tv", c.persistableExtras()[MediaServerController.EXTRA_SESSION_ID])
        assertEquals("d-tv", c.persistableExtras()[MediaServerController.EXTRA_SESSION_DEVICE_ID])

        // Commande suivante : la machine est cherchée, la session web n'est pas choisie à sa place.
        json(away)
        assertEquals(RemoteError.NoControllableClient, expectFailure<RemoteException> { c.send(RemoteKey.UP) }.reason)
        assertEquals("/Sessions", server.next().url.encodedPath)
        assertEquals("aucune commande vers web", 4, server.requestCount)

        // La TV revient sous un nouvel identifiant.
        json("""[{"Id":"tv-3","DeviceId":"d-tv","SupportsRemoteControl":true}]""")
        noContent()
        c.send(RemoteKey.UP)
        server.next()
        assertEquals("/Sessions/tv-3/Command", server.next().url.encodedPath)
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
        assertEquals("/Sessions", server.next().url.encodedPath)
        assertEquals("/Items", server.next().url.encodedPath)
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
