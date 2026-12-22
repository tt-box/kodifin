package io.github.ttbox.kodifin.model

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.net.InetAddress
import java.net.Socket
import java.util.Collections

class LocalMediaServerTest {
    private val server = LocalMediaServer()
    private val http = OkHttpClient()
    private val data = ByteArray(1000) { (it % 251).toByte() }
    private val opened = mutableListOf<Long>()

    private fun publish(length: Long = data.size.toLong(), name: String = "Mon film été.mkv"): String {
        server.start(InetAddress.getLoopbackAddress())
        return server.publish(
            LocalMedia(name, "video/x-matroska", length) { offset ->
                opened += offset
                ByteArrayInputStream(data, offset.toInt(), data.size - offset.toInt())
            },
        )
    }

    @After
    fun tearDown() = server.stop()

    private fun get(url: String, range: String? = null, method: String = "GET") = http.newCall(
        Request.Builder().url(url).method(method, null).apply { range?.let { header("Range", it) } }.build(),
    ).execute()

    @Test
    fun `whole file is served with dlna headers and an encoded name`() {
        val url = publish()
        assertTrue(url.matches(Regex("http://127\\.0\\.0\\.1:\\d+/m/[0-9a-f]{32}/Mon%20film%20%C3%A9t%C3%A9\\.mkv")))
        get(url).use {
            assertEquals(200, it.code)
            assertEquals("video/x-matroska", it.header("Content-Type"))
            assertEquals("bytes", it.header("Accept-Ranges"))
            assertEquals("Streaming", it.header("transferMode.dlna.org"))
            assertTrue(it.header("contentFeatures.dlna.org")!!.startsWith("DLNA.ORG_OP=01"))
            assertArrayEquals(data, it.body.bytes())
        }
        assertEquals(1, server.publishedCount)
    }

    @Test
    fun `ranges seek into the file`() {
        val url = publish()
        get(url, "bytes=100-199").use {
            assertEquals(206, it.code)
            assertEquals("bytes 100-199/1000", it.header("Content-Range"))
            assertArrayEquals(data.copyOfRange(100, 200), it.body.bytes())
        }
        get(url, "bytes=990-").use { assertArrayEquals(data.copyOfRange(990, 1000), it.body.bytes()) }
        get(url, "bytes=-5").use { assertArrayEquals(data.copyOfRange(995, 1000), it.body.bytes()) }
        get(url, "bytes=5000-").use {
            assertEquals(416, it.code)
            assertEquals("bytes */1000", it.header("Content-Range"))
        }
        assertEquals(listOf(100L, 990L, 995L), opened)
    }

    @Test
    fun `head answers without a body and unknown length disables ranges`() {
        get(publish(), method = "HEAD").use {
            assertEquals(200, it.code)
            assertEquals("1000", it.header("Content-Length"))
        }
        assertTrue(opened.isEmpty())
        val unknown = publish(length = -1, name = "flux.mp3")
        get(unknown, "bytes=10-").use {
            assertEquals(200, it.code)
            assertNull(it.header("Accept-Ranges"))
            assertArrayEquals(data, it.body.bytes())
        }
    }

    @Test
    fun `only published tokens are served`() {
        val url = publish()
        val base = url.substringBefore("/m/")
        get("$base/m/${"0".repeat(32)}/x.mkv").use { assertEquals(404, it.code) }
        get("$base/etc/passwd").use { assertEquals(404, it.code) }
        get(url, method = "DELETE").use { assertEquals(405, it.code) }
        server.unpublish(url)
        get(url).use { assertEquals(404, it.code) }
    }

    @Test
    fun `malformed requests are refused`() {
        val url = publish()
        val port = url.substringAfter("127.0.0.1:").substringBefore('/').toInt()
        Socket(InetAddress.getLoopbackAddress(), port).use { s ->
            s.getOutputStream().write("BONJOUR\r\n\r\n".toByteArray())
            assertTrue(s.getInputStream().bufferedReader().readLine().startsWith("HTTP/1.1 400"))
        }
    }

    @Test
    fun `stop forgets everything and publish then fails`() {
        publish()
        server.stop()
        assertFalse(server.isRunning)
        assertEquals(0, server.publishedCount)
        try {
            server.publish(LocalMedia("a.mp4", "video/mp4", 1) { ByteArrayInputStream(ByteArray(1)) })
            throw AssertionError("publication refusée attendue")
        } catch (_: IllegalStateException) {
        }
    }

