package io.github.ttbox.kodifin.connection

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

fun interface NetworkChanges {
    /** Tant qu'il est collecté. */
    fun changes(): Flow<Unit>

    companion object {
        val None = NetworkChanges { emptyFlow() }
    }
}
