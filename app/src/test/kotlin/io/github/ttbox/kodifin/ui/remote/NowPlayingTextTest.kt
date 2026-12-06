package io.github.ttbox.kodifin.ui.remote

import io.github.ttbox.kodifin.model.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Libellés du média en cours : sous-titre musique / application. */
class NowPlayingTextTest {
    @Test
    fun `music subtitle is artist then album, else the sender app`() {
        assertEquals(
            NowPlayingTitles("Titre", "Groupe · Album"),
            nowPlayingTitles(PlaybackState(title = "Titre", artist = "Groupe", album = "Album", appName = "Spotify")),
        )
        assertEquals("YouTube", nowPlayingTitles(PlaybackState(title = "Vidéo", appName = "YouTube")).subtitle)
        // Application dont le nom est le titre lui-même : pas de répétition.
        assertNull(nowPlayingTitles(PlaybackState(title = "YouTube", appName = "YouTube")).subtitle)
        assertNull(nowPlayingTitles(PlaybackState(title = "Film")).subtitle)
    }
}
