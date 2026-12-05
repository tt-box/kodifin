package io.github.ttbox.kodifin.ui.remote

import androidx.annotation.StringRes
import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.MediaEntry
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.SupportsChapters
import io.github.ttbox.kodifin.model.SupportsSearch
import io.github.ttbox.kodifin.model.SupportsSeekStep
import io.github.ttbox.kodifin.model.SupportsTracks
import io.github.ttbox.kodifin.text.UiText
import io.github.ttbox.kodifin.voice.EngineChoice
import io.github.ttbox.kodifin.voice.SpeechRecognizerPort
import io.github.ttbox.kodifin.voice.VoiceCommand
import io.github.ttbox.kodifin.voice.VoiceCommandParser
import io.github.ttbox.kodifin.voice.VoiceEngine
import io.github.ttbox.kodifin.voice.VoiceError
import io.github.ttbox.kodifin.voice.VoiceEvent
import io.github.ttbox.kodifin.voice.VoiceUnavailable
import io.github.ttbox.kodifin.voice.pickPlayable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

/** Écoute en cours : moteur utilisé et transcription partielle affichée. */
data class VoiceState(
    val listening: Boolean = false,
    val engine: VoiceEngine? = null,
    val partial: String? = null,
)

/**
 * Commande vocale de la télécommande : écoute (locale, ou en ligne si l'utilisateur l'a
 * autorisé), analyse de la phrase, puis exécution sur l'appareil connecté. Une commande que
 * l'appareil ne sait pas faire est refusée avec un message, jamais envoyée à l'aveugle.
 */
