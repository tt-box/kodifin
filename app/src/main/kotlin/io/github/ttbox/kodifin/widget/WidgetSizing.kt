package io.github.ttbox.kodifin.widget

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import kotlin.math.floor

/**
 * Taille des boutons des widgets selon la place réelle (`SizeMode.Exact`). Glance ne réduit pas
 * un bouton trop grand pour son conteneur : il est tronqué, voire inatteignable. On garde donc
 * 48 dp (zone tactile recommandée) quand la place le permet, et moins sinon.
 */
internal object WidgetSizing {
    val MAX_TOUCH = 48.dp
    val MIN_TOUCH = 24.dp

    /** Marge intérieure du widget « Lecture en cours » (horizontale). */
    val NOW_PLAYING_PADDING_H = 12.dp

    /** Commandes de la rangée du palier 4 × 2 (volume -, précédent, lecture, suivant, volume +). */
    const val NOW_PLAYING_LARGE_BUTTONS = 5

    /** Marge intérieure du pavé directionnel. */
    val DPAD_PADDING = 6.dp

    /** Hauteur réservée à une ligne d'état (texte 12 sp) au-dessus du pavé. */
    val STATUS_LINE = 16.dp

    /** Hauteur réservée au nom et à l'état (palier 3 × 3) au-dessus du pavé. */
    val DPAD_HEADER = 34.dp

    /** Bouton tenant dans [available], entre [MIN_TOUCH] et [MAX_TOUCH], arrondi au dp inférieur. */
    fun touch(available: Dp): Dp = floor(available.value).coerceIn(MIN_TOUCH.value, MAX_TOUCH.value).dp

    /** Icône proportionnée au bouton (26 dp pour 48 dp). */
    fun icon(touch: Dp): Dp = floor(touch.value * 26f / 48f).coerceAtLeast(14f).dp

    /** Marge verticale du widget « Lecture en cours » : réduite sur une rangée basse. */
    fun nowPlayingPaddingV(height: Dp): Dp = if (height >= 64.dp) 8.dp else 4.dp

    /** Bouton de la rangée unique (paliers 2 × 1 et 4 × 1) : limité par la hauteur. */
    fun nowPlayingCompact(height: Dp): Dp = touch(height - nowPlayingPaddingV(height) * 2)

    /** Bouton de la rangée de commandes du palier 4 × 2 : limité par la largeur. */
    fun nowPlayingLarge(width: Dp): Dp = touch((width - NOW_PLAYING_PADDING_H * 2) / NOW_PLAYING_LARGE_BUTTONS)

    /** Touche du pavé (3 × 3 cases sous un éventuel en-tête de hauteur [header]). */
    fun dpadKey(width: Dp, height: Dp, header: Dp): Dp =
        touch(min(width - DPAD_PADDING * 2, height - DPAD_PADDING * 2 - header) / 3)
}
