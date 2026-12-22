package io.github.ttbox.kodifin.ui.remote

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransportLayoutTest {
    @Test
    fun `nominal sizes when the row is wide enough`() {
        assertEquals(TransportLayout(68.dp, 52.dp, twoRows = false), transportLayout(328.dp, sideButtons = true))
        assertEquals(TransportLayout(80.dp, 64.dp, twoRows = false), transportLayout(272.dp, sideButtons = false))
    }

    @Test
    fun `every button fits and keeps a 48 dp target at any width`() {
        for (width in 180..400) {
            for (sideButtons in listOf(true, false)) {
                val layout = transportLayout(width.dp, sideButtons)
                val sideCount = if (layout.twoRows) 2 else if (sideButtons) 5 else 3
                val used = layout.main + layout.side * sideCount
                assertTrue("$width dp, $sideButtons : $used", used <= width.dp + 0.01.dp)
                assertTrue("$width dp, $sideButtons", layout.side >= 48.dp && layout.main >= 48.dp)
            }
        }
    }

    @Test
    fun `two rows only when a single one cannot hold the targets`() {
        assertFalse(transportLayout(296.dp, sideButtons = true).twoRows)
        assertTrue(transportLayout(288.dp, sideButtons = true).twoRows)
        assertFalse(transportLayout(288.dp, sideButtons = false).twoRows)
    }
}
