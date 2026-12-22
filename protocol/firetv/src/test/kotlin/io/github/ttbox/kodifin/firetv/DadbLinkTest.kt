package io.github.ttbox.kodifin.firetv

import dadb.AdbStream
import dadb.Dadb
import okio.Buffer
import okio.BufferedSink
import okio.BufferedSource
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Appareil sans `shell_v2` (Fire OS 5) : seul le protocole `shell:` d'origine répond. */
private class LegacyDadb(private val features: Set<String>, private val reply: (String) -> String) : Dadb {
    val opened = mutableListOf<String>()
    var streamClosed = false

    override fun open(destination: String): AdbStream {
        opened += destination
        if (!destination.startsWith("shell:")) throw IllegalStateException("destination refusée : $destination")
        val output = Buffer().writeUtf8(reply(destination.removePrefix("shell:")))
        return object : AdbStream {
            override val source: BufferedSource = output
            override val sink: BufferedSink = Buffer()
            override fun close() {
                streamClosed = true
            }
        }
    }

    override fun supportsFeature(feature: String): Boolean = feature in features
    override fun close() = Unit
}

/** Appareil avec `shell_v2` : répond par des trames. */
private class ShellV2Dadb(private val frames: Buffer) : Dadb {
    override fun open(destination: String): AdbStream = object : AdbStream {
        override val source: BufferedSource = frames
        override val sink: BufferedSink = Buffer()
        override fun close() = Unit
    }

    override fun supportsFeature(feature: String): Boolean = feature == DadbLink.SHELL_V2
    override fun close() = Unit
}

class DadbLinkTest {
    private fun Buffer.frame(type: Int, payload: ByteArray) = writeByte(type).writeIntLe(payload.size).write(payload)

    @Test
    fun `shell_v2 frames give the output, then the errors, and the exit code`() {
        val frames = Buffer()
        // Caractère accentué coupé entre deux trames.
        val text = "é".toByteArray()
        frames.frame(1, text.copyOfRange(0, 1)).frame(2, "erreur".toByteArray())
        frames.frame(1, text.copyOfRange(1, 2)).frame(3, byteArrayOf(-1))
        assertEquals(ShellResult("éerreur", 255), DadbLink(ShellV2Dadb(frames), "tv").shell("true"))
    }

    @Test
    fun `an oversized output is refused`() {
        val max = DadbLink.MAX_OUTPUT_BYTES
        val reason = RemoteError.ResponseTooLarge("tv", max)
        val half = ByteArray((max / 2 + 1).toInt())
        val total = ShellV2Dadb(Buffer().apply { frame(1, half).frame(2, half) })
        assertEquals(reason, assertThrows(RemoteException::class.java) { DadbLink(total, "tv").shell("true") }.reason)
        // Taille annoncée démesurée : refusée sans attendre les données.
        val announced = ShellV2Dadb(Buffer().writeByte(1).writeIntLe(Int.MAX_VALUE))
        assertEquals(reason, assertThrows(RemoteException::class.java) { DadbLink(announced, "tv").shell("true") }.reason)
        val legacy = LegacyDadb(emptySet()) { "a".repeat(max.toInt() + 1) }
        assertEquals(reason, assertThrows(RemoteException::class.java) { DadbLink(legacy, "tv").shell("true") }.reason)
        assertTrue(legacy.streamClosed)
    }

    @Test
    fun `without shell_v2 the legacy shell is used and the exit code read from the marker`() {
        val dadb = LegacyDadb(emptySet()) { "Starting: Intent { }\r\n${DadbLink.LEGACY_EXIT_MARKER}0\r\n" }
        val result = DadbLink(dadb, "tv").shell("am start -d x")
        assertEquals(listOf("shell:am start -d x; echo ${DadbLink.LEGACY_EXIT_MARKER}$?"), dadb.opened)
        assertEquals(ShellResult("Starting: Intent { }", 0), result)
        assertTrue(dadb.streamClosed)
    }

    @Test
    fun `a failing legacy command keeps its exit code`() {
        val dadb = LegacyDadb(emptySet()) { "monkey aborted\n${DadbLink.LEGACY_EXIT_MARKER}252\n" }
        assertEquals(ShellResult("monkey aborted", 252), DadbLink(dadb, "tv").shell("monkey -p x 1"))
    }

    @Test
    fun `legacy output without marker is considered a success`() {
        val dadb = LegacyDadb(emptySet()) { "partiel" }
        assertEquals(ShellResult("partiel", 0), DadbLink(dadb, "tv").shell("true"))
    }

    @Test
    fun `output without trailing new line keeps its text before the marker`() {
        assertEquals(
            ShellResult("abc", 1),
            DadbLink.parseLegacyShell("abc${DadbLink.LEGACY_EXIT_MARKER}1\n"),
        )
    }

    @Test
    fun `with shell_v2 the legacy protocol is not used`() {
        val dadb = LegacyDadb(setOf(DadbLink.SHELL_V2)) { "" }
        runCatching { DadbLink(dadb, "tv").shell("true") }
        assertTrue(dadb.opened.single().startsWith("shell,v2,raw:"))
    }
}
