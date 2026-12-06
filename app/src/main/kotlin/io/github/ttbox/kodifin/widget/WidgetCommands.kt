package io.github.ttbox.kodifin.widget

import io.github.ttbox.kodifin.connection.DeviceOptions
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.remote.ConnectionFailedException
import io.github.ttbox.kodifin.remote.NetworkBlockedException
import io.github.ttbox.kodifin.remote.OneShotRemote
import io.github.ttbox.kodifin.ui.remote.RemoteDependencies
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

fun interface WidgetUpdater {
    suspend fun update(widgetId: Int)

    /**
     * Rendu programmé sans réveil de l'appareil : l'état « périmé » ([WidgetUiModel.isStale]) n'est
     * évalué qu'au rendu. Remplace le rendu déjà programmé pour ce widget.
     */
    fun scheduleRender(widgetId: Int, atMillis: Long) = Unit
}

/**
 * Chaque appui ouvre une connexion ponctuelle ([OneShotRemote]), envoie la commande, relit l'état et
 * l'enregistre ; aucune interrogation périodique. Commandes bornées par [commandTimeoutMs] et
 * sérialisées par widget, sans bloquer les autres widgets.
 */
class WidgetCommands(
    private val store: WidgetStore,
    private val deps: RemoteDependencies,
    private val remote: OneShotRemote,
    private val updater: WidgetUpdater,
    /** Délai avant de relire l'état, le temps que l'appareil applique la commande. */
    private val settleMs: Long = SETTLE_MS,
    private val commandTimeoutMs: Long = COMMAND_TIMEOUT_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Un verrou par widget : appuis rapides dans l'ordre, sans faire attendre les autres widgets. */
    private val locks = ConcurrentHashMap<Int, Mutex>()

    private val pendingKeys = ConcurrentHashMap<Int, AtomicInteger>()

    private suspend fun <T> locked(widgetId: Int, block: suspend () -> T): T =
        locks.computeIfAbsent(widgetId) { Mutex() }.withLock { block() }

    suspend fun bind(widgetId: Int, deviceId: String) = locked(widgetId) { doBind(widgetId, deviceId) }

    /** Sans laisser d'autre commande s'intercaler entre l'association et la lecture. */
    suspend fun configure(widgetId: Int, deviceId: String, readState: Boolean) = locked(widgetId) {
        doBind(widgetId, deviceId)
        if (readState) doAct(widgetId, WidgetAction.REFRESH) else doDescribe(widgetId)
    }

    suspend fun refresh(widgetId: Int) = act(widgetId, WidgetAction.REFRESH)

    suspend fun act(widgetId: Int, action: WidgetAction) = locked(widgetId) { doAct(widgetId, action) }

    /**
     * Sans connexion. Une erreur passée n'est pas conservée (seuls « non configuré » et « appareil
     * supprimé » restent affichés, par [deviceOf]).
     */
    suspend fun describe(widgetId: Int) = locked(widgetId) { doDescribe(widgetId) }

    /** Hors réseaux autorisés : rien n'est envoyé. */
    suspend fun wake(widgetId: Int) = locked(widgetId) {
        val device = deviceOf(widgetId) ?: return@locked
        val previous = store.model(widgetId)
        val status = try {
            withTimeoutOrNull(commandTimeoutMs) {
                val stored = remote.stored(device)
                remote.ensureNetworkAllowed(stored)
                deps.wake(stored)
                WidgetStatus.WAKE_SENT
            } ?: WidgetStatus.ERROR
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
     * Connexion gardée quelques secondes entre deux appuis. Au-delà de [MAX_PENDING_KEYS] appuis en
     * attente (appareil lent ou injoignable), les suivants sont abandonnés plutôt qu'empilés.
     */
    suspend fun key(widgetId: Int, key: RemoteKey) {
        val pending = pendingKeys.computeIfAbsent(widgetId) { AtomicInteger() }
        if (pending.incrementAndGet() > MAX_PENDING_KEYS) {
            pending.decrementAndGet()
            return
        }
        try {
            locked(widgetId) { doKey(widgetId, key) }
        } finally {
            pending.decrementAndGet()
        }
    }

    /** Sans connexion ; un widget n'est redessiné que si son contenu change. */
    suspend fun syncDevices(devices: List<Device>) {
        val byId = devices.associateBy { it.id }
        store.bindings().forEach { (widgetId, deviceId) ->
            locked(widgetId) {
                val previous = store.model(widgetId)
                val model = synced(previous, deviceId, byId[deviceId])
                if (model != previous) publish(widgetId, model)
            }
        }
    }

    /**
     * Seuls renommage, suppression et réveil comptent. `null` (fichier illisible) est ignoré : un échec
     * de lecture ne fait pas passer les widgets pour « appareil supprimé ».
     */
    fun followDevices(devices: Flow<List<Device>?>, scope: CoroutineScope): Job = scope.launch {
        devices
            .filterNotNull()
            .distinctUntilChanged { old, new -> old.map(::syncKey) == new.map(::syncKey) }
            .collect { list ->
                try {
                    syncDevices(list)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Lecture du fichier des widgets impossible : on réessaiera au prochain changement.
                }
            }
    }

    /** Sous le verrou de chaque widget : une commande en cours se termine avant l'oubli, et celles qui suivent ne publient plus rien. */
    suspend fun forget(widgetIds: Collection<Int>) {
        widgetIds.forEach { id ->
            locked(id) { store.forget(listOf(id)) }
            locks.remove(id)
            pendingKeys.remove(id)
        }
    }

    private suspend fun doBind(widgetId: Int, deviceId: String) {
        store.bind(widgetId, deviceId)
        val device = deps.loadDevice(deviceId)
        publish(
            widgetId,
            device?.let { WidgetUiModel.placeholder(it, WidgetStatus.LOADING) }
                ?: WidgetUiModel(deviceId = deviceId, status = WidgetStatus.DEVICE_MISSING),
        )
    }

    private suspend fun doAct(widgetId: Int, action: WidgetAction) {
        val deviceId = store.deviceFor(widgetId) ?: return publish(widgetId, WidgetUiModel())
        val previous = store.model(widgetId)
        val device = deps.loadDevice(deviceId)
            ?: return publish(widgetId, WidgetUiModel(deviceId = deviceId, status = WidgetStatus.DEVICE_MISSING))
        val model = connected(device, previous) {
            // Simple relecture de l'état : rejouable sans risque sur une connexion neuve.
            remote.use(device, idempotent = action == WidgetAction.REFRESH) { stored, c ->
                if (action != WidgetAction.REFRESH) {
                    perform(action, c)
                    if (settleMs > 0) delay(settleMs)
                }
                WidgetUiModel.of(stored, c, remote.playbackState(c), now = clock())
            }
        }
        publish(widgetId, model)
    }

    private suspend fun doDescribe(widgetId: Int) {
        val device = deviceOf(widgetId) ?: return
        val previous = store.model(widgetId)?.takeIf { it.deviceId == device.id }
        publish(widgetId, WidgetUiModel.placeholder(device, WidgetStatus.READY, previous))
    }

    private suspend fun doKey(widgetId: Int, key: RemoteKey) {
        val device = deviceOf(widgetId) ?: return
        val previous = store.model(widgetId)
        val model = connected(device, previous) {
            remote.use(device) { stored, c ->
                c.send(key)
                WidgetUiModel.of(stored, c, null)
            }
        }
        if (model != previous) publish(widgetId, model)
    }

    private suspend fun connected(device: Device, previous: WidgetUiModel?, block: suspend () -> WidgetUiModel): WidgetUiModel =
        try {
            withTimeoutOrNull(commandTimeoutMs) { block() }
                ?: WidgetUiModel.placeholder(device, WidgetStatus.OFFLINE, previous)
        } catch (e: CancellationException) {
            throw e
        } catch (_: NetworkBlockedException) {
            WidgetUiModel.placeholder(device, WidgetStatus.NETWORK_BLOCKED, previous)
        } catch (_: ConnectionFailedException) {
            WidgetUiModel.placeholder(device, WidgetStatus.OFFLINE, previous)
        } catch (_: Exception) {
            WidgetUiModel.placeholder(device, WidgetStatus.ERROR, previous)
        }

    /** À défaut, publie « non configuré » ou « appareil supprimé ». */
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

    /** Seulement pour un widget associé : un widget oublié ne doit laisser ni contenu orphelin ni rendu programmé. */
    private suspend fun publish(widgetId: Int, model: WidgetUiModel) {
        if (store.deviceFor(widgetId) == null) return
        store.save(widgetId, model)
        updater.update(widgetId)
        // État de lecture horodaté : nouveau rendu à son échéance, pour remplacer lecture/pause
        // (icône peut-être fausse) par « Actualiser ».
        val updatedAt = model.updatedAt
        if (model.controllable && updatedAt != null) {
            updater.scheduleRender(widgetId, updatedAt + WidgetUiModel.STALE_AFTER_MS + STALE_RENDER_MARGIN_MS)
        }
    }

    companion object {
        const val SETTLE_MS = 600L

        /** [WidgetUiModel.isStale] est strict. */
        const val STALE_RENDER_MARGIN_MS = 1_000L
        const val VOLUME_STEP = 5

        const val COMMAND_TIMEOUT_MS = 15_000L

        /** Attente du verrou comprise : le système garde le processus actif jusque-là, bien en deçà de sa limite. */
        const val ACTION_BUDGET_MS = 25_000L

        const val MAX_PENDING_KEYS = 2

        private fun syncKey(d: Device) = Triple(d.id, d.name, DeviceOptions.wakeTarget(d) != null)

        /**
         * Les états transitoires ou devenus faux (attente, réveil envoyé, supprimé, non configuré) reviennent
         * à « prêt » ; titres et horodatage conservés.
         */
        internal fun synced(previous: WidgetUiModel?, deviceId: String, device: Device?): WidgetUiModel = when {
            device == null -> WidgetUiModel(deviceId = deviceId, deviceName = previous?.deviceName.orEmpty(), status = WidgetStatus.DEVICE_MISSING)
            previous == null || previous.deviceId != device.id -> WidgetUiModel.placeholder(device, WidgetStatus.READY)
            else -> previous.copy(
                deviceName = device.name,
                canWake = DeviceOptions.wakeTarget(device) != null,
                status = when (previous.status) {
                    WidgetStatus.LOADING, WidgetStatus.WAKE_SENT, WidgetStatus.DEVICE_MISSING, WidgetStatus.NOT_CONFIGURED -> WidgetStatus.READY
                    else -> previous.status
                },
            )
        }
    }
}
