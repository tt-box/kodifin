package io.github.ttbox.kodifin.firetv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.coroutines.cancellation.CancellationException

class ShellCallTest {
    private class Link : AdbLink {
        override fun shell(command: String) = ShellResult("", 0)
        override fun close() = Unit
    }

    @Test
    fun `a caller leaving after its command ended does not close the link reused by the next one`() {
        val dropped = mutableListOf<AdbLink>()
        val call = ShellCall { dropped += it }
        call.attach(Link())
        call.detach()
        call.abandon()
        assertTrue(dropped.isEmpty())
    }

    @Test
    fun `a caller leaving during its command closes the link in use, once`() {
        val dropped = mutableListOf<AdbLink>()
        val link = Link()
        val call = ShellCall { dropped += it }
        call.attach(link)
        call.abandon()
        call.abandon()
        call.detach()
        assertEquals(listOf<AdbLink>(link), dropped)
    }

    @Test
    fun `no link can be taken once the caller has left`() {
        val dropped = mutableListOf<AdbLink>()
        val call = ShellCall { dropped += it }
        call.abandon()
        try {
            call.attach(Link())
            fail("commande écrite pour un appelant parti")
        } catch (_: CancellationException) {
            // Attendu.
        }
        assertTrue(dropped.isEmpty())
    }
}
