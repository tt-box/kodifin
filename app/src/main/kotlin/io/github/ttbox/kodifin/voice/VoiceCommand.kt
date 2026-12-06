package io.github.ttbox.kodifin.voice

import io.github.ttbox.kodifin.model.RemoteKey

/** Indépendante de l'appareil piloté. */
sealed interface VoiceCommand {
    data class Key(val key: RemoteKey, val times: Int = 1) : VoiceCommand

    /** Sans effet si la lecture est déjà arrêtée. */
    data object Pause : VoiceCommand

    /** Sans effet si elle est déjà en cours. */
    data object Resume : VoiceCommand

    data class SetVolume(val percent: Int) : VoiceCommand

    /** Négatif : en arrière. */
    data class Seek(val deltaMs: Long) : VoiceCommand

    data object NextSubtitle : VoiceCommand
    data object NextAudio : VoiceCommand
    data object NextChapter : VoiceCommand
    data object PreviousChapter : VoiceCommand

    data class Search(val query: String) : VoiceCommand

    /** Lancé seulement s'il n'y a qu'un candidat évident. */
    data class Play(val query: String) : VoiceCommand

    data class Unknown(val text: String) : VoiceCommand
}
