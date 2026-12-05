package io.github.ttbox.kodifin.ui.remote

import io.github.ttbox.kodifin.model.PlaybackState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferShortcutTest {
    private val ready = RemoteUiState(
        connected = true,
        features = RemoteFeatures(transferOut = true),
        playback = PlaybackState(title = "Inception", durationMs = 60_000),
    )

    @Test
    fun `affiche si connecte, transferable et media en cours`() {
        assertTrue(ready.showsTransferShortcut())
        assertTrue(ready.copy(playback = PlaybackState(durationMs = 1)).showsTransferShortcut())
        assertTrue(ready.copy(playback = PlaybackState(title = "Radio")).showsTransferShortcut())
    }

    @Test
    fun `masque sinon`() {
        assertFalse(ready.copy(connected = false).showsTransferShortcut())
        assertFalse(ready.copy(features = RemoteFeatures()).showsTransferShortcut())
        assertFalse(ready.copy(playback = null).showsTransferShortcut())
        assertFalse(ready.copy(playback = PlaybackState(title = " ")).showsTransferShortcut())
    }
}