    /** Sur Android, elles arrêtent le processus. */
    private fun <T> recordingUncaught(block: (MutableList<Throwable>) -> T): T {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val uncaught = Collections.synchronizedList(mutableListOf<Throwable>())
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e }
        try {
            return block(uncaught)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    /**
     * Une exception non rattrapée est signalée par le fil qui meurt, avant sa fin : la liste est
     * complète ensuite, sans attente arbitraire.
     */
    private fun LocalMediaServer.stopAndAwaitThreads() {
        stop()
        val workers = Thread.getAllStackTraces().keys.filter { it.name == "kodifin-partage" }
        workers.forEach { it.join(5_000) }
        assertTrue("fils du serveur encore actifs : $workers", workers.none { it.isAlive })
    }

    private fun portOf(url: String) = url.substringAfter("127.0.0.1:").substringBefore('/').toInt()

    /** Plus gros que tous les tampons réseau : l'envoi ne peut pas être fini quand le test l'interrompt. */
    private fun endlessMedia() = LocalMedia("long.mkv", "video/x-matroska", 4L shl 30) {
        object : java.io.InputStream() {
            override fun read(): Int = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int = len
        }
    }

    private fun startReading(url: String): Socket {
        val client = Socket(InetAddress.getLoopbackAddress(), portOf(url))
        client.soTimeout = 5_000
        client.getOutputStream().write("GET /m/${url.substringAfter("/m/")} HTTP/1.1\r\n\r\n".toByteArray())
        assertEquals('H'.code, client.getInputStream().read())
        return client
    }

    @Test
    fun `stop cuts a transfer in progress`() {
        server.start(InetAddress.getLoopbackAddress())
        startReading(server.publish(endlessMedia())).use { server.stopAndAwaitThreads() }
    }

    @Test
    fun `unpublish cuts only the transfers of that file`() {
        server.start(InetAddress.getLoopbackAddress())
        val removed = server.publish(endlessMedia())
        val kept = server.publish(endlessMedia())
        startReading(removed).use { cut ->
            startReading(kept).use { other ->
                server.unpublish(removed)
                assertTrue(drain(cut, 256L shl 20) < 256L shl 20)
                assertEquals(64L shl 20, drain(other, 64L shl 20))
            }
        }
    }

    /** Octets reçus avant la coupure, [limit] au plus. */
    private fun drain(client: Socket, limit: Long): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (total < limit) {
            val read = try {
                client.getInputStream().read(buffer, 0, minOf(buffer.size.toLong(), limit - total).toInt())
            } catch (_: java.net.SocketException) {
                -1
            }
            if (read < 0) break
            total += read
        }
        return total
    }

    /** [maxMs] ne sert qu'à ne pas bloquer le test ; un RST vaut fermeture. */
    private fun Socket.awaitClosedByServer(maxMs: Int) {
        soTimeout = maxMs
        val end = try {
            getInputStream().read()
        } catch (_: java.net.SocketException) {
            -1
        }
        assertEquals(-1, end)
    }

    @Test
    fun `silent client is dropped after the socket timeout without crashing`() = recordingUncaught { uncaught ->
        val impatient = LocalMediaServer(socketTimeoutMs = 200)
        try {
            impatient.start(InetAddress.getLoopbackAddress())
            val url = impatient.publish(LocalMedia("a.mp4", "video/mp4", data.size.toLong()) { ByteArrayInputStream(data) })
            Socket(InetAddress.getLoopbackAddress(), portOf(url)).use { it.awaitClosedByServer(5_000) }
            get(url).use { assertArrayEquals(data, it.body.bytes()) }
            impatient.stopAndAwaitThreads()
            assertTrue(uncaught.toString(), uncaught.isEmpty())
        } finally {
            impatient.stop()
        }
    }

    @Test
    fun `slow headers hit the global deadline`() = recordingUncaught { uncaught ->
        // Horloge simulée : l'échéance (60 s) est dépassée dès la deuxième lecture du socket,
        // bien avant le délai réel par lecture (60 s lui aussi), qui ne peut donc pas couper.
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val clock = { if (calls.getAndIncrement() < 2) 0L else 61_000_000_000L }
        val strict = LocalMediaServer(socketTimeoutMs = 60_000, headerTimeoutMs = 60_000, nanoTime = clock)
        try {
            strict.start(InetAddress.getLoopbackAddress())
            val url = strict.publish(LocalMedia("a.mp4", "video/mp4", 1) { ByteArrayInputStream(ByteArray(1)) })
            Socket(InetAddress.getLoopbackAddress(), portOf(url)).use { s ->
                s.getOutputStream().write("GET /m/".toByteArray())
                s.awaitClosedByServer(30_000)
            }
            strict.stopAndAwaitThreads()
            assertTrue(uncaught.toString(), uncaught.isEmpty())
        } finally {
            strict.stop()
        }
    }

    @Test
    fun `content type from the provider cannot inject a header`() {
        server.start(InetAddress.getLoopbackAddress())
        val url = server.publish(LocalMedia("a.mp4", "video/mp4\r\nX-Injecte: 1", 1) { ByteArrayInputStream(ByteArray(1)) })
        get(url).use {
            assertEquals("application/octet-stream", it.header("Content-Type"))
            assertNull(it.header("X-Injecte"))
        }
    }

