package io.github.ttbox.kodifin.ui.remote

import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.controller.ControllerFactory
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.SupportsTargets
import io.github.ttbox.kodifin.model.SupportsTransferIn
import io.github.ttbox.kodifin.model.TransferableMedia
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.SupportsTransferOut
import io.github.ttbox.kodifin.text.AppException
import io.github.ttbox.kodifin.text.UiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Fichiers du téléphone servis sur le réseau local et « Transférer la lecture vers… » :
 * reprise du média en cours sur un autre appareil enregistré.
 */
class TransferFeature internal constructor(
    private val session: RemoteSession,
    private val deps: RemoteDependencies,
    private val deviceId: String,
) {
    /** Sert le document [uri] sur le réseau local et le fait lire par l'appareil. */
    fun sendLocalFile(uri: String) {
        val share = deps.localShare ?: return session.message(UiText.Res(R.string.remote_share_unavailable))
        session.run { c ->
            val file = share.share(uri)
            session.update { it.copy(sharing = true) }
            c.playUrl(file.url, file.title)
            val target = session.value.device?.name
            session.message(
                if (target != null) UiText.Res(R.string.remote_file_sent_to, file.title, target)
                else UiText.Res(R.string.remote_file_sent, file.title),
            )
        }
    }

    fun stopSharing() {
        deps.localShare?.stop()
        session.update { it.copy(sharing = false) }
        session.message(UiText.Res(R.string.remote_share_stopped))
    }

    /** Ouvre « Transférer la lecture vers… » : média en cours et destinations possibles. */
    fun open() {
        val c = session.connectedAs<SupportsTransferOut>() ?: return session.message(RemoteSession.NOT_SUPPORTED)
        session.update { it.copy(transfer = TransferState(open = true, loading = true)) }
        session.scope.launch {
            // Un seul message : l'erreur de lecture du média, ou « aucun média » s'il n'y en a pas.
            var failed = false
            val media = try {
                withContext(session.io) { c.currentMedia() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed = true
                session.message(session.errorMessage(e))
                null
            }
            val devices = if (media == null) emptyList() else session.load { deps.allDevices() }.orEmpty()
            if (media == null && !failed) session.message(UiText.Res(R.string.remote_transfer_no_media))
            val sessions = if (media != null) otherSessions(c, media, devices) else emptyList()
            session.update {
                it.copy(
                    transfer = TransferState(open = media != null, media = media, targets = sessions + transferTargets(devices, deviceId)),
                )
            }
        }
    }

    /**
     * Autres clients du même serveur (Jellyfin/Emby) capables de reprendre [media] par son
     * identifiant. Liste facultative : un échec de lecture des sessions la laisse vide, sans message.
     */
    private suspend fun otherSessions(c: SupportsTransferOut, media: TransferableMedia, saved: List<Device>): List<TransferTarget> {
        val source = session.value.device ?: return emptyList()
        if (media.itemId == null || c !is SupportsTransferIn || c !is SupportsTargets) return emptyList()
        val sessions = try {
            withContext(session.io) { c.targets() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return emptyList()
        }
        return sessionTargets(source, sessions, c.currentTargetId, saved)
    }

    private var scanJob: Job? = null

    /**
     * « Rechercher sur le réseau » : découverte (comme l'accueil) pendant [SCAN_DURATION_MS] au
     * plus, les lecteurs trouvés s'ajoutant aux destinations tant que la boîte est ouverte.
     */
    fun scan() {
        val t = session.value.transfer
        if (!t.open || t.scanning) return
        session.update { it.copy(transfer = it.transfer.copy(scanning = true)) }
        scanJob = session.scope.launch {
            try {
                withTimeoutOrNull(SCAN_DURATION_MS) {
                    deps.discover().flowOn(session.io).collect { found ->
                        session.update { s ->
                            val current = s.transfer
                            if (!current.open) s
                            else s.copy(transfer = current.copy(discovered = discoveredTargets(found, current.targets, deviceId, s.device)))
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Découverte en échec : les lecteurs déjà trouvés restent proposés.
            } finally {
                session.update { s -> if (s.transfer.open) s.copy(transfer = s.transfer.copy(scanning = false, scanned = true)) else s }
            }
        }
    }

    fun close() {
        scanJob?.cancel()
        session.update { it.copy(transfer = TransferState()) }
    }

    /**
     * Reprend le média sur [targetId] (à la même position), puis l'arrête ici si [stopHere].
     * La connexion à la cible est refermée ensuite, sauf pour un Chromecast : fermer sa session
     * pourrait interrompre la lecture qui vient d'y démarrer.
     *
     * Lecture arrêtée ici ([stopHere]) : la télécommande suit le transfert. Autre lecteur du même
     * serveur : il devient la cible pilotée ; autre appareil : [TransferState.followDeviceId]
     * demande d'ouvrir sa télécommande (un lecteur trouvé sur le réseau est alors enregistré,
     * s'il ne demande aucun réglage).
     */
    fun transferTo(targetId: String, transcode: Boolean, stopHere: Boolean) {
        val media = session.value.transfer.media ?: return
        val listed = session.value.transfer.all.firstOrNull { it.key == targetId }
        val sessionTarget = listed?.takeIf { it.session != null }
        session.update { it.copy(transfer = it.transfer.copy(busy = true)) }
        session.scope.launch {
            try {
                val outcome = withContext(session.io) {
                    val source = session.controller
                    val result = if (sessionTarget?.session != null) {
                        // Autre client du même serveur : relancé par le serveur source lui-même.
                        val server = source as? SupportsTransferIn ?: throw AppException(RemoteSession.NOT_SUPPORTED)
                        server.resume(media, sessionTarget.session.id)
                        Outcome(sessionTarget.name, follow = null)
                    } else {
                        // Appareil enregistré (relu : secrets à jour), sinon lecteur trouvé sur le réseau.
                        val saved = deps.loadDevice(targetId)
                        val device = saved ?: listed?.device ?: return@withContext null
                        val target = deps.createController(device)
                        try {
                            transferPlayback(media, target, transcode)
                        } finally {
                            if (device.kind != DeviceKind.CHROMECAST) runCatching { target.disconnect() }
                        }
                        val follow = when {
                            !stopHere -> null
                            saved != null -> device.id
                            ControllerFactory.needsSetup(device) -> null
                            else -> runCatching { deps.saveDevice(device) }.map { device.id }.getOrNull()
                        }
                        Outcome(device.name, follow)
                    }
                    if (stopHere && source != null && RemoteKey.STOP in source.supportedKeys) {
                        runCatching { source.send(RemoteKey.STOP) }
                    }
                    if (stopHere && sessionTarget?.session != null && source is SupportsTargets) {
                        // La télécommande pilote désormais le lecteur qui a repris la lecture.
                        runCatching {
                            source.selectTarget(sessionTarget.session.id)
                            val targets = source.targets()
                            session.update { it.copy(targets = TargetsState(targets, source.currentTargetId)) }
                        }
                    }
                    result
                }
                if (outcome == null) {
                    session.update { it.copy(transfer = it.transfer.copy(busy = false)) }
                    session.message(UiText.Res(R.string.remote_device_not_found))
                    return@launch
                }
                scanJob?.cancel()
                session.update { it.copy(transfer = TransferState(followDeviceId = outcome.follow)) }
                session.message(UiText.Res(R.string.remote_transfer_done, outcome.name))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                session.update { it.copy(transfer = it.transfer.copy(busy = false)) }
                session.message(session.errorMessage(e))
            }
        }
    }

    /** Télécommande de la destination ouverte (ou abandonnée) : la demande est consommée. */
    fun consumeFollow() = session.update { it.copy(transfer = it.transfer.copy(followDeviceId = null)) }

    /** Destination atteinte : nom affiché et appareil dont ouvrir la télécommande. */
    private data class Outcome(val name: String, val follow: String?)

    companion object {
        /** Durée d'une recherche de lecteurs sur le réseau. */
        const val SCAN_DURATION_MS = 15_000L
    }
}