class VoiceFeature internal constructor(
    private val session: RemoteSession,
    private val speech: SpeechRecognizerPort,
    private val search: SearchFeature,
    private val playEntry: (MediaEntry) -> Unit,
    private val language: String = LANGUAGE,
) {
    private var job: Job? = null

    /** Bouton micro : démarre l'écoute, ou l'arrête si elle est en cours. */
    fun toggle(allowCloud: Boolean) = if (job?.isActive == true) stop() else start(allowCloud)

    /** [allowCloud] : réglage « Autoriser la reconnaissance en ligne ». */
    fun start(allowCloud: Boolean) {
        if (job?.isActive == true) return
        if (!session.value.connected) {
            session.message(UiText.Res(R.string.remote_not_connected))
            return
        }
        session.update { it.copy(voice = VoiceState(listening = true)) }
        job = session.scope.launch {
            try {
                val choice = EngineChoice.of(speech.availability(language), allowCloud)
                val engine = choice.engine
                if (engine == null) {
                    if (choice.unavailable == VoiceUnavailable.NEEDS_LANGUAGE_PACK) speech.requestLanguagePack(language)
                    choice.unavailable?.let { session.message(it.text) }
                    return@launch
                }
                session.update { it.copy(voice = it.voice.copy(engine = engine)) }
                speech.listen(language, engine).collect(::onEvent)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                session.message(VoiceError.OTHER.text)
            } finally {
                session.update { it.copy(voice = VoiceState()) }
            }
        }
    }

    /** Arrête l'écoute (micro coupé, moteur libéré). */
    fun stop() {
        job?.cancel()
        job = null
        session.update { it.copy(voice = VoiceState()) }
    }

    private suspend fun onEvent(event: VoiceEvent) {
        when (event) {
            VoiceEvent.Ready -> Unit
            is VoiceEvent.Partial -> session.update { it.copy(voice = it.voice.copy(partial = event.text)) }
            is VoiceEvent.Result -> handle(event.alternatives)
            is VoiceEvent.Error -> session.message(event.error.text)
        }
    }

    /** Première transcription comprise parmi les propositions du moteur. */
    internal suspend fun handle(alternatives: List<String>) {
        val command = alternatives.map(VoiceCommandParser::parse).firstOrNull { it !is VoiceCommand.Unknown }
        if (command == null) {
            session.message(UiText.Res(R.string.voice_not_understood, alternatives.firstOrNull().orEmpty()))
            return
        }
        execute(command)
    }

    internal suspend fun execute(command: VoiceCommand) {
        val s = session.value
        when (command) {
            is VoiceCommand.Key -> key(command, s)
            VoiceCommand.Pause, VoiceCommand.Resume -> {
                val wantPlaying = command == VoiceCommand.Resume
                when {
                    RemoteKey.PLAY_PAUSE !in s.supportedKeys -> unsupported(command)
                    s.playback != null && s.playback.isPlaying == wantPlaying ->
                        session.message(UiText.Res(if (wantPlaying) R.string.voice_already_playing else R.string.voice_already_paused))
                    else -> send(command.label) { it.send(RemoteKey.PLAY_PAUSE) }
                }
            }
            is VoiceCommand.SetVolume ->
                if (Capability.VOLUME in s.capabilities) send(command.label) { it.setVolume(command.percent) } else unsupported(command)
            is VoiceCommand.Seek -> seek(command, s)
            VoiceCommand.NextSubtitle -> typed<SupportsTracks>(s.features.tracks, command) { it.nextSubtitle() }
            VoiceCommand.NextAudio -> typed<SupportsTracks>(s.features.tracks, command) { it.nextAudioTrack() }
            VoiceCommand.NextChapter -> typed<SupportsChapters>(s.features.chapters, command) { it.nextChapter() }
            VoiceCommand.PreviousChapter -> typed<SupportsChapters>(s.features.chapters, command) { it.previousChapter() }
            is VoiceCommand.Search -> if (s.features.search) search.openWith(command.query) else unsupported(command)
            is VoiceCommand.Play -> play(command, s)
            is VoiceCommand.Unknown -> session.message(UiText.Res(R.string.voice_not_understood, command.text))
        }
    }

    private fun key(command: VoiceCommand.Key, s: RemoteUiState) {
        val key = command.key
        val volume = s.playback?.volumePercent
        when {
            key in s.supportedKeys -> send(command.label) { c -> repeat(command.times) { c.send(key) } }
            // Pas de touche volume (UPnP…) mais un volume réglable : pas de 5 %.
            (key == RemoteKey.VOLUME_UP || key == RemoteKey.VOLUME_DOWN) && Capability.VOLUME in s.capabilities && volume != null -> {
                val step = VOLUME_STEP * command.times * if (key == RemoteKey.VOLUME_UP) 1 else -1
                val target = (volume + step).coerceIn(0, 100)
                send(VoiceCommand.SetVolume(target).label) { it.setVolume(target) }
            }
            else -> unsupported(command)
        }
    }

    private fun seek(command: VoiceCommand.Seek, s: RemoteUiState) {
        val playback = s.playback
        val fallbackKey = if (command.deltaMs >= 0) RemoteKey.FAST_FORWARD else RemoteKey.REWIND
        when {
            s.features.seekStep -> typed<SupportsSeekStep>(true, command) { it.seekBy(command.deltaMs) }
            Capability.SEEK in s.capabilities && playback != null && playback.durationMs > 0 -> {
                val target = (playback.positionMs + command.deltaMs).coerceIn(0, playback.durationMs)
                send(command.label) { it.seekTo(target) }
            }
            fallbackKey in s.supportedKeys -> send(command.label) { it.send(fallbackKey) }
            else -> unsupported(command)
        }
    }

    /** « lance <titre> » : lancé directement si un résultat s'impose, sinon recherche affichée. */
    private suspend fun play(command: VoiceCommand.Play, s: RemoteUiState) {
        val c = session.connectedAs<SupportsSearch>()
        if (c == null || !s.features.search) {
            unsupported(command)
            return
        }
        val results = session.load { c.search(command.query, emptySet(), PLAY_SEARCH_LIMIT) } ?: return
        val pick = pickPlayable(command.query, results)
        if (pick != null && s.features.library) {
            playEntry(pick)
            session.message(UiText.Res(R.string.voice_playing, pick.title))
        } else {
            search.openWith(command.query)
        }
    }

    private fun send(label: UiText, action: suspend (RemoteController) -> Unit) =
        session.run(after = { session.message(UiText.Res(R.string.voice_done, label)) }, action = action)

    private inline fun <reified T : Any> typed(available: Boolean, command: VoiceCommand, crossinline action: suspend (T) -> Unit) {
        if (!available) {
            unsupported(command)
            return
        }
        session.runOn<T>(after = { session.message(UiText.Res(R.string.voice_done, command.label)) }, action = action)
    }

    private fun unsupported(command: VoiceCommand) = session.message(UiText.Res(R.string.voice_unsupported, command.label))

    internal companion object {
        /** Grammaire et interface en français. */
        const val LANGUAGE = "fr-FR"
        const val VOLUME_STEP = 5
        const val PLAY_SEARCH_LIMIT = 10
    }
}

