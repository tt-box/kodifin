package io.github.ttbox.kodifin.widget

import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.remote.ConnectionFailedException
import io.github.ttbox.kodifin.remote.NetworkBlockedException
import io.github.ttbox.kodifin.remote.OneShotRemote
import io.github.ttbox.kodifin.ui.remote.RemoteDependencies
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Redessine un widget après un changement de son contenu (implémentation Glance : [GlanceWidgetUpdater]). */
fun interface WidgetUpdater {
    suspend fun update(widgetId: Int)
}

/**
 * Logique des widgets, sans Android : chaque appui ouvre une connexion ponctuelle
 * ([OneShotRemote] : restriction réseau, jetons, Chromecast laissé ouvert), envoie la commande,
 * relit l'état puis enregistre le nouveau contenu. Aucune interrogation périodique.
 */
class WidgetCommands(
    private val store: WidgetStore,
    private val deps: RemoteDependencies,
    private val remote: OneShotRemote,
    private val updater: WidgetUpdater,
    /** Délai laissé à l'appareil pour appliquer une commande avant de relire son état. */
    private val settleMs: Long = SETTLE_MS,
) {
    /** Les appuis rapides s'exécutent dans l'ordre, sans connexions concurrentes. */
    private val lock = Mutex()

    /** Associe [widgetId] à l'appareil [deviceId] et affiche l'attente ; [refresh] lit ensuite l'état. */
    suspend fun bind(widgetId: Int, deviceId: String) {
        store.bind(widgetId, deviceId)
        val device = deps.loadDevice(deviceId)
        publish(
            widgetId,
            device?.let { WidgetUiModel.placeholder(it, WidgetStatus.LOADING) }
                ?: WidgetUiModel(deviceId = deviceId, status = WidgetStatus.DEVICE_MISSING),
        )
    }

    suspend fun refresh(widgetId: Int) = act(widgetId, WidgetAction.REFRESH)

    suspend fun act(widgetId: Int, action: WidgetAction) = lock.withLock {
        val deviceId = store.deviceFor(widgetId) ?: return@withLock publish(widgetId, WidgetUiModel())
        val previous = store.model(widgetId)
        val device = deps.loadDevice(deviceId)
            ?: return@withLock publish(widgetId, WidgetUiModel(deviceId = deviceId, status = WidgetStatus.DEVICE_MISSING))
        val model = try {
            remote.use(device) { stored, c ->
                if (action != WidgetAction.REFRESH) {
                    perform(action, c)
                    if (settleMs > 0) delay(settleMs)
                }
                WidgetUiModel.of(stored, c, remote.playbackState(c))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: NetworkBlockedException) {
            WidgetUiModel.placeholder(device, WidgetStatus.NETWORK_BLOCKED, previous)
        } catch (_: ConnectionFailedException) {
            WidgetUiModel.placeholder(device, WidgetStatus.OFFLINE, previous)
        } catch (_: Exception) {
            WidgetUiModel.placeholder(device, WidgetStatus.ERROR, previous)
        }
        publish(widgetId, model)
    }

    /**
     * Contenu d'un widget sans état de lecture (raccourci, pavé directionnel) : nom de l'appareil
     * et réveil, sans connexion.
     */
    suspend fun describe(widgetId: Int) = lock.withLock {
        val device = deviceOf(widgetId) ?: return@withLock
        val previous = store.model(widgetId)?.takeIf { it.deviceId == device.id }
        val status = previous?.status?.takeIf { it != WidgetStatus.LOADING && it != WidgetStatus.WAKE_SENT } ?: WidgetStatus.READY
        publish(widgetId, WidgetUiModel.placeholder(device, status, previous))
    }

    /** Envoie le signal de réveil de l'appareil (hors réseaux autorisés : rien n'est envoyé). */
    suspend fun wake(widgetId: Int) = lock.withLock {
        val device = deviceOf(widgetId) ?: return@withLock
        val previous = store.model(widgetId)
        val status = try {
            val stored = remote.stored(device)
            remote.ensureNetworkAllowed(stored)
            deps.wake(stored)
            WidgetStatus.WAKE_SENT
        } catch (e: CancellationException) {
            throw e
        } catch (_: NetworkBlockedException) {
            WidgetStatus.NETWORK_BLOCKED
        } catch (_: Exception) {
            WidgetStatus.ERROR
        }
        publish(widgetId, WidgetUiModel.placeholder(device, status, previous))
    }

    /**
     * Touche du pavé directionnel : connexion gardée quelques secondes entre deux appuis, widget
     * redessiné seulement si son contenu change (état, capacités).
     */
    suspend fun key(widgetId: Int, key: RemoteKey) = lock.withLock {
        val device = deviceOf(widgetId) ?: return@withLock
        val previous = store.model(widgetId)
        val model = try {
            remote.use(device) { stored, c ->
                c.send(key)
                WidgetUiModel.of(stored, c, null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: NetworkBlockedException) {
            WidgetUiModel.placeholder(device, WidgetStatus.NETWORK_BLOCKED, previous)
        } catch (_: ConnectionFailedException) {
            WidgetUiModel.placeholder(device, WidgetStatus.OFFLINE, previous)
        } catch (_: Exception) {
            WidgetUiModel.placeholder(device, WidgetStatus.ERROR, previous)
        }
        if (model != previous) publish(widgetId, model)
    }

    /** Appareil du widget ; à défaut, publie « non configuré » ou « appareil supprimé ». */
    private suspend fun deviceOf(widgetId: Int): Device? {
        val deviceId = store.deviceFor(widgetId) ?: run {
            publish(widgetId, WidgetUiModel())
            return null
        }
        return deps.loadDevice(deviceId) ?: run {
            publish(widgetId, WidgetUiModel(deviceId = deviceId, status = WidgetStatus.DEVICE_MISSING))
            null
        }
    }

    /** Widgets supprimés de l'écran d'accueil. */
    suspend fun forget(widgetIds: Collection<Int>) = store.forget(widgetIds)

    private suspend fun perform(action: WidgetAction, c: RemoteController) {
        when (action) {
            WidgetAction.REFRESH -> Unit
            WidgetAction.PLAY_PAUSE -> c.send(RemoteKey.PLAY_PAUSE)
            WidgetAction.NEXT -> c.send(RemoteKey.NEXT)
            WidgetAction.PREVIOUS -> c.send(RemoteKey.PREVIOUS)
            WidgetAction.VOLUME_UP, WidgetAction.VOLUME_DOWN -> {
                val up = action == WidgetAction.VOLUME_UP
                val key = if (up) RemoteKey.VOLUME_UP else RemoteKey.VOLUME_DOWN
                if (key in c.supportedKeys) {
                    c.send(key)
                } else {
                    // Pas de touche volume (UPnP…) : pas de 5 % à partir du volume connu.
                    val current = remote.playbackState(c)?.volumePercent
                    if (Capability.VOLUME in c.capabilities && current != null) {
                        c.setVolume((current + if (up) VOLUME_STEP else -VOLUME_STEP).coerceIn(0, 100))
                    } else {
                        c.send(key) // non pris en charge : UnsupportedActionException
                    }
                }
            }
        }
    }

    private suspend fun publish(widgetId: Int, model: WidgetUiModel) {
        store.save(widgetId, model)
        updater.update(widgetId)
    }

    companion object {
        const val SETTLE_MS = 600L
        const val VOLUME_STEP = 5
    }
}
