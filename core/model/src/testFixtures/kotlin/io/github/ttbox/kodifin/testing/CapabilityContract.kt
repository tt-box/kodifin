package io.github.ttbox.kodifin.testing

import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.ControlFeature
import io.github.ttbox.kodifin.model.DeclaresAvailability
import io.github.ttbox.kodifin.model.PowerAction
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RepeatMode
import io.github.ttbox.kodifin.model.SupportsChapters
import io.github.ttbox.kodifin.model.SupportsFullscreen
import io.github.ttbox.kodifin.model.SupportsImages
import io.github.ttbox.kodifin.model.SupportsItemInfo
import io.github.ttbox.kodifin.model.SupportsLibrary
import io.github.ttbox.kodifin.model.SupportsLibraryMaintenance
import io.github.ttbox.kodifin.model.SupportsMediaDetails
import io.github.ttbox.kodifin.model.SupportsNotify
import io.github.ttbox.kodifin.model.SupportsPlayMode
import io.github.ttbox.kodifin.model.SupportsPower
import io.github.ttbox.kodifin.model.SupportsQueue
import io.github.ttbox.kodifin.model.SupportsSearch
import io.github.ttbox.kodifin.model.SupportsSeekStep
import io.github.ttbox.kodifin.model.SupportsSeries
import io.github.ttbox.kodifin.model.SupportsSpeed
import io.github.ttbox.kodifin.model.SupportsSyncOffset
import io.github.ttbox.kodifin.model.SupportsTargets
import io.github.ttbox.kodifin.model.SupportsTracks
import io.github.ttbox.kodifin.model.SupportsTransferIn
import io.github.ttbox.kodifin.model.SupportsTransferOut
import io.github.ttbox.kodifin.model.SupportsUiCommands
import io.github.ttbox.kodifin.model.TransferableMedia
import io.github.ttbox.kodifin.model.UnsupportedAction
import io.github.ttbox.kodifin.model.UnsupportedActionException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.fail

/**
 * Refus qui dépendent du contenu (média en cours, élément visé, texte saisi) et non d'une
 * fonction absente : le contrat appelle les méthodes avec des arguments neutres (élément « 1 »,
 * aucun média en lecture), qu'un contrôleur peut légitimement refuser ainsi. Exemple : Kodi
 * refuse de parcourir un identifiant sans type (`UnsupportedAction.Browse`).
 */
fun UnsupportedAction.dependsOnContent(): Boolean = when (this) {
    UnsupportedAction.NoSubtitles,
    UnsupportedAction.NoAudioTracks,
    UnsupportedAction.NoChapters,
    UnsupportedAction.Browse,
    UnsupportedAction.Play,
    UnsupportedAction.Enqueue,
    is UnsupportedAction.MediaType,
    is UnsupportedAction.Characters,
    -> true
    else -> false
}

/**
 * Ce qu'un contrôleur annonce ne doit jamais lever [UnsupportedActionException] : l'interface s'y
 * fie pour afficher les commandes. Sont annoncés [RemoteController.capabilities],
 * [RemoteController.supportedKeys] et chaque interface `Supports*` implémentée, sauf si
 * [DeclaresAvailability.isAvailable] la masque (même règle que `RemoteFeatures.of`).
 * [SupportsUiCommands.uiCommand] n'est essayée que pour [SupportsUiCommands.uiCommands],
 * [SupportsPower.power] que pour [SupportsPower.availablePowerActions], en dernier.
 * 
 * Chaque action est appelée une fois avec des arguments neutres ; les autres erreurs et les refus
 * liés au contenu ([dependsOnContent]) sont tolérés. L'appareil doit pointer vers une adresse qui
 * refuse vite (127.0.0.1:1) ou un faux transport.
 * 
 * NOW_PLAYING : [RemoteController.playbackState] ne doit être ni le flux vide par défaut, ni lever
 * « non pris en charge », ni se terminer sans émettre ; observé au plus [nowPlayingProbeMs] ms.
 * 
 * [knownGaps] : manquements tolérés TEMPORAIREMENT, par libellé d'échec (ex. `SupportsQueue.clearQueue`) ;
 * une exception devenue inutile fait échouer le contrat pour qu'elle soit retirée.
 */