/** Libellé court d'une commande, pour la confirmation (« Commande vocale : Haut ×3 »). */
internal val VoiceCommand.label: UiText
    get() = when (this) {
        is VoiceCommand.Key -> {
            val base = UiText.Res(key.labelRes)
            if (times > 1) UiText.Res(R.string.voice_repeat, base, times) else base
        }
        VoiceCommand.Pause -> UiText.Res(R.string.remote_key_pause)
        VoiceCommand.Resume -> UiText.Res(R.string.remote_key_play)
        is VoiceCommand.SetVolume -> UiText.Res(R.string.voice_cmd_volume, percent)
        is VoiceCommand.Seek -> {
            val seconds = abs(deltaMs) / 1000
            UiText.Res(if (deltaMs >= 0) R.string.voice_cmd_seek_forward else R.string.voice_cmd_seek_back, seconds)
        }
        VoiceCommand.NextSubtitle -> UiText.Res(R.string.remote_subtitles_next)
        VoiceCommand.NextAudio -> UiText.Res(R.string.remote_audio_next)
        VoiceCommand.NextChapter -> UiText.Res(R.string.voice_cmd_next_chapter)
        VoiceCommand.PreviousChapter -> UiText.Res(R.string.voice_cmd_previous_chapter)
        is VoiceCommand.Search -> UiText.Res(R.string.voice_cmd_search, query)
        is VoiceCommand.Play -> UiText.Res(R.string.voice_cmd_play, query)
        is VoiceCommand.Unknown -> UiText.Raw(text)
    }

@get:StringRes
internal val RemoteKey.labelRes: Int
    get() = when (this) {
        RemoteKey.UP -> R.string.remote_key_up
        RemoteKey.DOWN -> R.string.remote_key_down
        RemoteKey.LEFT -> R.string.remote_key_left
        RemoteKey.RIGHT -> R.string.remote_key_right
        RemoteKey.SELECT -> R.string.remote_key_ok
        RemoteKey.BACK -> R.string.remote_back
        RemoteKey.HOME -> R.string.remote_key_home
        RemoteKey.MENU -> R.string.remote_key_context_menu
        RemoteKey.INFO -> R.string.remote_key_info
        RemoteKey.PLAY_PAUSE -> R.string.remote_key_play
        RemoteKey.STOP -> R.string.remote_key_stop
        RemoteKey.NEXT -> R.string.remote_key_next
        RemoteKey.PREVIOUS -> R.string.remote_key_previous
        RemoteKey.REWIND -> R.string.remote_key_rewind
        RemoteKey.FAST_FORWARD -> R.string.remote_key_fast_forward
        RemoteKey.VOLUME_UP -> R.string.remote_key_volume_up
        RemoteKey.VOLUME_DOWN -> R.string.remote_key_volume_down
        RemoteKey.MUTE -> R.string.remote_key_mute
    }

internal val VoiceUnavailable.text: UiText
    get() = UiText.Res(
        when (this) {
            VoiceUnavailable.NEEDS_LANGUAGE_PACK -> R.string.voice_needs_language_pack
            VoiceUnavailable.CLOUD_NOT_ALLOWED -> R.string.voice_no_local_cloud_disabled
            VoiceUnavailable.NO_RECOGNIZER -> R.string.voice_no_recognizer
        },
    )

internal val VoiceError.text: UiText
    get() = UiText.Res(
        when (this) {
            VoiceError.NO_MATCH -> R.string.voice_error_no_match
            VoiceError.TIMEOUT -> R.string.voice_error_timeout
            VoiceError.PERMISSION -> R.string.voice_error_permission
            VoiceError.LANGUAGE_UNAVAILABLE -> R.string.voice_needs_language_pack
            VoiceError.NETWORK -> R.string.voice_error_network
            VoiceError.BUSY -> R.string.voice_error_busy
            VoiceError.OTHER -> R.string.voice_error_other
        },
    )
