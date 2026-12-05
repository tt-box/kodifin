package io.github.ttbox.kodifin.ui.remote

import org.junit.Assert.assertEquals
import org.junit.Test

/** Positions de défilement retrouvées au retour vers le dossier parent. */
class LevelScrollMemoryTest {
    @Test
    fun `going back to the parent restores its position`() {
        val memory = LevelScrollMemory()
        // Racine, puis dossier « films » : la racine quittée en descendant est retenue.
        memory.leave(0, null, ScrollPosition(12, 30), currentDepth = 1)
        memory.leave(1, "films", ScrollPosition(40, 5), currentDepth = 2)
        assertEquals(ScrollPosition(40, 5), memory.restore(1, "films"))
        assertEquals(ScrollPosition(12, 30), memory.restore(0, null))
    }

    @Test
    fun `a folder left upwards starts at the top when reopened`() {
        val memory = LevelScrollMemory()
        memory.leave(0, null, ScrollPosition(12, 30), currentDepth = 1)
        memory.leave(1, "films", ScrollPosition(40, 5), currentDepth = 2)
        // Retour à la racine : « films » et ses sous-dossiers sont oubliés, la racine reste.
        memory.leave(2, "saga", ScrollPosition(3, 0), currentDepth = 1)
        memory.leave(1, "films", ScrollPosition(40, 5), currentDepth = 0)
        assertEquals(ScrollPosition(), memory.restore(1, "films"))
        assertEquals(ScrollPosition(), memory.restore(2, "saga"))
        assertEquals(ScrollPosition(12, 30), memory.restore(0, null))
    }

    @Test
    fun `another folder at the same depth starts at the top`() {
        val memory = LevelScrollMemory()
        memory.leave(1, "films", ScrollPosition(40, 5), currentDepth = 2)
        assertEquals(ScrollPosition(), memory.restore(1, "series"))
    }
}
