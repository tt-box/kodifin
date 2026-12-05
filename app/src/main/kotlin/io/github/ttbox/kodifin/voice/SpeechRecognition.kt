package io.github.ttbox.kodifin.voice

import io.github.ttbox.kodifin.model.MediaEntry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** Moteur de reconnaissance effectivement utilisé. */
enum class VoiceEngine {
    /** Reconnaissance sur l'appareil : l'audio ne quitte pas le téléphone. */
    ON_DEVICE,

    /** Service de reconnaissance du système (souvent en ligne) : autorisé seulement par réglage. */
    CLOUD,
}

/** État de la reconnaissance locale pour la langue demandée. */
enum class OnDeviceStatus {
    /** Moteur local présent et langue installée. */
    READY,

    /** Moteur local présent, langue à télécharger (pack hors ligne). */
    NEEDS_DOWNLOAD,

    /** Pas de reconnaissance locale (Android 12 ou moins, constructeur, langue non prise en charge). */
    UNSUPPORTED,
}

/** Ce que l'appareil sait faire : reconnaissance locale, et service système (en ligne) présent. */
data class VoiceAvailability(val onDevice: OnDeviceStatus, val cloudAvailable: Boolean)

/** Raison pour laquelle la commande vocale ne peut pas démarrer. */
enum class VoiceUnavailable {
    /** Moteur local présent mais pack de langue absent (téléchargement proposé). */
    NEEDS_LANGUAGE_PACK,

    /** Pas de reconnaissance locale ; le service en ligne existe mais n'est pas autorisé. */
    CLOUD_NOT_ALLOWED,

    /** Aucune reconnaissance vocale sur l'appareil. */
    NO_RECOGNIZER,
}

/** Choix du moteur : [engine] à utiliser, ou [unavailable] avec la raison. */
data class EngineChoice(val engine: VoiceEngine? = null, val unavailable: VoiceUnavailable? = null) {
    companion object {
        /**
         * Local d'abord, toujours. Le service en ligne n'est utilisé que si l'utilisateur l'a
         * autorisé ([allowCloud]) et que la reconnaissance locale est impossible.
         */
        fun of(availability: VoiceAvailability, allowCloud: Boolean): EngineChoice = when {
            availability.onDevice == OnDeviceStatus.READY -> EngineChoice(engine = VoiceEngine.ON_DEVICE)
            allowCloud && availability.cloudAvailable -> EngineChoice(engine = VoiceEngine.CLOUD)
            availability.onDevice == OnDeviceStatus.NEEDS_DOWNLOAD -> EngineChoice(unavailable = VoiceUnavailable.NEEDS_LANGUAGE_PACK)
            availability.cloudAvailable -> EngineChoice(unavailable = VoiceUnavailable.CLOUD_NOT_ALLOWED)
            else -> EngineChoice(unavailable = VoiceUnavailable.NO_RECOGNIZER)
        }
    }
}

/** Échec de la reconnaissance, indépendant des codes Android. */
enum class VoiceError { NO_MATCH, TIMEOUT, PERMISSION, LANGUAGE_UNAVAILABLE, NETWORK, BUSY, OTHER }

/** Événements d'une écoute ; le flux se termine après [Result] ou [Error]. */
sealed interface VoiceEvent {
    data object Ready : VoiceEvent
    data class Partial(val text: String) : VoiceEvent

    /** Transcriptions proposées, de la plus probable à la moins probable. */
    data class Result(val alternatives: List<String>) : VoiceEvent
    data class Error(val error: VoiceError) : VoiceEvent
}

/**
 * Port de reconnaissance vocale (adaptateur Android : AndroidSpeechRecognizer). Aucun audio
 * n'est enregistré ni conservé par l'application ; seul le texte reconnu est utilisé.
 */
interface SpeechRecognizerPort {
    suspend fun availability(language: String): VoiceAvailability

    /** Écoute unique ; annuler la collecte arrête le micro et libère le moteur. */
    fun listen(language: String, engine: VoiceEngine): Flow<VoiceEvent>

    /** Demande au système de télécharger le pack hors ligne de [language] (Android 13+). */
    fun requestLanguagePack(language: String) {}

    /** Aucune reconnaissance (tests, appareils sans moteur). */
    object None : SpeechRecognizerPort {
        override suspend fun availability(language: String) = VoiceAvailability(OnDeviceStatus.UNSUPPORTED, cloudAvailable = false)
        override fun listen(language: String, engine: VoiceEngine): Flow<VoiceEvent> = emptyFlow()
    }
}

/**
 * Résultat à lancer directement pour « lance <titre> » : titre identique (hors accents et
 * casse), ou seul résultat lisible qui contient la demande. Sinon null : la recherche s'ouvre.
 */
fun pickPlayable(query: String, results: List<MediaEntry>): MediaEntry? {
    val q = normalizeVoice(query)
    if (q.isEmpty()) return null
    val playable = results.filterNot { it.browsable }
    playable.firstOrNull { normalizeVoice(it.title) == q }?.let { return it }
    return playable.filter { normalizeVoice(it.title).contains(q) }.singleOrNull()
}
