package io.github.ttbox.kodifin.remote

import android.os.SystemClock
import io.github.ttbox.kodifin.connection.DeviceOptions
import io.github.ttbox.kodifin.connection.NetworkCheck
import io.github.ttbox.kodifin.connection.NetworkGuard
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.PersistsCredentials
import io.github.ttbox.kodifin.model.PlaybackState
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.UnsupportedActionException
import io.github.ttbox.kodifin.ui.remote.RemoteDependencies
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Rien n'a été envoyé. */
class NetworkBlockedException(val device: Device, val check: NetworkCheck.Blocked) : Exception("réseau non autorisé pour ${device.name}")

class ConnectionFailedException(val device: Device, cause: Exception) : Exception(cause.message, cause)

/**
 * Connexion ponctuelle sans interface (assistant, widgets), avec les règles de la télécommande :
 * restriction réseau vérifiée avant tout envoi, jeton obtenu enregistré, session Chromecast laissée ouverte.
 */
class OneShotRemote(
    private val deps: RemoteDependencies,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val stateTimeoutMs: Long = STATE_TIMEOUT_MS,
    /** Maintien des connexions entre deux commandes (widgets) ; sans portée, fermeture immédiate (assistant). */
    keepAliveScope: CoroutineScope? = null,
    keepAliveMs: Long = KEEP_ALIVE_MS,
    keepAliveClock: () -> Long = SystemClock::elapsedRealtime,
) {
    private val pool = keepAliveScope?.let { ControllerPool(it, keepAliveMs, keepAliveClock, ::release) }

    suspend fun stored(device: Device): Device = deps.loadDevice(device.id) ?: device

    /**
     * Mode strict : sans interface, personne ne verrait un avertissement, donc une restriction impossible
     * à vérifier (SSID illisible, état réseau inconnu) bloque.
     */
    fun ensureNetworkAllowed(device: Device) {
        val check = NetworkGuard.check(DeviceOptions.networkPolicy(device), deps.network, strict = true)
        if (check is NetworkCheck.Blocked) throw NetworkBlockedException(device, check)
    }

    /**
     * Une connexion REPRISE du pool peut être morte (veille, redémarrage). Si [block] y échoue, elle est
     * refermée et [block] n'est rejoué qu'UNE fois, sur une connexion neuve, si c'est sans risque :
     * [idempotent] ou [sentNothing]. Un délai dépassé ne prouve pas que la commande n'a pas été appliquée
     * (lecture/pause rejouée annulerait la bascule, volume rejoué doublerait le pas).
     */
    suspend fun <T> use(
        device: Device,
        idempotent: Boolean = false,
        block: suspend (Device, RemoteController) -> T,
    ): T {
        val stored = stored(device)
        ensureNetworkAllowed(stored)
        return withContext(io) {
            val reused = pool?.take(stored)
            if (reused != null) {
                try {
                    return@withContext runOn(stored, stored, reused, block)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: UnsupportedActionException) {
                    throw e
                } catch (e: Exception) {
                    // Commande peut-être appliquée : jamais rejouée (connexion déjà refermée par runOn).
                    if (!idempotent && !sentNothing(e)) throw e
                    // Connexion reprise rompue avant tout envoi : un essai sur une connexion neuve.
                    val (fresh, connected) = try {
                        connectNew(stored)
                    } catch (failed: ConnectionFailedException) {
                        failed.addSuppressed(e)
                        throw failed
                    }
                    return@withContext runOn(stored, connected, fresh, block)
                }
            }
            val (fresh, connected) = connectNew(stored)
            runOn(stored, connected, fresh, block)
        }
    }

    /**
     * En cas d'échec ou d'annulation après la création, le contrôleur est libéré avant de relancer
     * (sinon : WebSocket Kodi qui se reconnecte indéfiniment, session ADB laissée ouverte).
     */
    private suspend fun connectNew(stored: Device): Pair<RemoteController, Device> {
        val c = try {
            deps.createController(stored)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ConnectionFailedException(stored, e)
        }
        try {
            c.connect()
            return c to persistCredentials(stored, c)
        } catch (e: Throwable) {
            release(stored, c)
            if (e is Exception && e !is CancellationException) throw ConnectionFailedException(stored, e)
            throw e
        }
    }

    /**
     * Rend la connexion au pool (sous [pooled]) après un succès ou un simple refus de commande ; la referme
     * après toute autre erreur ou annulation. Libération hors annulation : une coroutine annulée referme quand même.
     */
    private suspend fun <T> runOn(
        device: Device,
        pooled: Device,
        c: RemoteController,
        block: suspend (Device, RemoteController) -> T,
    ): T {
        var keep = false
        try {
            return block(device, c).also { keep = pool != null }
        } catch (e: UnsupportedActionException) {
            keep = pool != null
            throw e
        } finally {
            withContext(NonCancellable) {
                if (keep && pool != null) pool.give(pooled, c) else release(device, c)
            }
        }
    }

    /** Sans connexion : le destinataire d'un transfert se connecte lui-même. Restriction réseau vérifiée. */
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

    /** `null` passé le délai ou en cas d'erreur. */
    suspend fun playbackState(c: RemoteController): PlaybackState? =
        try {
            withTimeoutOrNull(stateTimeoutMs) { c.playbackState().first() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }

    suspend fun close() {
        pool?.clear()
    }

    /**
     * Même depuis une coroutine annulée, en [DISCONNECT_TIMEOUT_MS] au plus. Une session Chromecast reste
     * ouverte : la fermer pourrait interrompre la lecture.
     */
    private suspend fun release(device: Device, c: RemoteController) {
        if (device.kind == DeviceKind.CHROMECAST) return
        withContext(NonCancellable) {
            withTimeoutOrNull(DISCONNECT_TIMEOUT_MS) {
                try {
                    c.disconnect()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Connexion déjà rompue : rien de plus à fermer.
                }
            }
        }
    }

    /**
     * Rend [device] tel qu'enregistré, pour que le pool reconnaisse l'appareil relu au prochain appui ;
     * inchangé si l'enregistrement a échoué.
     */
    private suspend fun persistCredentials(device: Device, c: RemoteController): Device {
        if (c !is PersistsCredentials) return device
        val extras = c.persistableExtras()
        if (extras == device.extras) return device
        val changed = extras.filter { (key, value) -> device.extras[key] != value }
        val removed = device.extras.keys - extras.keys
        return try {
            deps.mergeExtras(device, changed, removed)
            device.copy(extras = device.extras - removed + changed)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            device
        }
    }

    companion object {
        /**
         * Seul l'hôte injoignable prouve que rien n'a atteint l'appareil ; un délai dépassé ou une coupure
         * ([RemoteError.Interrupted]) peuvent survenir après l'envoi.
         */
        internal fun sentNothing(e: Throwable): Boolean =
            e is RemoteException && e.reason is RemoteError.Unreachable

        const val STATE_TIMEOUT_MS = 3_000L
        const val DISCONNECT_TIMEOUT_MS = 5_000L
        const val KEEP_ALIVE_MS = 25_000L
    }
}
