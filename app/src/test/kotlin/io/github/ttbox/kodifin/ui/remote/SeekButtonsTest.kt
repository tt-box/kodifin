package io.github.ttbox.kodifin.ui.remote

import io.github.ttbox.kodifin.model.RemoteKey
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SeekButtonsTest {
    @Test
    fun `flèches gauche et droite présentes, pas de touches −30 s et +30 s`() {
        assertFalse(showsSeekButtons(seekStep = true, keys = setOf(RemoteKey.LEFT, RemoteKey.RIGHT, RemoteKey.SELECT)))
    }

    @Test
    fun `sans flèches, les touches −30 s et +30 s restent le seul saut relatif`() {
        assertTrue(showsSeekButtons(seekStep = true, keys = setOf(RemoteKey.PLAY_PAUSE)))
        assertTrue(showsSeekButtons(seekStep = true, keys = setOf(RemoteKey.LEFT)))
    }

    @Test
    fun `sans saut relatif, jamais de touches −30 s et +30 s`() {
        assertFalse(showsSeekButtons(seekStep = false, keys = emptySet()))
    }
}
