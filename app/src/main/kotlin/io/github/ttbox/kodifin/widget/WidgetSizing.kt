package io.github.ttbox.kodifin.widget

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import kotlin.math.floor

/** Glance tronque un bouton trop grand pour son conteneur : 48 dp quand la place le permet, moins sinon. */
internal object WidgetSizing {
    val MAX_TOUCH = 48.dp
    val MIN_TOUCH = 24.dp

    val NOW_PLAYING_PADDING_H = 12.dp

    /** Volume -, précédent, lecture, suivant, volume +. */
    const val NOW_PLAYING_LARGE_BUTTONS = 5

    val DPAD_PADDING = 6.dp

    /** Texte 12 sp. */
    val STATUS_LINE = 16.dp

    /** Palier 3 × 3. */
    val DPAD_HEADER = 34.dp

    /** Arrondi au dp inférieur. */
    fun touch(available: Dp): Dp = floor(available.value).coerceIn(MIN_TOUCH.value, MAX_TOUCH.value).dp

    /** 26 dp pour 48 dp. */
    fun icon(touch: Dp): Dp = floor(touch.value * 26f / 48f).coerceAtLeast(14f).dp

    fun nowPlayingPaddingV(height: Dp): Dp = if (height >= 64.dp) 8.dp else 4.dp

    /** Paliers 2 × 1 et 4 × 1 : limité par la hauteur. */
    fun nowPlayingCompact(height: Dp): Dp = touch(height - nowPlayingPaddingV(height) * 2)

    /** Palier 4 × 2 : limité par la largeur. */
    fun nowPlayingLarge(width: Dp): Dp = touch((width - NOW_PLAYING_PADDING_H * 2) / NOW_PLAYING_LARGE_BUTTONS)

    fun dpadKey(width: Dp, height: Dp, header: Dp): Dp =
        touch(min(width - DPAD_PADDING * 2, height - DPAD_PADDING * 2 - header) / 3)

    val SHORTCUT_SIDE_BY_SIDE_WIDTH = 100.dp

    /** En dessous, une bande de 48 dp en bas laisserait trop peu de place pour ouvrir la télécommande. */
    val SHORTCUT_BOTTOM_MIN_HEIGHT = 100.dp

    fun shortcutWake(width: Dp, height: Dp, canWake: Boolean): WakePlacement = when {
        !canWake -> WakePlacement.NONE
        width >= SHORTCUT_SIDE_BY_SIDE_WIDTH -> WakePlacement.SIDE
        height >= SHORTCUT_BOTTOM_MIN_HEIGHT -> WakePlacement.BOTTOM
        else -> WakePlacement.CORNER
    }

    /** Pastille de coin : un tiers du petit côté. */
    fun shortcutCornerWake(width: Dp, height: Dp): Dp = touch(min(width, height) / 3)
}

internal enum class WakePlacement { NONE, SIDE, BOTTOM, CORNER }
