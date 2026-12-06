package io.github.ttbox.kodifin.ui.remote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompactTopBarTest {
    @Test
    fun `narrow phones move transfer and microphone to the menu`() {
        assertTrue(compactTopBar(360))
        assertTrue(compactTopBar(399))
        assertFalse(compactTopBar(400))
        assertFalse(compactTopBar(600))
    }
}
