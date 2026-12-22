package io.github.ttbox.kodifin.ui.remote

import io.github.ttbox.kodifin.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteLayoutsTest {
    @Test
    fun `the remote tab has a short label and a full description`() {
        assertEquals(R.string.remote_tab_remote_short, RemoteTab.REMOTE.shortRes)
        assertEquals(R.string.remote_tab_remote, RemoteTab.REMOTE.labelRes)
    }

    @Test
    fun `labels are shown only if the longest fits in its tab`() {
        val widths = listOf(30f, 42f, 28f, 22f, 40f)
        assertTrue(RemoteLayouts.labelsFit(360f, widths, padding = 4f))
        // Grande police : le plus long dépasse les 72 dp de son onglet.
        assertFalse(RemoteLayouts.labelsFit(360f, widths.map { it * 2 }, padding = 4f))
        assertTrue(RemoteLayouts.labelsFit(360f, widths.take(2).map { it * 2 }, padding = 4f))
    }

    @Test
    fun `the pad fills the page without going below its minimum`() {
        assertEquals(400, RemoteLayouts.padHeight(viewport = 700, others = 300, min = 180))
        assertEquals(180, RemoteLayouts.padHeight(viewport = 400, others = 300, min = 180))
        assertEquals(180, RemoteLayouts.padHeight(viewport = 200, others = 300, min = 180))
    }
}
