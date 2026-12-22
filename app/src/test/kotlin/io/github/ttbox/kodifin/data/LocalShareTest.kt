package io.github.ttbox.kodifin.data

import io.github.ttbox.kodifin.model.LocalMediaServer
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.text.AppException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

class LocalShareTest {
    private val wifiAddress: InetAddress = InetAddress.getByName("192.168.1.20")

    private class Backend : ShareBackend {
        val released = mutableListOf<String>()
        var grant = true
        var services = 0
        var stops = 0
        var onStop: () -> Unit = {}
        var onDescribe: () -> Unit = {}
        var onStart: () -> Unit = {}
        val holds = AtomicInteger()
        val sleeps = AtomicInteger()
        var networks = listOf(LanCandidate(local = true, vpn = false, addresses = listOf(InetAddress.getByName("127.0.0.1"))))
        val content = ByteArray(1000) { it.toByte() }
        override fun takePermission(uri: String): Boolean = grant
        override fun releasePermission(uri: String) { released += uri }
        override fun describe(uri: String): DocumentInfo {
            onDescribe()
            return DocumentInfo("${uri.substringAfterLast('/')}.mp4", content.size.toLong(), "video/mp4")
        }
        override fun openAt(uri: String, offset: Long): InputStream? = null
        override fun openStream(uri: String): InputStream = ByteArrayInputStream(content)
        override fun networks() = networks
        override fun startService(name: String) {
            services++
            onStart()
        }
        override fun keepAwake(maxMs: Long) { holds.incrementAndGet() }
        override fun allowSleep() { sleeps.incrementAndGet() }
        override fun stopService() {
            stops++
            onStop()
        }
    }

    private val backend = Backend()
    private val server = LocalMediaServer()

    // Boucle locale acceptée ici seulement : pickLanAddress l'écarte, à raison, sur le téléphone.
    private val share = SharedFiles(backend, server, Dispatchers.Unconfined) { candidates ->
        candidates.filter { it.local && !it.vpn }.flatMap { it.addresses }.firstOrNull()
    }

    @After
    fun tearDown() = server.stop()

