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

/** Redessine un widget après un changement de son contenu (implémentation Glance : [GlanceWidgetUpdater]). */
fun interface WidgetUpdater {
    suspend fun update(widgetId: Int)

    /**
     * Redessine [widgetId] vers l'instant [atMillis] (horloge murale), sans le réveil de l'appareil :
     * l'état « périmé » ([WidgetUiModel.isStale]) n'est évalué qu'au rendu, rien d'autre ne le
     * relancerait. Remplace le rendu déjà programmé pour ce widget. Sans effet par défaut.
     */
    fun scheduleRender(widgetId: Int, atMillis: Long) = Unit
}

/**
 * Logique des widgets, sans Android : chaque appui ouvre une connexion ponctuelle
 * ([OneShotRemote] : restriction réseau, jetons, Chromecast laissé ouvert), envoie la commande,
 * relit l'état puis enregistre le nouveau contenu. Aucune interrogation périodique.
 *
 * Chaque commande est bornée par [commandTimeoutMs] (au-delà : « Injoignable ») et les commandes
 * d'un même widget s'exécutent l'une après l'autre, sans bloquer les autres widgets.
 */
class WidgetCommands(
    private val store: WidgetStore,
    private val deps: RemoteDependencies,
    private val remote: OneShotRemote,
    private val updater: WidgetUpdater,
    /** Délai laissé à l'appareil pour appliquer une commande avant de relire son état. */
    private val settleMs: Long = SETTLE_MS,
    /** Durée maximale d'une commande (connexion, envoi, relecture de l'état). */
    private val commandTimeoutMs: Long = COMMAND_TIMEOUT_MS,
    /** Horloge (ms depuis l'époque) : horodatage de l'état lu, pour signaler un état périmé. */
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Un verrou par widget : les appuis rapides d'un widget restent dans l'ordre, les autres widgets ne les attendent pas. */
    private val locks = ConcurrentHashMap<Int, Mutex>()

    /** Touches du pavé en cours ou en attente, par widget ([MAX_PENDING_KEYS] au plus). */
    private val pendingKeys = ConcurrentHashMap<Int, AtomicInteger>()

    private suspend fun <T> locked(widgetId: Int, block: suspend () -> T): T =
        locks.computeIfAbsent(widgetId) { Mutex() }.withLock { block() }

    /** Associe [widgetId] à l'appareil [deviceId] et affiche l'attente ; [refresh] lit ensuite l'état. */
    suspend fun bind(widgetId: Int, deviceId: String) = locked(widgetId) { doBind(widgetId, deviceId) }

    /**
     * Configuration d'un widget (choix de l'appareil) : association puis, sans laisser d'autre
     * commande s'intercaler, lecture de l'état ([readState]) ou simple description.
     */
    suspend fun configure(widgetId: Int, deviceId: String, readState: Boolean) = locked(widgetId) {
        doBind(widgetId, deviceId)
        if (readState) doAct(widgetId, WidgetAction.REFRESH) else doDescribe(widgetId)
    }

    suspend fun refresh(widgetId: Int) = act(widgetId, WidgetAction.REFRESH)

    suspend fun act(widgetId: Int, action: WidgetAction) = locked(widgetId) { doAct(widgetId, action) }

    /**
     * Contenu d'un widget sans état de lecture (raccourci, pavé directionnel) : nom de l'appareil
     * et réveil, sans connexion. Une erreur passée n'est pas conservée (seuls « non configuré » et
     * « appareil supprimé » restent affichés, par [deviceOf]).
     */
    suspend fun describe(widgetId: Int) = locked(widgetId) { doDescribe(widgetId) }

    /** Envoie le signal de réveil de l'appareil (hors réseaux autorisés : rien n'est envoyé). */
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
     * Touche du pavé directionnel : connexion gardée quelques secondes entre deux appuis, widget
     * redessiné seulement si son contenu change (état, capacités). Au-delà de [MAX_PENDING_KEYS]
     * appuis en cours ou en attente sur ce widget (appareil lent ou injoignable), les suivants sont
     * abandonnés plutôt qu'empilés.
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

    /**
     * Répercute sur les widgets les appareils enregistrés [devices] (renommage, suppression,
     * réveil configuré), sans connexion ; un widget n'est redessiné que si son contenu change.
     */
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
     * Suit les appareils enregistrés et met les widgets à jour à chaque renommage, suppression ou
     * changement du réveil (les autres modifications sont ignorées). `null` : fichier des appareils
     * illisible, ignoré (une lecture en échec ne fait pas passer les widgets pour « appareil supprimé »).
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

    /**
     * Widgets supprimés de l'écran d'accueil. Sous le verrou de chaque widget : une commande en
     * cours se termine avant l'oubli, et celles qui suivent ne publient plus rien ([publish]).
     */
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

    /** Exécute [block] dans le délai imparti ; échec ou dépassement traduits en état du widget. */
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

    /**
     * Enregistre et affiche [model], seulement pour un widget associé : un widget oublié ne doit
     * laisser ni contenu orphelin ni rendu programmé. Sans association, le widget affiche déjà
     * « non configuré ».
     */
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

        /** Marge après l'échéance de l'état ([WidgetUiModel.isStale] est strict). */
        const val STALE_RENDER_MARGIN_MS = 1_000L
        const val VOLUME_STEP = 5

        /** Durée maximale d'une commande de widget (connexion comprise). */
        const val COMMAND_TIMEOUT_MS = 15_000L

        /**
         * Durée maximale d'un appui traité dans le récepteur du widget (attente du verrou
         * comprise) : le système garde le processus actif jusque-là, bien en deçà de sa limite.
         */
        const val ACTION_BUDGET_MS = 25_000L

        /** Touches du pavé en cours ou en attente par widget ; au-delà, les appuis sont abandonnés. */
        const val MAX_PENDING_KEYS = 2

        /** Ce qui, d'un appareil, est affiché par les widgets (nom, réveil). */
        private fun syncKey(d: Device) = Triple(d.id, d.name, DeviceOptions.wakeTarget(d) != null)

        /**
         * Contenu d'un widget après une modification des appareils enregistrés : « appareil
         * supprimé » si [device] a disparu, sinon nom et réveil à jour. Les états transitoires ou
         * devenus faux (attente, réveil envoyé, supprimé, non configuré) reviennent à « prêt » ;
         * les titres et l'horodatage sont conservés.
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
