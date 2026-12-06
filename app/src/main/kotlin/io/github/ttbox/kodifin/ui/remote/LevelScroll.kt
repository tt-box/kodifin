package io.github.ttbox.kodifin.ui.remote

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState

/** Position de défilement d'une liste : premier élément visible et décalage dans celui-ci. */
internal data class ScrollPosition(val index: Int = 0, val offset: Int = 0)

/**
 * Positions de défilement des niveaux d'une navigation par dossiers (bibliothèque, dossiers
 * ouverts depuis la recherche) : en revenant au dossier parent, on retrouve l'endroit où l'on
 * était ; un dossier quitté en remontant est oublié (rouvert plus tard, il repart en haut).
 *
 * Un niveau est repéré par sa profondeur ([depth], 0 : racine) et son identifiant ([id]).
 */
internal class LevelScrollMemory {
    private val positions = mutableMapOf<Int, Pair<String?, ScrollPosition>>()

    /** Position à reprendre en (ré)affichant le niveau ; haut de liste s'il n'en a pas. */
    fun restore(depth: Int, id: String?): ScrollPosition =
        positions[depth]?.takeIf { it.first == id }?.second ?: ScrollPosition()

    /**
     * Le niveau ([depth], [id]) n'est plus affiché, [currentDepth] étant la profondeur désormais
     * affichée : en descendant, sa position est retenue ; en remontant, elle est oubliée (avec
     * celles des niveaux plus profonds).
     */
    fun leave(depth: Int, id: String?, position: ScrollPosition, currentDepth: Int) {
        if (currentDepth > depth) {
            positions[depth] = id to position
        } else {
            positions.keys.removeAll { it >= depth }
        }
    }
}

/** État d'une liste de niveau, repris de [memory] et rendu à [memory] quand le niveau change. */
@Composable
internal fun rememberLevelListState(memory: LevelScrollMemory, depth: Int, id: String?): LazyListState {
    val currentDepth by rememberUpdatedState(depth)
    val state = remember(memory, depth, id) { memory.restore(depth, id).let { LazyListState(it.index, it.offset) } }
    DisposableEffect(state) {
        onDispose {
            memory.leave(depth, id, ScrollPosition(state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset), currentDepth)
        }
    }
    return state
}

/** État d'une grille de niveau, repris de [memory] et rendu à [memory] quand le niveau change. */
@Composable
internal fun rememberLevelGridState(memory: LevelScrollMemory, depth: Int, id: String?): LazyGridState {
    val currentDepth by rememberUpdatedState(depth)
    val state = remember(memory, depth, id) { memory.restore(depth, id).let { LazyGridState(it.index, it.offset) } }
    DisposableEffect(state) {
        onDispose {
            memory.leave(depth, id, ScrollPosition(state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset), currentDepth)
        }
    }
    return state
}
