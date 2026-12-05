package io.github.ttbox.kodifin.ui.remote

import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.model.Chapter
import io.github.ttbox.kodifin.text.UiText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaProgressTest {
    private val chapters = listOf(Chapter(0, "Intro"), Chapter(60_000), Chapter(300_000, "Fin"))

    @Test
    fun `current chapter is the last one started`() {
        assertEquals(0, chapterAt(chapters, 0))
        assertEquals(1, chapterAt(chapters, 299_999))
        assertEquals(2, chapterAt(chapters, 400_000))
        assertNull(chapterAt(listOf(Chapter(10_000)), 5_000))
    }

    @Test
    fun `chapter label shows rank and optional name`() {
        assertEquals(UiText.Res(R.string.remote_chapter_named, 1, 3, "Intro"), chapterLabel(chapters, 0))
        assertEquals(UiText.Res(R.string.remote_chapter, 2, 3), chapterLabel(chapters, 1))
    }

    @Test
    fun `chapter widths follow durations when all are wide enough`() {
        // 0–60 s, 60–300 s, 300–600 s.
        val weights = chapterWeights(chapters, 600_000, minFraction = 0.05f)
        assertEquals(listOf(0.1f, 0.4f, 0.5f), weights.map { Math.round(it * 1000) / 1000f })
    }

    @Test
    fun `very short chapters keep a touchable width, taken from the long ones`() {
        val chapters = listOf(Chapter(0), Chapter(1_000), Chapter(2_000), Chapter(3_000))
        val weights = chapterWeights(chapters, 3_600_000, minFraction = 0.1f)
        assertEquals(1f, weights.sum(), 1e-4f)
        assertTrue(weights.take(3).all { it >= 0.1f - 1e-6f })
        assertEquals(0.7f, weights.last(), 1e-4f)
    }

    @Test
    fun `too many chapters for the minimum share the band equally`() {
        val chapters = List(20) { Chapter(it * 1_000L) }
        val weights = chapterWeights(chapters, 3_600_000, minFraction = 0.1f)
        assertTrue(weights.all { kotlin.math.abs(it - 0.05f) < 1e-4f })
    }
}
