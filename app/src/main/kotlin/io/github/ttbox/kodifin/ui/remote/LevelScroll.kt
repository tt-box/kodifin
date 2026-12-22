package io.github.ttbox.kodifin.ui.remote

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow

internal data class ScrollPosition(val index: Int = 0, val offset: Int = 0)

/**
 * Positions de défilement des niveaux d'une navigation par dossiers (bibliothèque, dossiers
 * ouverts depuis la recherche) : en revenant au dossier parent, on retrouve l'endroit où l'on
 * était ; un dossier qu'on ouvre part toujours du haut ([forgetFrom]).
 *
 * Un niveau est repéré par sa profondeur (0 : racine) et son identifiant.
 */
internal class LevelScrollMemory {
    private val positions = mutableMapOf<Int, Pair<String?, ScrollPosition>>()

    /** Position à reprendre en (ré)affichant le niveau ; haut de liste s'il n'en a pas. */
    fun restore(depth: Int, id: String?): ScrollPosition =
        positions[depth]?.takeIf { it.first == id }?.second ?: ScrollPosition()

    fun save(depth: Int, id: String?, position: ScrollPosition) {
        positions[depth] = id to position
    }

    /** Oublie les niveaux à partir de [depth]. */
    fun forgetFrom(depth: Int) {
        positions.keys.removeAll { it >= depth }
    }
}

/**
 * État d'une liste de niveau, repris de [memory]. La position y est écrite au fil du défilement, et
 * non en quittant la composition : le volet qui remplace celui-ci lit la mémoire avant cette sortie.
 */
@Composable
internal fun rememberLevelListState(memory: LevelScrollMemory, depth: Int, id: String?): LazyListState {
    val state = remember(memory, depth, id) { memory.restore(depth, id).let { LazyListState(it.index, it.offset) } }
    LaunchedEffect(state) {
        snapshotFlow { ScrollPosition(state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset) }
            .collect { memory.save(depth, id, it) }
    }
    return state
}

/** Comme [rememberLevelListState], pour une grille. */
@Composable
internal fun rememberLevelGridState(memory: LevelScrollMemory, depth: Int, id: String?): LazyGridState {
    val state = remember(memory, depth, id) { memory.restore(depth, id).let { LazyGridState(it.index, it.offset) } }
    LaunchedEffect(state) {
        snapshotFlow { ScrollPosition(state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset) }
            .collect { memory.save(depth, id, it) }
    }
    return state
}
