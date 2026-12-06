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
    /** Horloge de l'échéance des connexions maintenues (voir [ControllerPool]). */
    keepAliveClock: () -> Long = SystemClock::elapsedRealtime,
) {
    private val pool = keepAliveScope?.let { ControllerPool(it, keepAliveMs, keepAliveClock, ::release) }

    /** Version enregistrée de [device] (secrets et jetons compris), sinon [device] tel quel. */
    suspend fun stored(device: Device): Device = deps.loadDevice(device.id) ?: device

    /**
     * Lève [NetworkBlockedException] si le réseau courant n'est pas autorisé pour [device].
     * Mode strict : sans interface (assistant, widgets), personne ne verrait un avertissement, donc
     * une restriction impossible à vérifier (SSID illisible, état réseau inconnu) bloque.
     */
    fun ensureNetworkAllowed(device: Device) {
        val check = NetworkGuard.check(DeviceOptions.networkPolicy(device), deps.network, strict = true)
        if (check is NetworkCheck.Blocked) throw NetworkBlockedException(device, check)
    }

    /**
     * Connecte [device], exécute [block] puis libère la connexion. Les exceptions de [block] sont
     * propagées telles quelles ; la connexion échoue par [NetworkBlockedException] ou
     * [ConnectionFailedException].
     *
     * Connexion reprise du pool (widgets) : rien ne garantit qu'elle soit encore valide (appareil
     * mis en veille ou redémarré entre deux appuis). Règle de rejeu : si [block] échoue sur une
     * connexion REPRISE, cette connexion est refermée et [block] n'est rejoué (UNE fois, sur une
     * connexion neuve) que si ce rejeu est sans risque : [idempotent] (simple lecture de l'état),
     * ou échec dont on sait qu'il précède tout envoi ([sentNothing] : appareil injoignable). Un
     * délai dépassé ou une réponse reçue ne prouvent pas que la commande n'a pas été appliquée
     * (lecture/pause rejouée annulerait la bascule, volume rejoué doublerait le pas) : l'erreur est
     * alors propagée. Une connexion neuve qui échoue n'est jamais rejouée.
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
     * Crée et connecte un contrôleur pour [stored], jeton obtenu enregistré. Rend le contrôleur et
     * l'appareil tel qu'enregistré après la connexion (extras obtenus fusionnés). En
     * cas d'échec ou d'annulation après la création, le contrôleur est libéré avant de relancer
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
     * Exécute [block] sur [c] (avec [device], l'appareil enregistré) puis rend la connexion au pool,
     * sous [pooled] (appareil après fusion des extras obtenus à la connexion), après un succès ou un
     * simple refus de commande ; la referme après toute autre erreur (elle peut être rompue) ou une annulation. La
     * libération a lieu hors annulation : une coroutine annulée referme quand même sa connexion.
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
        try {
            withTimeoutOrNull(stateTimeoutMs) { c.playbackState().first() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }

    /** Referme les connexions maintenues (aucune sans portée de maintien). */
    suspend fun close() {
        pool?.clear()
    }

    /**
     * Referme [c], même depuis une coroutine annulée (sinon rien ne serait fermé), en
     * [DISCONNECT_TIMEOUT_MS] au plus. Fermer une session Chromecast pourrait interrompre la
     * lecture : elle reste ouverte.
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
     * Jeton obtenu à la connexion (Jellyfin/Emby) : enregistré comme le fait la télécommande. Rend
     * [device] tel qu'enregistré (extras fusionnés), pour que le pool reconnaisse
     * l'appareil relu au prochain appui ; [device] inchangé si l'enregistrement a échoué.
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
         * Vrai si [e] signale à coup sûr que rien n'a atteint l'appareil (hôte injoignable : aucune
         * connexion établie). Un délai dépassé ou une coupure ([RemoteError.Interrupted]) peuvent
         * survenir après l'envoi : ils ne sont pas retenus.
         */
        internal fun sentNothing(e: Throwable): Boolean =
            e is RemoteException && e.reason is RemoteError.Unreachable

        const val STATE_TIMEOUT_MS = 3_000L
        const val DISCONNECT_TIMEOUT_MS = 5_000L
        const val KEEP_ALIVE_MS = 25_000L
    }
}
