package io.github.ttbox.kodifin.widget

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetSizingTest {
    @Test
    fun `taille bornee entre le minimum et 48 dp`() {
        assertEquals(48.dp, WidgetSizing.touch(80.dp))
        assertEquals(31.dp, WidgetSizing.touch(31.7.dp))
        assertEquals(WidgetSizing.MIN_TOUCH, WidgetSizing.touch(5.dp))
        assertEquals(26.dp, WidgetSizing.icon(48.dp))
        assertEquals(14.dp, WidgetSizing.icon(WidgetSizing.MIN_TOUCH))
    }

    @Test
    fun `lecture en cours - cinq commandes tiennent dans le palier 4x2`() {
        val width = 250.dp // NowPlayingWidget.LARGE
        val button = WidgetSizing.nowPlayingLarge(width)
        assertTrue(button * WidgetSizing.NOW_PLAYING_LARGE_BUTTONS <= width - WidgetSizing.NOW_PLAYING_PADDING_H * 2)
        assertEquals(48.dp, WidgetSizing.nowPlayingLarge(320.dp))
    }

    @Test
    fun `lecture en cours - le bouton tient dans une rangee de hauteur minimale`() {
        val height = 40.dp // minHeight du widget (now_playing_widget_info)
        assertTrue(WidgetSizing.nowPlayingCompact(height) + WidgetSizing.nowPlayingPaddingV(height) * 2 <= height)
        assertEquals(48.dp, WidgetSizing.nowPlayingCompact(72.dp))
    }

    @Test
    fun `raccourci - reveil a droite, en bas ou en pastille de coin selon la taille`() {
        assertEquals(WakePlacement.NONE, WidgetSizing.shortcutWake(57.dp, 57.dp, canWake = false))
        assertEquals(WakePlacement.SIDE, WidgetSizing.shortcutWake(120.dp, 57.dp, canWake = true))
        assertEquals(WakePlacement.BOTTOM, WidgetSizing.shortcutWake(57.dp, 120.dp, canWake = true))
        // 1 x 1 : une bande de 48 dp occuperait presque tout le widget.
        assertEquals(WakePlacement.CORNER, WidgetSizing.shortcutWake(57.dp, 57.dp, canWake = true))
    }

    @Test
    fun `raccourci - la pastille de coin laisse la zone d'ouverture majoritaire`() {
        assertEquals(WidgetSizing.MIN_TOUCH, WidgetSizing.shortcutCornerWake(57.dp, 57.dp))
        val pill = WidgetSizing.shortcutCornerWake(99.dp, 99.dp)
        assertEquals(33.dp, pill)
        assertTrue(pill * 2 < 99.dp)
    }

    @Test
    fun `pave - trois rangees tiennent sous l'en-tete`() {
        // Taille minimale (110 dp, ligne d'état) et seuil DpadWidget.LARGE (180 dp, nom et état).
        listOf(110.dp to WidgetSizing.STATUS_LINE, 180.dp to WidgetSizing.DPAD_HEADER).forEach { (side, header) ->
            val key = WidgetSizing.dpadKey(side, side, header)
            assertTrue(key * 3 <= side - WidgetSizing.DPAD_PADDING * 2 - header)
            assertTrue(key * 3 <= side - WidgetSizing.DPAD_PADDING * 2)
        }
        assertEquals(48.dp, WidgetSizing.dpadKey(250.dp, 250.dp, WidgetSizing.DPAD_HEADER))
    }
}
