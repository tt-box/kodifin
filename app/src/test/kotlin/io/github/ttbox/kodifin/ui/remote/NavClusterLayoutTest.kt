package io.github.ttbox.kodifin.ui.remote

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavClusterLayoutTest {
    private fun NavClusterLayout.height(): Dp = diameter + if (extras) corner + 8.dp else 0.dp

    private fun assertKeysFit(layout: NavClusterLayout) {
        assertTrue(layout.diameter * 0.03f + layout.arrow + layout.ok / 2 <= layout.diameter / 2 + 0.01.dp)
    }

    @Test
    fun `téléphone en portrait, tailles nominales`() {
        val layout = navClusterLayout(380.dp, 600.dp, 420.dp, wantsExtras = true)
        assertEquals(380.dp, layout.diameter)
        assertEquals(64.dp, layout.corner)
        assertTrue(layout.extras)
        assertTrue(layout.corners)
        assertKeysFit(layout)
    }

    @Test
    fun `hauteur réduite, la roue tient dans la hauteur disponible`() {
        listOf(260.dp, 200.dp, 160.dp, 120.dp, 80.dp).forEach { height ->
            val layout = navClusterLayout(700.dp, height, 420.dp, wantsExtras = true)
            assertTrue("hauteur $height", layout.height() <= height)
            assertKeysFit(layout)
        }
    }

    @Test
    fun `peu de place, touches réduites sans descendre sous 48 dp`() {
        val layout = navClusterLayout(700.dp, 220.dp, 420.dp, wantsExtras = true)
        assertTrue(layout.extras)
        assertTrue(layout.corner < 64.dp && layout.corner >= 48.dp)
        assertEquals(48.dp, layout.arrow)
        assertTrue(layout.ok < 64.dp && layout.ok >= 48.dp)
        assertTrue(layout.height() <= 220.dp)
    }

    @Test
    fun `trop peu de place, rangée OSD masquée`() {
        val layout = navClusterLayout(700.dp, 180.dp, 420.dp, wantsExtras = true)
        assertFalse(layout.extras)
        assertEquals(180.dp, layout.diameter)
    }

    @Test
    fun `roue minuscule, touches de coin masquées`() {
        val layout = navClusterLayout(700.dp, 80.dp, 420.dp, wantsExtras = false)
        assertFalse(layout.corners)
    }

    @Test
    fun `flèches et OK de 48 dp au moins tant que possible`() {
        assertEquals(48.dp to 64.dp, dpadKeys(171.dp))
        val (arrow160, ok160) = dpadKeys(160.dp)
        assertEquals(48.dp, arrow160)
        assertEquals(54.4f, ok160.value, 0.01f)
        val (arrow, ok) = dpadKeys(100.dp)
        // En deçà, proportionnelles.
        assertEquals(28f, arrow.value, 0.01f)
        assertEquals(36f, ok.value, 0.01f)
    }
}
