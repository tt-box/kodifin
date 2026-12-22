package io.github.ttbox.kodifin.voice

import io.github.ttbox.kodifin.model.MediaEntry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

enum class VoiceEngine {
    /** L'audio ne quitte pas le téléphone. */
    ON_DEVICE,

    /** Souvent en ligne : autorisé seulement par réglage. */
    CLOUD,
}

enum class OnDeviceStatus {
    READY,

    /** Pack hors ligne à télécharger. */
    NEEDS_DOWNLOAD,

    /** Android 12 ou moins, constructeur, langue non prise en charge. */
    UNSUPPORTED,
}

data class VoiceAvailability(val onDevice: OnDeviceStatus, val cloudAvailable: Boolean)

enum class VoiceUnavailable {
    /** Téléchargement proposé. */
    NEEDS_LANGUAGE_PACK,

    /** Le service en ligne existe mais n'est pas autorisé. */
    CLOUD_NOT_ALLOWED,

    NO_RECOGNIZER,
}

data class EngineChoice(val engine: VoiceEngine? = null, val unavailable: VoiceUnavailable? = null) {
    companion object {
        /** Local d'abord, toujours. En ligne seulement si autorisé ([allowCloud]) et local impossible. */
        fun of(availability: VoiceAvailability, allowCloud: Boolean): EngineChoice = when {
            availability.onDevice == OnDeviceStatus.READY -> EngineChoice(engine = VoiceEngine.ON_DEVICE)
            allowCloud && availability.cloudAvailable -> EngineChoice(engine = VoiceEngine.CLOUD)
            availability.onDevice == OnDeviceStatus.NEEDS_DOWNLOAD -> EngineChoice(unavailable = VoiceUnavailable.NEEDS_LANGUAGE_PACK)
            availability.cloudAvailable -> EngineChoice(unavailable = VoiceUnavailable.CLOUD_NOT_ALLOWED)
            else -> EngineChoice(unavailable = VoiceUnavailable.NO_RECOGNIZER)
        }
    }
}

enum class VoiceError { NO_MATCH, TIMEOUT, PERMISSION, LANGUAGE_UNAVAILABLE, NETWORK, BUSY, OTHER }

/** Le flux se termine après [Result] ou [Error]. */
sealed interface VoiceEvent {
    data object Ready : VoiceEvent
    data class Partial(val text: String) : VoiceEvent

    /** De la plus probable à la moins probable. */
    data class Result(val alternatives: List<String>) : VoiceEvent
    data class Error(val error: VoiceError) : VoiceEvent
}

/** Aucun audio n'est enregistré ni conservé ; seul le texte reconnu est utilisé. */
interface SpeechRecognizerPort {
    suspend fun availability(language: String): VoiceAvailability

    /** Annuler la collecte arrête le micro et libère le moteur. */
    fun listen(language: String, engine: VoiceEngine): Flow<VoiceEvent>

    /** Android 13+. */
    fun requestLanguagePack(language: String) {}

    object None : SpeechRecognizerPort {
        override suspend fun availability(language: String) = VoiceAvailability(OnDeviceStatus.UNSUPPORTED, cloudAvailable = false)
        override fun listen(language: String, engine: VoiceEngine): Flow<VoiceEvent> = emptyFlow()
    }
}

/**
 * Seul titre identique (hors accents et casse), à défaut seul résultat lisible qui contient la demande. `null` :
 * à l'utilisateur de choisir, y compris entre deux homonymes (film et son remake).
 */
fun pickPlayable(query: String, results: List<MediaEntry>): MediaEntry? {
    val q = normalizeVoice(query)
    if (q.isEmpty()) return null
    val playable = results.filterNot { it.browsable }
    val exact = playable.filter { normalizeVoice(it.title) == q }
    if (exact.isNotEmpty()) return exact.singleOrNull()
    return playable.filter { normalizeVoice(it.title).contains(q) }.singleOrNull()
}
