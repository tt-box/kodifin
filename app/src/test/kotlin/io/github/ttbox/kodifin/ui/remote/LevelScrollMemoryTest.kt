package io.github.ttbox.kodifin.ui.remote

import org.junit.Assert.assertEquals
import org.junit.Test

class LevelScrollMemoryTest {
    private val memory = LevelScrollMemory().apply {
        save(0, null, ScrollPosition(12, 30))
        save(1, "films", ScrollPosition(40, 5))
        save(2, "saga", ScrollPosition(3, 0))
    }

    @Test
    fun `each level keeps its last position`() {
        memory.save(1, "films", ScrollPosition(41, 0))
        assertEquals(ScrollPosition(41, 0), memory.restore(1, "films"))
        assertEquals(ScrollPosition(12, 30), memory.restore(0, null))
    }

    @Test
    fun `an opened folder starts at the top and its parents keep their position`() {
        memory.forgetFrom(1)
        assertEquals(ScrollPosition(), memory.restore(1, "films"))
        assertEquals(ScrollPosition(), memory.restore(2, "saga"))
        assertEquals(ScrollPosition(12, 30), memory.restore(0, null))
    }

    @Test
    fun `another folder at the same depth starts at the top`() {
        assertEquals(ScrollPosition(), memory.restore(1, "series"))
    }
}
