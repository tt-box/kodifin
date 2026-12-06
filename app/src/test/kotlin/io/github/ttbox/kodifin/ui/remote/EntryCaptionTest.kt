package io.github.ttbox.kodifin.ui.remote

import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.model.MediaEntry
import io.github.ttbox.kodifin.model.MediaKind
import io.github.ttbox.kodifin.model.MediaSection
import io.github.ttbox.kodifin.model.StandardSection
import io.github.ttbox.kodifin.text.UiText
import io.github.ttbox.kodifin.text.labelRes
import io.github.ttbox.kodifin.text.text
import org.junit.Assert.assertEquals
import org.junit.Test

/** Les protocoles publient des valeurs brutes (durée, piste, rôle de rubrique) ; l'application les met en forme. */
class EntryCaptionTest {
    private val episode = MediaEntry(
        "e1", "Pilote", "Série", kind = MediaKind.EPISODE, season = 1, episode = 3, durationMs = 2_520_000,
    )

    @Test
    fun `episode captions add code and translated duration`() {
        val duration = UiText.Res(R.string.remote_duration_minutes, 42)
        assertEquals(listOf(UiText.Raw("Série"), UiText.Raw("S01E03"), duration), episode.listCaption())
        assertEquals(listOf(UiText.Raw("S01E03"), UiText.Raw("Série"), duration), episode.posterCaption())
        assertEquals(listOf(UiText.Raw("Série"), duration), episode.seriesCaption())
        val long = episode.copy(subtitle = null, durationMs = 3_900_000)
        assertEquals(listOf(UiText.Raw("S01E03"), UiText.Res(R.string.remote_duration_hours, 1, 5)), long.listCaption())
    }

    @Test
    fun `song track number is translated and the year is not repeated`() {
        val song = MediaEntry("s1", "One More Time", kind = MediaKind.SONG, trackNumber = 1)
        assertEquals(listOf(UiText.Res(R.string.remote_track_number, 1)), song.listCaption())
        // Kodi publie l'année à la fois en sous-titre et en champ année.
        val movie = MediaEntry("m1", "Alien", "1979", kind = MediaKind.MOVIE, year = 1979)
        assertEquals(listOf(UiText.Raw("1979")), movie.posterCaption())
    }

    @Test
    fun `unnamed season is titled by its number`() {
        assertEquals(UiText.Res(R.string.remote_season_number, 0), MediaEntry("s", "", kind = MediaKind.SEASON, season = 0).titleText())
        assertEquals(UiText.Raw("Spéciaux"), MediaEntry("s", "Spéciaux", kind = MediaKind.SEASON, season = 0).titleText())
        assertEquals(UiText.Raw(""), MediaEntry("x", "").titleText())
    }

    @Test
    fun `standard sections are translated, server sections keep their name`() {
        assertEquals(UiText.Res(R.string.section_movies), MediaSection("movies", standard = StandardSection.MOVIES).text)
        assertEquals(UiText.Raw("Mes films"), MediaSection("v1", "Mes films").text)
        StandardSection.entries.forEach { assertEquals(UiText.Res(it.labelRes), MediaSection(it.name, standard = it).text) }
    }
}
