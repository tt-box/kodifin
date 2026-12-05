package io.github.ttbox.kodifin.ui.remote

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class CornerFitTest {
    @Test
    fun `téléphone, la roue peut occuper toute la largeur`() {
        // (380 − 64)² / 256 = 390 dp ≥ 380 dp de largeur.
        assertEquals(390.06f, cornerFitDiameter(380.dp, 64.dp).value, 0.01f)
    }

    @Test
    fun `zone étroite, la roue rétrécit pour libérer les coins`() {
        assertEquals(100f, cornerFitDiameter(224.dp, 64.dp).value, 0.01f)
    }

    @Test
    fun `zone plus étroite qu'une touche, diamètre nul`() {
        assertEquals(0f, cornerFitDiameter(40.dp, 64.dp).value, 0.01f)
    }
}