    private fun status(url: String): Int {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        return try {
            connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    @Test
    fun `partager un autre fichier retire le precedent et rend sa permission`() = runBlocking {
        val first = share.share("content://docs/1")
        assertEquals("1", first.title)
        assertEquals(200, status(first.url))
        val second = share.share("content://docs/2")
        assertEquals(1, server.publishedCount)
        assertEquals(404, status(first.url))
        assertEquals(200, status(second.url))
        assertEquals(listOf("content://docs/1"), backend.released)
        assertTrue(share.sharing.value)
    }

    @Test
    fun `repartager le meme document garde sa permission`() = runBlocking {
        val first = share.share("content://docs/1")
        val again = share.share("content://docs/1")
        assertNotEquals(first.url, again.url)
        assertEquals(1, server.publishedCount)
        assertTrue(backend.released.isEmpty())
        share.stop()
        assertEquals(listOf("content://docs/1"), backend.released)
    }

    @Test
    fun `retirer le fichier en cours arrete tout, un ancien est ignore`() = runBlocking {
        val first = share.share("content://docs/1")
        val second = share.share("content://docs/2")
        share.unshare(first)
        assertTrue(share.sharing.value)
        assertEquals(0, backend.stops)
        share.unshare(second)
        assertFalse(share.sharing.value)
        assertEquals(1, backend.stops)
        assertEquals(listOf("content://docs/1", "content://docs/2"), backend.released)
    }

    @Test
    fun `l'etat est a jour quand l'arret du service est demande`() = runBlocking {
        var sharingAtStop = true
        backend.onStop = { sharingAtStop = share.sharing.value }
        share.share("content://docs/1")
        share.stop()
        assertFalse(sharingAtStop)
    }

    @Test
    fun `abandon pendant la lecture des metadonnees, rien n'est publie`() = runBlocking {
        val previous = share.share("content://docs/1")
        val job = launch(start = CoroutineStart.LAZY) { share.share("content://docs/2") }
        backend.onDescribe = { job.cancel() }
        job.join()
        assertEquals(listOf("content://docs/2"), backend.released)
        assertEquals(1, backend.services)
        // Le partage en cours n'est pas remplacé.
        assertEquals(200, status(previous.url))
        assertTrue(share.sharing.value)
    }

    @Test
    fun `abandon apres publication, le fichier est retire`() = runBlocking {
        val job = launch(start = CoroutineStart.LAZY) { share.share("content://docs/1") }
        backend.onStart = { job.cancel() }
        job.join()
        assertEquals(1, backend.services)
        assertEquals(0, server.publishedCount)
        assertFalse(share.sharing.value)
        assertEquals(1, backend.stops)
        assertEquals(listOf("content://docs/1"), backend.released)
    }

    @Test
    fun `eveil demande par un envoi, pas par le partage`() = runBlocking {
        val file = share.share("content://docs/1")
        assertEquals(0, backend.holds.get())
        assertEquals(1000, URI(file.url).toURL().readBytes().size)
        assertEquals(1, backend.holds.get())
    }

    @Test
    fun `eveil prolonge tant que l'envoi lit, rendu a la fin du dernier`() {
        var now = 0L
        val guard = SendingGuard(backend) { now }
        val first = guard.track(ByteArrayInputStream(ByteArray(10)))
        val second = guard.track(ByteArrayInputStream(ByteArray(10)))
        first.read()
        assertEquals(1, backend.holds.get())
        now += SendingGuard.RENEW_MS
        first.read(ByteArray(2))
        assertEquals(2, backend.holds.get())
        first.close()
        first.close()
        assertEquals(0, backend.sleeps.get())
        second.close()
        assertEquals(1, backend.sleeps.get())
        guard.track(ByteArrayInputStream(ByteArray(1))).close()
        assertEquals(3, backend.holds.get())
        assertEquals(2, backend.sleeps.get())
    }

    @Test
    fun `sans reseau local la permission prise est rendue`() {
        backend.networks = emptyList()
        assertThrows(AppException::class.java) { runBlocking { share.share("content://docs/1") } }
        assertEquals(listOf("content://docs/1"), backend.released)
        assertFalse(share.sharing.value)
        assertEquals(0, backend.services)
    }

    @Test
    fun `un document sans permission persistante n'est jamais rendu`() = runBlocking {
        backend.grant = false
        share.share("content://docs/1")
        share.stop()
        assertTrue(backend.released.isEmpty())
    }

    @Test
    fun `une plage demandee est servie depuis la lecture sequentielle`() = runBlocking {
        val file = share.share("content://docs/1")
        val connection = URI(file.url).toURL().openConnection() as HttpURLConnection
        connection.setRequestProperty("Range", "bytes=990-")
        try {
            assertEquals(206, connection.responseCode)
            assertArrayEquals(backend.content.copyOfRange(990, 1000), connection.inputStream.readBytes())
        } finally {
            connection.disconnect()
        }
    }

    @Test
    fun `adresse du reseau local hors VPN et hors reseau mobile`() {
        val vpn = LanCandidate(local = true, vpn = true, addresses = listOf(InetAddress.getByName("10.8.0.2")))
        val mobile = LanCandidate(local = false, vpn = false, addresses = listOf(InetAddress.getByName("100.64.0.3")))
        val wifi = LanCandidate(
            local = true, vpn = false,
            addresses = listOf(
                InetAddress.getByName("fe80::1"), InetAddress.getByName("169.254.3.4"),
                InetAddress.getByName("127.0.0.1"), wifiAddress,
            ),
        )
        assertEquals(wifiAddress, pickLanAddress(listOf(vpn, mobile, wifi)))
        assertNull(pickLanAddress(listOf(vpn, mobile)))
        assertNull(pickLanAddress(emptyList()))
    }

    @Test
    fun `nom et type deduits quand le fournisseur ne les donne pas`() {
        assertEquals("film.mkv", displayName(DocumentInfo(displayName = "film.mkv", lastPathSegment = "primary:x.mkv")))
        assertEquals("x.mkv", displayName(DocumentInfo(displayName = " ", lastPathSegment = "dossier/x.mkv")))
        assertEquals("media", displayName(DocumentInfo()))
        assertEquals("video/mp4", mimeTypeOf("video/mp4", "a.mkv"))
        assertEquals(mimeTypeOf(null, "a.mkv"), mimeTypeOf("application/octet-stream", "a.mkv"))
        assertNotEquals("application/octet-stream", mimeTypeOf(null, "a.mkv"))
        assertEquals("video/x-matroska", mimeTypeOf(null, "Épisode #3.mkv"))
        assertEquals("video/mp4", mimeTypeOf(null, "Qui a tué Harry ?.MP4"))
        assertEquals("application/octet-stream", mimeTypeOf("inconnu", "sans-extension"))
    }

    @Test
    fun `ouverture directe a la position si possible, sinon saut sequentiel`() {
        val direct = ByteArrayInputStream(byteArrayOf(9))
        assertSame(direct, openFrom(5, { direct }, { error("inutile") }))
        val bytes = ByteArray(10) { it.toByte() }
        assertEquals(4, openFrom(4, { null }, { ByteArrayInputStream(bytes) }).read())
        // Au début du fichier, l'ouverture directe n'est pas tentée.
        assertEquals(0, openFrom(0, { error("inutile") }, { ByteArrayInputStream(bytes) }).read())
        assertThrows(RemoteException::class.java) { openFrom(3, { null }, { null }) }
    }

    @Test
    fun `un flux qui refuse de sauter avance octet par octet`() {
        val stubborn = object : FilterInputStream(ByteArrayInputStream(ByteArray(10) { it.toByte() })) {
            override fun skip(n: Long) = 0L
        }
        skipFully(stubborn, 3)
        assertEquals(3, stubborn.read())
        val short = object : FilterInputStream(ByteArrayInputStream(ByteArray(2))) {
            override fun skip(n: Long) = 0L
        }
        skipFully(short, 50)
        assertEquals(-1, short.read())
    }

    @Test
    fun `un saut en echec referme le flux`() {
        var closed = false
        val failing = object : InputStream() {
            override fun read(): Int = throw IOException("illisible")
            override fun skip(n: Long): Long = throw IOException("illisible")
            override fun close() { closed = true }
        }
        assertThrows(IOException::class.java) { openFrom(5, { null }, { failing }) }
        assertTrue(closed)
    }
}
