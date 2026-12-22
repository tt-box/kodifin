package io.github.ttbox.kodifin.voice

import io.github.ttbox.kodifin.model.MediaEntry
import io.github.ttbox.kodifin.voice.OnDeviceStatus.NEEDS_DOWNLOAD
import io.github.ttbox.kodifin.voice.OnDeviceStatus.READY
import io.github.ttbox.kodifin.voice.OnDeviceStatus.UNSUPPORTED
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechRecognitionTest {

    private fun choice(onDevice: OnDeviceStatus, cloud: Boolean, allowCloud: Boolean) =
        EngineChoice.of(VoiceAvailability(onDevice, cloud), allowCloud)

    @Test
    fun `le local est toujours prefere, meme si le cloud est autorise`() {
        assertEquals(EngineChoice(engine = VoiceEngine.ON_DEVICE), choice(READY, cloud = true, allowCloud = true))
        assertEquals(EngineChoice(engine = VoiceEngine.ON_DEVICE), choice(READY, cloud = false, allowCloud = false))
    }

    @Test
    fun `le cloud n'est utilise que s'il est autorise`() {
        assertEquals(EngineChoice(engine = VoiceEngine.CLOUD), choice(UNSUPPORTED, cloud = true, allowCloud = true))
        assertEquals(EngineChoice(engine = VoiceEngine.CLOUD), choice(NEEDS_DOWNLOAD, cloud = true, allowCloud = true))
        assertEquals(EngineChoice(unavailable = VoiceUnavailable.CLOUD_NOT_ALLOWED), choice(UNSUPPORTED, cloud = true, allowCloud = false))
    }

    @Test
    fun `pack de langue a telecharger ou aucun moteur`() {
        assertEquals(EngineChoice(unavailable = VoiceUnavailable.NEEDS_LANGUAGE_PACK), choice(NEEDS_DOWNLOAD, cloud = true, allowCloud = false))
        assertEquals(EngineChoice(unavailable = VoiceUnavailable.NEEDS_LANGUAGE_PACK), choice(NEEDS_DOWNLOAD, cloud = false, allowCloud = true))
        assertEquals(EngineChoice(unavailable = VoiceUnavailable.NO_RECOGNIZER), choice(UNSUPPORTED, cloud = false, allowCloud = true))
    }

    @Test
    fun `port None, rien de disponible, aucun evenement`() = runTest {
        val none = SpeechRecognizerPort.None
        assertEquals(VoiceAvailability(UNSUPPORTED, cloudAvailable = false), none.availability("fr-FR"))
        assertTrue(none.listen("fr-FR", VoiceEngine.ON_DEVICE).toList().isEmpty())
        none.requestLanguagePack("fr-FR")
    }

    @Test
    fun `pickPlayable, titre identique, ou seul resultat contenant la demande`() {
        val inception = MediaEntry("1", "Inception")
        val folder = MediaEntry("d", "Inception", browsable = true)
        assertEquals(inception, pickPlayable("inception", listOf(folder, inception, MediaEntry("2", "Inception: making of"))))
        assertEquals(inception, pickPlayable("Incèption", listOf(inception)))

        val dark = MediaEntry("3", "Dark Knight")
        assertEquals(dark, pickPlayable("dark", listOf(dark, MediaEntry("4", "Bright"))))
        assertNull(pickPlayable("dark", listOf(dark, MediaEntry("5", "Dark City"))))
        assertNull(pickPlayable("dark", listOf(MediaEntry("6", "Dark", browsable = true))))
        assertNull(pickPlayable("  ", listOf(dark)))
        assertNull(pickPlayable("dark", emptyList()))
    }

    @Test
    fun `pickPlayable, deux homonymes exacts, aucun choix`() {
        val remakes = listOf(MediaEntry("1", "Dune", year = 1984), MediaEntry("2", "Dune", year = 2021))
        assertNull(pickPlayable("dune", remakes))
        assertNull(pickPlayable("dune", remakes + MediaEntry("3", "Dune Drifter")))
    }
}