suspend fun assertHonorsCapabilities(
    controller: RemoteController,
    nowPlayingProbeMs: Long = 500,
    knownGaps: Set<String> = emptySet(),
) {
    val run = ContractRun(knownGaps)

    controller.supportedKeys.forEach { key -> run.attempt("touche $key") { controller.send(key) } }
    controller.capabilities.forEach { capability ->
        when (capability) {
            Capability.VOLUME -> run.attempt("capacité VOLUME") { controller.setVolume(50) }
            Capability.SEEK -> run.attempt("capacité SEEK") { controller.seekTo(1_000) }
            Capability.PLAY_URL -> run.attempt("capacité PLAY_URL") { controller.playUrl("http://127.0.0.1:1/video.mp4", "Vidéo") }
            Capability.TEXT_INPUT -> run.attempt("capacité TEXT_INPUT") { controller.sendText("a") }
            Capability.NOW_PLAYING -> run.attempt("capacité NOW_PLAYING") {
                val flow = controller.playbackState()
                if (flow === emptyFlow<Any>()) {
                    run.failures += "capacité NOW_PLAYING : playbackState() est le flux vide par défaut"
                    return@attempt
                }
                try {
                    withTimeoutOrNull(nowPlayingProbeMs) { flow.first() }
                } catch (_: NoSuchElementException) {
                    run.failures += "capacité NOW_PLAYING : playbackState() se termine sans rien émettre"
                }
            }
            // Pas d'action propre : couvertes par les touches.
            Capability.NAVIGATION, Capability.PLAYBACK -> Unit
        }
    }

    run.checkOptionalFeatures(controller)

    (knownGaps - run.gapsSeen).forEach { label ->
        run.failures += "$label : exception connue devenue inutile (l'appel ne lève plus « non pris en charge »), à retirer"
    }
    if (run.failures.isNotEmpty()) {
        fail("${controller.device.kind} annonce des actions qu'il ne prend pas en charge :\n" + run.failures.joinToString("\n"))
    }
}

/** [gapsSeen] : manquements connus effectivement rencontrés. */
private class ContractRun(private val knownGaps: Set<String>) {
    val failures = mutableListOf<String>()
    val gapsSeen = mutableSetOf<String>()

    /** Seul un « non pris en charge » qui ne dépend pas du contenu est retenu. */
    suspend fun attempt(label: String, block: suspend () -> Unit) {
        val error = try {
            block()
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            e
        }
        val unsupported = generateSequence(error) { it.cause }
            .filterIsInstance<UnsupportedActionException>()
            .firstOrNull() ?: return
        if (unsupported.action.dependsOnContent()) return
        if (label in knownGaps) gapsSeen += label else failures += "$label : ${unsupported.message}"
    }
}

