package io.github.ttbox.kodifin.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WidgetLaunchTokensTest {
    private var now = 0L

    @Test
    fun `jeton a usage unique`() {
        val tokens = WidgetLaunchTokens(clock = { now })
        val a = tokens.issue("k")
        val b = tokens.issue("k")
        assertNotEquals(a, b)
        assertEquals("k", tokens.consume(a))
        assertNull(tokens.consume(a))
        assertEquals("k", tokens.consume(b))
    }

    @Test
    fun `jeton inconnu, vide ou expire refuse`() {
        val tokens = WidgetLaunchTokens(clock = { now }, ttlMs = 1_000)
        assertNull(tokens.consume(null))
        assertNull(tokens.consume(""))
        assertNull(tokens.consume("fabrique-par-une-autre-app"))
        val old = tokens.issue("k")
        now = 1_001
        assertNull(tokens.consume(old))
        // Les jetons expirés sont purgés à l'émission suivante.
        val stale = tokens.issue("j")
        now = 3_000
        tokens.issue("x")
        assertNull(tokens.consume(stale))
    }
}
