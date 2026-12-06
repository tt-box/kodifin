package io.github.ttbox.kodifin.ui.remote

import org.junit.Assert.assertTrue
import org.junit.Test

class BackdropAlphaTest {
    @Test
    fun `artwork left sharp before Android 12 is dimmed more`() {
        assertTrue(artworkBackdropAlpha(30) < artworkBackdropAlpha(31))
        assertTrue(artworkBackdropAlpha(26) == artworkBackdropAlpha(30))
        assertTrue(artworkBackdropAlpha(36) == artworkBackdropAlpha(31))
    }
}
