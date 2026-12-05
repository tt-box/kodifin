package io.github.ttbox.kodifin.voice

import io.github.ttbox.kodifin.model.RemoteKey

/** Commande comprise dans une phrase prononcée (indépendante de l'appareil piloté). */
sealed interface VoiceCommand {
    /** Touche de la télécommande, répétée [times] fois (« bas trois fois »). */
    data class Key(val key: RemoteKey, val times: Int = 1) : VoiceCommand

    /** Mettre en pause (sans effet si la lecture est déjà arrêtée). */
    data object Pause : VoiceCommand

    /** Reprendre la lecture (sans effet si elle est déjà en cours). */
    data object Resume : VoiceCommand

    data class SetVolume(val percent: Int) : VoiceCommand

    /** Saut relatif ; négatif : en arrière. */
    data class Seek(val deltaMs: Long) : VoiceCommand

    data object NextSubtitle : VoiceCommand
    data object NextAudio : VoiceCommand
    data object NextChapter : VoiceCommand
    data object PreviousChapter : VoiceCommand

    /** Ouvrir la recherche avec [query]. */
    data class Search(val query: String) : VoiceCommand

    /** Chercher [query] et le lancer s'il n'y a qu'un candidat évident. */
    data class Play(val query: String) : VoiceCommand

    /** Phrase non reconnue. */
    data class Unknown(val text: String) : VoiceCommand
}
