package io.github.ttbox.kodifin.remote

import io.github.ttbox.kodifin.connection.DeviceOptions
import io.github.ttbox.kodifin.connection.NetworkCheck
import io.github.ttbox.kodifin.connection.NetworkGuard
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.PersistsCredentials
import io.github.ttbox.kodifin.model.PlaybackState
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.UnsupportedActionException
import io.github.ttbox.kodifin.ui.remote.RemoteDependencies
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Connexion refusée par la restriction réseau de [device] (Wi-Fi seul, réseaux autorisés) : rien n'a été envoyé. */
class NetworkBlockedException(val device: Device, val check: NetworkCheck.Blocked) : Exception("réseau non autorisé pour ${device.name}")

/** Échec de la connexion à [device] (avant toute commande). */
class ConnectionFailedException(val device: Device, cause: Exception) : Exception(cause.message, cause)

/**
 * Connexion ponctuelle à un appareil enregistré, sans interface : ouverte le temps d'une commande
 * puis refermée (ou gardée quelques secondes pour les widgets, voir [ControllerPool]). Partagée
 * par l'assistant (AppFunctions) et les widgets.
 *
 * Applique les mêmes règles que la télécommande : restriction réseau de l'appareil vérifiée avant
 * tout envoi, jeton obtenu à la connexion enregistré, session Chromecast laissée ouverte.
 */
class OneShotRemote(
    private val deps: RemoteDependencies,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val stateTimeoutMs: Long = STATE_TIMEOUT_MS,
    /**
     * Portée et durée de maintien des connexions entre deux commandes (widgets) ; sans portée,
     * chaque connexion est refermée aussitôt (assistant).
     */
    keepAliveScope: CoroutineScope? = null,
    keepAliveMs: Long = KEEP_ALIVE_MS,
) {
    private val pool = keepAliveScope?.let { ControllerPool(it, keepAliveMs, ::release) }

    /** Version enregistrée de [device] (secrets et jetons compris), sinon [device] tel quel. */
    suspend fun stored(device: Device): Device = deps.loadDevice(device.id) ?: device

    /** Lève [NetworkBlockedException] si le réseau courant n'est pas autorisé pour [device]. */
    fun ensureNetworkAllowed(device: Device) {
        val check = NetworkGuard.check(DeviceOptions.networkPolicy(device), deps.network)
        if (check is NetworkCheck.Blocked) throw NetworkBlockedException(device, check)
    }

    /**
     * Connecte [device], exécute [block] puis libère la connexion. Les exceptions de [block] sont
     * propagées telles quelles ; la connexion échoue par [NetworkBlockedException] ou
     * [ConnectionFailedException].
     */
    suspend fun <T> use(device: Device, block: suspend (Device, RemoteController) -> T): T {
        val stored = stored(device)
        ensureNetworkAllowed(stored)
        return withContext(io) {
            val c = pool?.take(stored) ?: try {
                deps.createController(stored).also {
                    it.connect()
                    persistCredentials(stored, it)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw ConnectionFailedException(stored, e)
            }
            // Connexion rendue au pool après un succès ou un simple refus de commande ; refermée
            // après toute autre erreur (elle peut être rompue) ou une annulation.
            var keep = false
            try {
                block(stored, c).also { keep = pool != null }
            } catch (e: UnsupportedActionException) {
                keep = pool != null
                throw e
            } finally {
                if (keep) pool?.give(stored, c) else release(stored, c)
            }
        }
    }

    /**
     * Contrôleur de [device] créé sans connexion (le destinataire d'un transfert se connecte
     * lui-même), libéré après [block]. Restriction réseau vérifiée.
     */
    suspend fun <T> useUnconnected(device: Device, block: suspend (Device, RemoteController) -> T): T {
        val stored = stored(device)
        ensureNetworkAllowed(stored)
        val c = deps.createController(stored)
        try {
            return block(stored, c)
        } finally {
            release(stored, c)
        }
    }

    /** Premier état de lecture publié, ou `null` passé le délai ou en cas d'erreur. */
    suspend fun playbackState(c: RemoteController): PlaybackState? =
        runCatching { withTimeoutOrNull(stateTimeoutMs) { c.playbackState().first() } }.getOrNull()

    /** Referme les connexions maintenues (aucune sans portée de maintien). */
    suspend fun close() {
        pool?.clear()
    }

    /** Fermer une session Chromecast pourrait interrompre la lecture : elle reste ouverte. */
    private suspend fun release(device: Device, c: RemoteController) {
        if (device.kind == DeviceKind.CHROMECAST) return
        withTimeoutOrNull(DISCONNECT_TIMEOUT_MS) { runCatching { c.disconnect() } }
    }

    /** Jeton obtenu à la connexion (Jellyfin/Emby) : enregistré comme le fait la télécommande. */
    private suspend fun persistCredentials(device: Device, c: RemoteController) {
        if (c !is PersistsCredentials) return
        val extras = c.persistableExtras()
        if (extras == device.extras) return
        val changed = extras.filter { (key, value) -> device.extras[key] != value }
        runCatching { deps.mergeExtras(device, changed, device.extras.keys - extras.keys) }
    }

    companion object {
        const val STATE_TIMEOUT_MS = 3_000L
        const val DISCONNECT_TIMEOUT_MS = 5_000L
        const val KEEP_ALIVE_MS = 25_000L
    }
}