private suspend fun ContractRun.checkOptionalFeatures(controller: RemoteController) {
    val availability = controller as? DeclaresAvailability
    fun available(feature: ControlFeature) = availability?.isAvailable(feature) ?: true

    (controller as? SupportsMediaDetails)?.let { c ->
        attempt("SupportsMediaDetails.mediaDetails") { c.mediaDetails() }
    }
    (controller as? SupportsTracks)?.takeIf { available(ControlFeature.TRACKS) }?.let { c ->
        attempt("SupportsTracks.setAudioTrack") { c.setAudioTrack(0) }
        attempt("SupportsTracks.setSubtitle") { c.setSubtitle(null) }
        attempt("SupportsTracks.nextSubtitle") { c.nextSubtitle() }
        attempt("SupportsTracks.nextAudioTrack") { c.nextAudioTrack() }
    }
    (controller as? SupportsSeekStep)?.let { c ->
        attempt("SupportsSeekStep.seekBy") { c.seekBy(10_000) }
    }
    (controller as? SupportsSpeed)?.takeIf { available(ControlFeature.SPEED) }?.let { c ->
        attempt("SupportsSpeed.faster") { c.faster() }
        attempt("SupportsSpeed.slower") { c.slower() }
    }
    (controller as? SupportsSyncOffset)?.let { c ->
        attempt("SupportsSyncOffset.subtitleDelay") { c.subtitleDelay(later = true) }
        attempt("SupportsSyncOffset.audioDelay") { c.audioDelay(later = true) }
    }
    (controller as? SupportsPlayMode)?.takeIf { available(ControlFeature.PLAY_MODE) }?.let { c ->
        attempt("SupportsPlayMode.setRepeat") { c.setRepeat(RepeatMode.OFF) }
        attempt("SupportsPlayMode.setShuffle") { c.setShuffle(false) }
    }
    (controller as? SupportsChapters)?.takeIf { available(ControlFeature.CHAPTERS) }?.let { c ->
        attempt("SupportsChapters.nextChapter") { c.nextChapter() }
        attempt("SupportsChapters.previousChapter") { c.previousChapter() }
    }
    (controller as? SupportsFullscreen)?.let { c ->
        attempt("SupportsFullscreen.isFullscreen") { c.isFullscreen() }
        attempt("SupportsFullscreen.setFullscreen") { c.setFullscreen(false) }
    }
    (controller as? SupportsUiCommands)?.let { c ->
        c.uiCommands.forEach { command ->
            attempt("SupportsUiCommands.uiCommand($command)") { c.uiCommand(command) }
        }
    }
    (controller as? SupportsNotify)?.takeIf { available(ControlFeature.NOTIFY) }?.let { c ->
        attempt("SupportsNotify.showMessage") { c.showMessage("Kodifin", "Contrat") }
    }
    (controller as? SupportsLibraryMaintenance)?.let { c ->
        if (available(ControlFeature.SCAN_LIBRARY)) attempt("SupportsLibraryMaintenance.scanLibrary") { c.scanLibrary() }
        if (available(ControlFeature.CLEAN_LIBRARY)) attempt("SupportsLibraryMaintenance.cleanLibrary") { c.cleanLibrary() }
    }
    (controller as? SupportsLibrary)?.let { c ->
        attempt("SupportsLibrary.sections") { c.sections() }
        attempt("SupportsLibrary.browse") { c.browse(NEUTRAL_ID) }
        attempt("SupportsLibrary.play") { c.play(NEUTRAL_ID) }
        attempt("SupportsLibrary.enqueue") { c.enqueue(NEUTRAL_ID) }
        attempt("SupportsLibrary.enqueue(next)") { c.enqueue(NEUTRAL_ID, next = true) }
    }
    (controller as? SupportsSeries)?.let { c ->
        attempt("SupportsSeries.currentSeries") { c.currentSeries() }
    }
    (controller as? SupportsSearch)?.let { c ->
        attempt("SupportsSearch.search") { c.search("a") }
        c.searchKinds.forEach { kind ->
            attempt("SupportsSearch.search($kind)") { c.search("a", setOf(kind)) }
        }
    }
    (controller as? SupportsImages)?.let { c ->
        attempt("SupportsImages.image") { c.image(NEUTRAL_ID, 100) }
    }
    (controller as? SupportsItemInfo)?.let { c ->
        attempt("SupportsItemInfo.itemInfo") { c.itemInfo(NEUTRAL_ID) }
        attempt("SupportsItemInfo.nowPlayingInfo") { c.nowPlayingInfo() }
    }
    (controller as? SupportsQueue)?.let { c ->
        attempt("SupportsQueue.queue") { c.queue() }
        attempt("SupportsQueue.queuePosition") { c.queuePosition() }
        attempt("SupportsQueue.playQueueItem") { c.playQueueItem(0) }
        if (available(ControlFeature.QUEUE_EDIT)) {
            attempt("SupportsQueue.removeQueueItem") { c.removeQueueItem(0) }
            attempt("SupportsQueue.clearQueue") { c.clearQueue() }
        }
    }
    (controller as? SupportsTargets)?.let { c ->
        attempt("SupportsTargets.targets") { c.targets() }
        attempt("SupportsTargets.currentTargetId") { c.currentTargetId }
        attempt("SupportsTargets.selectTarget") { c.selectTarget(NEUTRAL_ID) }
    }
    (controller as? SupportsTransferOut)?.let { c ->
        attempt("SupportsTransferOut.currentMedia") { c.currentMedia() }
    }
    (controller as? SupportsTransferIn)?.let { c ->
        attempt("SupportsTransferIn.resume") {
            c.resume(TransferableMedia("http://127.0.0.1:1/video.mp4", "Vidéo", itemId = NEUTRAL_ID), NEUTRAL_ID)
        }
    }
    // En dernier : « Quitter l'application » peut fermer la session (Chromecast).
    (controller as? SupportsPower)?.let { c ->
        var actions: Set<PowerAction> = emptySet()
        attempt("SupportsPower.availablePowerActions") { actions = c.availablePowerActions() }
        actions.forEach { action ->
            attempt("SupportsPower.power($action)") { c.power(action) }
        }
    }
}

private const val NEUTRAL_ID = "1"