    @Test
    fun `only plain mime types are copied`() {
        assertEquals("video/x-matroska", LocalMediaServer.safeMimeType("video/x-matroska"))
        assertEquals("application/vnd.apple.mpegurl", LocalMediaServer.safeMimeType("application/vnd.apple.mpegurl"))
        listOf("", "video", "video/mp4; codecs=avc1", "video/mp4\nX: 1", "a/b/c", "vidéo/mp4")
            .forEach { assertEquals(it, "application/octet-stream", LocalMediaServer.safeMimeType(it)) }
    }

    @Test
    fun `failing open answers 404 without crashing`() = recordingUncaught { uncaught ->
        server.start(InetAddress.getLoopbackAddress())
        val missing = server.publish(LocalMedia("parti.mp4", "video/mp4", 10) { throw FileNotFoundException("supprimé") })
        val revoked = server.publish(LocalMedia("revoque.mp4", "video/mp4", 10) { throw SecurityException("permission retirée") })
        get(missing).use { assertEquals(404, it.code) }
        get(revoked).use { assertEquals(404, it.code) }
        // HEAD n'ouvre pas le fichier.
        get(missing, method = "HEAD").use { assertEquals(200, it.code) }
        server.stopAndAwaitThreads()
        assertTrue(uncaught.toString(), uncaught.isEmpty())
    }

    @Test
    fun `read failure mid-stream closes the connection without crashing`() = recordingUncaught { uncaught ->
        server.start(InetAddress.getLoopbackAddress())
        val url = server.publish(
            LocalMedia("casse.mp4", "video/mp4", 10) {
                object : java.io.InputStream() {
                    override fun read(): Int = throw java.io.IOException("support retiré")
                    override fun read(b: ByteArray, off: Int, len: Int): Int = throw java.io.IOException("support retiré")
                }
            },
        )
        val failed = runCatching { get(url).use { it.body.bytes() } }
        assertTrue(failed.isFailure)
        server.stopAndAwaitThreads()
        assertTrue(uncaught.toString(), uncaught.isEmpty())
    }

    @Test
    fun `start on an unavailable address fails cleanly`() {
        // 192.0.2.1 (TEST-NET-1) n'est attribuée à aucune interface locale.
        val result = runCatching { server.start(InetAddress.getByName("192.0.2.1")) }
        assertTrue(result.exceptionOrNull() is java.io.IOException)
        assertFalse(server.isRunning)
    }

    @Test
    fun `range parsing and helpers`() {
        assertEquals(0L..9L, LocalMediaServer.parseRange("bytes=0-9", 100))
        assertEquals(10L..99L, LocalMediaServer.parseRange("bytes=10-500", 100))
        assertEquals(0L..99L, LocalMediaServer.parseRange("bytes=-500", 100))
        assertNull(LocalMediaServer.parseRange("bytes=0-1,5-6", 100))
        assertNull(LocalMediaServer.parseRange("octets=0-1", 100))
        assertNull(LocalMediaServer.parseRange("bytes=9-3", 100))
        assertNull(LocalMediaServer.parseRange("bytes=x-", 100))
        assertNull(LocalMediaServer.parseRange("bytes=-0", 100))
        assertNull(LocalMediaServer.parseRange("bytes=0-", 0))
        assertEquals("a_b.mp4", LocalMediaServer.encodeName("a/b.mp4"))
        assertEquals("media", LocalMediaServer.encodeName("  "))
        assertNull(LocalMediaServer.tokenOf("http://h/autre"))
    }

    @Test
    fun `fetch image accepts bounded images only`() = runTest {
        MockWebServer().use { web ->
            web.enqueue(MockResponse.Builder().addHeader("Content-Type", "image/png").body(Buffer().write(byteArrayOf(1, 2))).build())
            web.enqueue(MockResponse.Builder().addHeader("Content-Type", "text/html").body("x").build())
            web.enqueue(MockResponse.Builder().code(404).build())
            web.enqueue(MockResponse.Builder().addHeader("Content-Type", "image/png").body(Buffer().write(ByteArray(50))).build())
            web.start()
            val device = web.url("/").host
            assertArrayEquals(byteArrayOf(1, 2), http.fetchImage(web.url("/a.png").toString(), device))
            assertNull(http.fetchImage(web.url("/b").toString(), device))
            assertNull(http.fetchImage(web.url("/c").toString(), device))
            assertNull(http.fetchImage(web.url("/d").toString(), device, maxBytes = 10))
            assertNull(http.fetchImage("pas une url", device))
        }
        assertNull(http.fetchImage("http://127.0.0.1:1/injoignable.png", "127.0.0.1"))
    }
}
