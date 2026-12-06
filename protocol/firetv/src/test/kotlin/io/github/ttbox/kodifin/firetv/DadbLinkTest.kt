package io.github.ttbox.kodifin.firetv

import dadb.AdbStream
import dadb.Dadb
import okio.Buffer
import okio.BufferedSink
import okio.BufferedSource
import org.junit.Assert.assertEquals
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

class DadbLinkTest {
    @Test
    fun `without shell_v2 the legacy shell is used and the exit code read from the marker`() {
        val dadb = LegacyDadb(emptySet()) { "Starting: Intent { }\r\n${DadbLink.LEGACY_EXIT_MARKER}0\r\n" }
        val result = DadbLink(dadb).shell("am start -d x")
        assertEquals(listOf("shell:am start -d x; echo ${DadbLink.LEGACY_EXIT_MARKER}$?"), dadb.opened)
        assertEquals(ShellResult("Starting: Intent { }", 0), result)
        assertTrue(dadb.streamClosed)
    }

    @Test
    fun `a failing legacy command keeps its exit code`() {
        val dadb = LegacyDadb(emptySet()) { "monkey aborted\n${DadbLink.LEGACY_EXIT_MARKER}252\n" }
        assertEquals(ShellResult("monkey aborted", 252), DadbLink(dadb).shell("monkey -p x 1"))
    }

    @Test
    fun `legacy output without marker is considered a success`() {
        val dadb = LegacyDadb(emptySet()) { "partiel" }
        assertEquals(ShellResult("partiel", 0), DadbLink(dadb).shell("true"))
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
        runCatching { DadbLink(dadb).shell("true") }
        assertTrue(dadb.opened.single().startsWith("shell,v2,raw:"))
    }
}
