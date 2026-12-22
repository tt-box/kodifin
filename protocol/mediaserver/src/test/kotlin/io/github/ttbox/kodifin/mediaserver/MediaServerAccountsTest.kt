package io.github.ttbox.kodifin.mediaserver

import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.HttpStatusException
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.Setup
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
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class MediaServerAccountsTest {
    private lateinit var server: MockWebServer
    private val http = OkHttpClient()
    private val sleeps = mutableListOf<Long>()
    private val time = TestTimeSource()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() = server.close()

    private fun json(body: String, code: Int = 200) =
        MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()

    private fun client(flavor: MediaServerFlavor = MediaServerFlavor.JELLYFIN, path: String = "") =
        MediaServerClient(http, server.url(path).toString(), flavor, "dev-1")

    private fun quickConnect(client: MediaServerClient, timeoutMs: Long = 9_000) =
        QuickConnect(
            client,
            pollIntervalMs = 3_000,
            timeoutMs = timeoutMs,
            sleep = {
                sleeps += it
                time += it.milliseconds
            },
            timeSource = time,
        )

    private fun assertNoMoreRequests() = assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))

    @Test
    fun `public users are listed without token and with password hints`() = runTest {
        server.enqueue(
            json(
                """[{"Id":"u1","Name":"Alice","HasPassword":true,"HasConfiguredPassword":true},
                   {"Id":"u2","Name":"Enfants","HasPassword":false,"HasConfiguredPassword":false},
                   {"Id":"u3","Name":"Bob","HasPassword":false,"HasConfiguredPassword":true},
                   {"Id":"u4","Name":""}]""",
            ),
        )
        val users = client().publicUsers()

        assertEquals(listOf("Alice", "Enfants", "Bob"), users.map { it.name })
        assertEquals(listOf(true, false, true), users.map { it.requiresPassword })
        val request = server.awaitRequest()
        assertEquals("GET", request.method)
        assertEquals("/Users/Public", request.url.encodedPath)
        val auth = request.headers["Authorization"]!!
        assertTrue(auth.startsWith("MediaBrowser Client=\"Kodifin\""))
        assertFalse("aucun jeton ne doit être envoyé", auth.contains("Token="))
    }

    @Test
    fun `emby public users use the emby authorization header`() = runTest {
        server.enqueue(json("""[{"Id":"e1","Name":"Salon","HasPassword":false}]"""))
        val users = client(MediaServerFlavor.EMBY).publicUsers()
        assertEquals(listOf(PublicUserDto("e1", "Salon")), users)
        val request = server.awaitRequest()
        assertTrue(request.headers["X-Emby-Authorization"]!!.contains("DeviceId=\"dev-1\""))
        assertNull(request.headers["X-Emby-Token"])
    }

    @Test
    fun `base path is located before listing users`() = runTest {
        server.enqueue(MockResponse.Builder().body("<html>interface web</html>").build()) // racine
        server.enqueue(json("""{"Id":"srv"}""")) // /jellyfin/System/Info/Public
        server.enqueue(json("""[{"Id":"u1","Name":"Alice"}]"""))

        val client = client()
        assertEquals("/jellyfin", client.locateBasePath())
        assertEquals(listOf("Alice"), client.publicUsers().map { it.name })

        assertEquals("/System/Info/Public", server.awaitRequest().url.encodedPath)
        assertEquals("/jellyfin/System/Info/Public", server.awaitRequest().url.encodedPath)
        assertEquals("/jellyfin/Users/Public", server.awaitRequest().url.encodedPath)
    }

    @Test
    fun `locate base path keeps a working url and reports an unreachable api`() = runTest {
        server.enqueue(json("""{"Id":"srv"}"""))
        assertEquals("", client().locateBasePath())
        assertEquals("/System/Info/Public", server.awaitRequest().url.encodedPath)

        repeat(3) { server.enqueue(MockResponse.Builder().code(404).build()) }
        assertNull(client().locateBasePath())
        assertEquals(
            listOf("/System/Info/Public", "/jellyfin/System/Info/Public", "/emby/System/Info/Public"),
            List(3) { server.awaitRequest().url.encodedPath },
        )
    }

    @Test
    fun `locate base path propagates refused access instead of asking for a base path`() = runTest {
        server.enqueue(MockResponse.Builder().code(401).build())
        val e = runCatching { client().locateBasePath() }.exceptionOrNull()
        assertTrue("$e", e is HttpStatusException && e.code == 401)
        assertEquals("/System/Info/Public", server.awaitRequest().url.encodedPath)
        assertNoMoreRequests()
    }

    @Test
    fun `locate base path propagates network failures`() = runTest {
        val unreachable = MediaServerClient(http, "http://127.0.0.1:1", MediaServerFlavor.JELLYFIN, "dev-1")
        val e = runCatching { unreachable.locateBasePath() }.exceptionOrNull()
        assertTrue("$e", e is RemoteException && e.reason is RemoteError.Unreachable)
    }

    @Test
    fun `non json or id-less answers are not a server`() = runTest {
        server.enqueue(json("""{"Id":""}"""))
        assertFalse(client().isServer())
        server.enqueue(json("""[1,2]"""))
        assertFalse(client().isServer())
        server.enqueue(MockResponse.Builder().code(500).build())
        assertFalse(client().isServer())
    }

    @Test
    fun `quick connect shows a code then exchanges the approved secret for a token`() = runTest {
        server.enqueue(json("true"))
        server.enqueue(json("""{"Secret":"s3cr3t","Code":"123456","Authenticated":false}"""))
        server.enqueue(json("""{"Secret":"s3cr3t","Code":"123456","Authenticated":false}"""))
        server.enqueue(json("""{"Secret":"s3cr3t","Code":"123456","Authenticated":true}"""))
        server.enqueue(json("""{"AccessToken":"tok-qc","User":{"Id":"u9","Name":"Alice"}}"""))

        val client = client()
        val qc = quickConnect(client)
        val request = qc.start()
        assertEquals("123456", request.code)
        val result = qc.awaitApproval(request)

        assertEquals("tok-qc", result.accessToken)
        assertEquals(UserDto("u9", "Alice"), result.user)
        assertEquals("le client garde le jeton obtenu", "tok-qc", client.accessToken)
        assertEquals(listOf(3_000L, 3_000L), sleeps)

        assertEquals("/QuickConnect/Enabled", server.awaitRequest().url.encodedPath)
        val initiate = server.awaitRequest()
        assertEquals("POST", initiate.method)
        assertEquals("/QuickConnect/Initiate", initiate.url.encodedPath)
        assertTrue(initiate.headers["Authorization"]!!.contains("DeviceId=\"dev-1\""))
        repeat(2) {
            val poll = server.awaitRequest()
            assertEquals("/QuickConnect/Connect", poll.url.encodedPath)
            assertEquals("s3cr3t", poll.url.queryParameter("secret"))
        }
        val auth = server.awaitRequest()
        assertEquals("POST", auth.method)
        assertEquals("/Users/AuthenticateWithQuickConnect", auth.url.encodedPath)
        assertEquals("""{"Secret":"s3cr3t"}""", auth.body!!.utf8())
        assertNoMoreRequests()
    }

    @Test
    fun `quick connect falls back to GET on older servers`() = runTest {
        server.enqueue(json("true"))
        server.enqueue(MockResponse.Builder().code(405).build())
        server.enqueue(json("""{"Secret":"s","Code":"654321"}"""))

        assertEquals("654321", quickConnect(client()).start().code)

        server.awaitRequest()
        assertEquals("POST", server.awaitRequest().method)
        val retry = server.awaitRequest()
        assertEquals("GET", retry.method)
        assertEquals("/QuickConnect/Initiate", retry.url.encodedPath)
    }

    @Test
    fun `disabled quick connect is reported without opening a request`() = runTest {
        server.enqueue(json("false"))
        val e = expectFailure<QuickConnectUnavailableException> { quickConnect(client()).start() }
        assertEquals(RemoteError.SetupRequired(Setup.QUICK_CONNECT_DISABLED), e.reason)
        assertEquals("/QuickConnect/Enabled", server.awaitRequest().url.encodedPath)
        assertNoMoreRequests()
    }

    @Test
    fun `missing quick connect endpoint means unavailable`() = runTest {
        server.enqueue(MockResponse.Builder().code(404).build())
        expectFailure<QuickConnectUnavailableException> { quickConnect(client(MediaServerFlavor.EMBY)).start() }
        server.awaitRequest()
        assertNoMoreRequests()
    }

    @Test
    fun `incomplete initiate answer is rejected`() = runTest {
        server.enqueue(json("true"))
        server.enqueue(json("""{"Code":"123456"}"""))
        val e = expectFailure<io.github.ttbox.kodifin.model.RemoteException> { quickConnect(client()).start() }
        assertEquals(RemoteError.UnexpectedResponse("Jellyfin"), e.reason)
    }

    @Test
    fun `code expires after the timeout without authenticating`() = runTest {
        repeat(3) { server.enqueue(json("""{"Secret":"s","Code":"1","Authenticated":false}""")) }
        val qc = quickConnect(client(), timeoutMs = 9_000)
        val e = expectFailure<QuickConnectExpiredException> { qc.awaitApproval(QuickConnectDto("s", "1")) }
        assertEquals(RemoteError.CodeExpired, e.reason)
        assertEquals(listOf(3_000L, 3_000L, 3_000L), sleeps)
        repeat(3) { assertEquals("/QuickConnect/Connect", server.awaitRequest().url.encodedPath) }
        assertNoMoreRequests()
    }

    @Test
    fun `forgotten request is reported as expired`() = runTest {
        server.enqueue(MockResponse.Builder().code(404).build())
        expectFailure<QuickConnectExpiredException> { quickConnect(client()).awaitApproval(QuickConnectDto("s", "1")) }
        assertEquals(1, sleeps.size)
        server.awaitRequest()
        assertNoMoreRequests()
    }

    @Test
    fun `transient failures do not lose the request`() = runTest {
        var calls = 0
        val flaky = http.newBuilder().addInterceptor { chain ->
            if (++calls == 1) throw IOException("Wi-Fi perdu") else chain.proceed(chain.request())
        }.build()
        val client = MediaServerClient(flaky, server.url("").toString(), MediaServerFlavor.JELLYFIN, "dev-1")
        server.enqueue(MockResponse.Builder().code(503).build())
        server.enqueue(json("""{"Secret":"s","Code":"1","Authenticated":true}"""))
        server.enqueue(MockResponse.Builder().code(502).build()) // échange du secret
        server.enqueue(json("""{"Secret":"s","Code":"1","Authenticated":true}"""))
        server.enqueue(json("""{"AccessToken":"tok-qc","User":{"Id":"u9","Name":"Alice"}}"""))

        assertEquals("tok-qc", quickConnect(client, timeoutMs = 60_000).awaitApproval(QuickConnectDto("s", "1")).accessToken)
        assertEquals(4, sleeps.size)
    }

    @Test
    fun `slow failing calls count towards the deadline`() = runTest {
        var calls = 0
        val slow = http.newBuilder().addInterceptor {
            calls++
            time += 30.seconds
            throw IOException("délai")
        }.build()
        val client = MediaServerClient(slow, server.url("").toString(), MediaServerFlavor.JELLYFIN, "dev-1")
        expectFailure<QuickConnectExpiredException> { quickConnect(client, timeoutMs = 60_000).awaitApproval(QuickConnectDto("s", "1")) }
        assertEquals(2, calls)
    }

    @Test
    fun `unexpected or refused answers stop the wait at once`() = runTest {
        server.enqueue(MockResponse.Builder().body("<html/>").build())
        val unexpected = expectFailure<RemoteException> { quickConnect(client()).awaitApproval(QuickConnectDto("s", "1")) }
        assertEquals(RemoteError.UnexpectedResponse("Jellyfin"), unexpected.reason)
        server.enqueue(MockResponse.Builder().code(403).build())
        val refused = expectFailure<HttpStatusException> { quickConnect(client()).awaitApproval(QuickConnectDto("s", "1")) }
        assertEquals(403, refused.code)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `invalid polling settings are refused`() = runTest {
        val c = client()
        expectFailure<IllegalArgumentException> { QuickConnect(c, pollIntervalMs = 0) }
        expectFailure<IllegalArgumentException> { QuickConnect(c, pollIntervalMs = 5_000, timeoutMs = 1_000) }
    }

    @Test
    fun `secrets never appear in toString`() {
        val qc = QuickConnectDto("s3cr3t", "123456", true).toString()
        assertFalse(qc.contains("s3cr3t"))
        assertTrue(qc.contains("123456"))
        val auth = AuthResult("tok-secret", UserDto("u1", "Alice")).toString()
        assertFalse(auth.contains("tok-secret"))
        assertTrue(auth.contains("Alice"))
        val client = MediaServerClient(http, "http://10.0.0.2:8096", MediaServerFlavor.JELLYFIN, "d", "tok-secret").toString()
        assertFalse(client.contains("tok-secret"))
    }

    @Test
    fun `emby user without password authenticates with an empty password`() = runTest {
        server.enqueue(json("""{"AccessToken":"tok-e","User":{"Id":"e1","Name":"Salon"}}"""))
        server.enqueue(json("""[{"Id":"tv","SupportsRemoteControl":true}]"""))
        server.enqueue(MockResponse.Builder().code(204).build())

        val device = Device("s", "Emby", DeviceKind.EMBY, server.hostName, server.port, mapOf("username" to "Salon"))
        val controller = MediaServerController.create(device, http, "dev-1")
        controller.connect()
        controller.send(RemoteKey.SELECT)

        val auth = server.awaitRequest()
        assertEquals("/Users/AuthenticateByName", auth.url.encodedPath)
        assertEquals("""{"Username":"Salon","Pw":""}""", auth.body!!.utf8())
        assertTrue(auth.headers["X-Emby-Authorization"]!!.startsWith("Emby Client=\"Kodifin\""))
        assertNull("aucun jeton avant authentification", auth.headers["X-Emby-Token"])
        assertEquals("tok-e", server.awaitRequest().headers["X-Emby-Token"])
        assertEquals("/Sessions/tv/Command", server.awaitRequest().url.encodedPath)
        assertEquals("tok-e", controller.persistableExtras()["token"])
    }

    @Test
    fun `quick connect token drives the controller without any password`() = runTest {
        server.enqueue(json("""[{"Id":"tv","SupportsRemoteControl":true}]"""))
        server.enqueue(MockResponse.Builder().code(204).build())
        val device = Device(
            "s", "Jellyfin", DeviceKind.JELLYFIN, server.hostName, server.port,
            mapOf("token" to "tok-qc", "userId" to "u9", "username" to "Alice"),
        )
        val controller = MediaServerController.create(device, http, "dev-1")
        controller.connect()
        controller.send(RemoteKey.PLAY_PAUSE)

        val sessions = server.awaitRequest()
        assertEquals("/Sessions", sessions.url.encodedPath)
        assertEquals("u9", sessions.url.queryParameter("ControllableByUserId"))
        assertTrue(sessions.headers["Authorization"]!!.contains("Token=\"tok-qc\""))
        assertEquals("/Sessions/tv/Playing/PlayPause", server.awaitRequest().url.encodedPath)
        assertNoMoreRequests()
    }
}
