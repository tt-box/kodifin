package io.github.ttbox.kodifin.ui.remote

import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.connection.DeviceOptions
import io.github.ttbox.kodifin.connection.NetworkCheck
import io.github.ttbox.kodifin.connection.NetworkGuard
import io.github.ttbox.kodifin.controller.ControllerFactory
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.SupportsTargets
import io.github.ttbox.kodifin.model.SupportsTransferIn
import io.github.ttbox.kodifin.model.TransferableMedia
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.SupportsTransferOut
import io.github.ttbox.kodifin.text.AppException
import io.github.ttbox.kodifin.text.UiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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
        openJob?.cancel()
        openJob = session.scope.launch {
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

    /** Chargement de la boîte (média en cours, destinations) lancé par [open]. */
    private var openJob: Job? = null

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

    /**
     * Ferme la boîte (et l'abandonne à une reconnexion) : chargement et recherche en cours sont
     * annulés, l'état est remis à zéro. Un transfert déjà lancé va à son terme, mais ne touche plus
     * à l'état si la télécommande pilote entre-temps un autre appareil (voir [transferTo]).
     */
    fun close() {
        openJob?.cancel()
        openJob = null
        scanJob?.cancel()
        scanJob = null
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
        // Lu sur le thread principal : le contrôleur est remplacé par la connexion, sur ce thread.
        val source = session.controller
        // Source retenue jusqu'à la fin du transfert : si la télécommande passe entre-temps à un
        // autre appareil, sa connexion reste ouverte pour que l'arrêt (stopHere) l'atteigne
        // vraiment, puis elle est fermée (voir RemoteSession.retain).
        source?.let(session::retain)
        session.update { it.copy(transfer = it.transfer.copy(busy = true)) }
        val job = session.scope.launch {
            try {
                val outcome = withContext(session.io) {
                    val result = if (sessionTarget?.session != null) {
                        // Autre client du même serveur : relancé par le serveur source lui-même.
                        val server = source as? SupportsTransferIn ?: throw AppException(RemoteSession.NOT_SUPPORTED)
                        server.resume(media, sessionTarget.session.id)
                        Outcome(sessionTarget.name, follow = null)
                    } else {
                        // Appareil enregistré (relu : secrets à jour), sinon lecteur trouvé sur le réseau.
                        val saved = deps.loadDevice(targetId)
                        val device = saved ?: listed?.device ?: return@withContext null
                        // Restriction réseau de la destination : rien ne lui est envoyé (ni adresse
                        // du média, ni identifiants) hors des réseaux autorisés. Mode strict : la
                        // destination n'est pas l'appareil affiché, un avertissement passerait inaperçu.
                        val check = NetworkGuard.check(DeviceOptions.networkPolicy(device), deps.network, strict = true)
                        if (check is NetworkCheck.Blocked) throw AppException(check.message)
                        val target = deps.createController(device)
                        try {
                            transferPlayback(media, target, transcode)
                        } finally {
                            if (device.kind != DeviceKind.CHROMECAST) closeQuietly(target)
                        }
                        val follow = when {
                            !stopHere -> null
                            saved != null -> device.id
                            ControllerFactory.needsSetup(device) -> null
                            ignoringFailure { deps.saveDevice(device) } -> device.id
                            else -> null
                        }
                        Outcome(device.name, follow)
                    }
                    if (stopHere && source != null && RemoteKey.STOP in source.supportedKeys) {
                        ignoringFailure { source.send(RemoteKey.STOP) }
                    }
                    if (stopHere && sessionTarget?.session != null && source is SupportsTargets) {
                        // La télécommande pilote ensuite le lecteur qui a repris la lecture.
                        ignoringFailure {
                            source.selectTarget(sessionTarget.session.id)
                            val targets = source.targets()
                            updateIfCurrent(source) { it.copy(targets = TargetsState(targets, source.currentTargetId)) }
                        }
                    }
                    result
                }
                // Une reconnexion au même appareil remplace le contrôleur sans changer de session :
                // seul un autre appareil piloté entre-temps fait ignorer le résultat.
                if (!stillSameDevice(source)) return@launch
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
                if (!stillSameDevice(source)) return@launch
                session.update { it.copy(transfer = it.transfer.copy(busy = false)) }
                session.message(session.errorMessage(e))
            }
        }
        // Toujours appelé, même pour un transfert annulé avant d'avoir démarré : pas de fuite.
        if (source != null) job.invokeOnCompletion { session.releaseRetained(source) }
    }

    /** La télécommande pilote encore l'appareil de [source] (contrôleur absent : reconnexion en cours). */
    private fun stillSameDevice(source: RemoteController?): Boolean {
        val current = session.controller ?: return true
        return source == null || current.device.id == source.device.id
    }

    /**
     * Met l'état à jour seulement si la télécommande pilote encore [source] : après une
     * reconnexion à un autre appareil, la session appartient à celui-ci.
     */
    private fun updateIfCurrent(source: RemoteController?, change: (RemoteUiState) -> RemoteUiState) {
        if (session.controller === source) session.update(change)
    }

    /** Télécommande de la destination ouverte (ou abandonnée) : la demande est consommée. */
    fun consumeFollow() = session.update { it.copy(transfer = it.transfer.copy(followDeviceId = null)) }

    /**
     * Referme la connexion de la destination sans bloquer le transfert : non annulable (la
     * connexion est libérée même si le transfert est abandonné) et bornée par
     * [DISCONNECT_TIMEOUT_MS] (un appareil qui ne répond plus ne laisse pas la boîte occupée).
     */
    private suspend fun closeQuietly(target: RemoteController) {
        withContext(NonCancellable) {
            withTimeoutOrNull(DISCONNECT_TIMEOUT_MS) {
                ignoringFailure { target.disconnect() }
            }
        }
    }

    /**
     * Étape facultative : un échec est ignoré (`false`), mais l'annulation est propagée
     * (contrairement à `runCatching`, qui l'avalerait).
     */
    private inline fun ignoringFailure(block: () -> Unit): Boolean = try {
        block()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    /** Destination atteinte : nom affiché et appareil dont ouvrir la télécommande. */
    private data class Outcome(val name: String, val follow: String?)

    companion object {
        /** Durée d'une recherche de lecteurs sur le réseau. */
        const val SCAN_DURATION_MS = 15_000L

        /** Délai au-delà duquel on abandonne la fermeture de la connexion à la destination. */
        const val DISCONNECT_TIMEOUT_MS = 5_000L
    }
}
