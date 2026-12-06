package io.github.ttbox.kodifin.kodi

import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.UdpDestination
import io.github.ttbox.kodifin.model.UdpOptions
import io.github.ttbox.kodifin.model.UdpSocket
import io.github.ttbox.kodifin.model.UdpSocketFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.PortUnreachableException
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random

/**
 * Au premier envoi : socket et HELO ; puis PING toutes les [pingIntervalMs] (Kodi oublie un client muet au bout
 * d'une minute) ; [close] envoie BYE. Rien n'est acquitté.
 * 
 * [ConnectedUdpSocketFactory] connecte le socket : un port fermé remonte une erreur ICMP, recueillie par une
 * écoute de [probeTimeoutMs] après HELO ou à tout envoi ; le client devient alors définitivement
 * indisponible ([isUnavailable]) et l'appelant bascule sur JSON-RPC.
 */
class KodiEventServer(
    host: String,
    private val port: Int = DEFAULT_PORT,
    private val sockets: UdpSocketFactory = ConnectedUdpSocketFactory(),
    private val deviceName: String = "Kodifin",
    private val pingIntervalMs: Long = PING_INTERVAL_MS,
    private val uid: Int = Random.nextInt(),
    private val context: CoroutineContext = Dispatchers.IO,
    private val probeTimeoutMs: Int = PROBE_TIMEOUT_MS,
) : AutoCloseable {

    /** Adresse littérale sans crochets IPv6. */
    private val destination = UdpDestination(host.removePrefix("[").removeSuffix("]"), port)
    private val lock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + context)

    /** Aussi vidé par [close] hors [lock], d'où la référence atomique. */
    private val socket = AtomicReference<UdpSocket?>(null)

    @Volatile private var pinger: Job? = null

    @Volatile private var closed = false

    @Volatile private var unavailable = false

    /** Port fermé : inutile d'insister pendant cette session. */
    val isUnavailable: Boolean get() = unavailable

    /** Si ce n'est pas déjà fait. */
    suspend fun start() {
        lock.withLock { ensureStarted() }
    }

    /** `KB` clavier, `R1` télécommande… */
    suspend fun sendButton(name: String, map: String = MAP_KEYBOARD, flags: Int = KodiEventPacket.ButtonFlags.TAP) {
        send { KodiEventPacket.buttonByName(uid, map, name, flags) }
    }

    private suspend fun send(packet: () -> ByteArray) {
        lock.withLock {
            val s = ensureStarted()
            transmit(s, packet())
        }
    }

    private fun unreachable(cause: Throwable? = null) = RemoteException(RemoteError.Unreachable(destination.host), cause)

    private fun interrupted() = RemoteException(RemoteError.Interrupted(destination.host))

    /** Appelé sous [lock]. */
    private suspend fun ensureStarted(): UdpSocket {
        if (closed) throw interrupted()
        if (unavailable) throw unreachable()
        socket.get()?.let { return it }
        val opened = withContext(context) {
            try {
                sockets.open(UdpOptions())
            } catch (e: IOException) {
                throw unreachable(e)
            }
        }
        socket.set(opened)
        // close() concurrent : soit il a vu ce socket (et le ferme), soit on le voit fermé ici.
        if (closed) {
            socket.getAndSet(null)?.let { runCatching { it.close() } }
            throw interrupted()
        }
        try {
            transmit(opened, KodiEventPacket.helo(uid, deviceName))
            pinger = scope.launch {
                while (isActive) {
                    delay(pingIntervalMs)
                    lock.withLock {
                        // Un PING perdu n'est pas fatal : le prochain envoi rouvrira au besoin.
                        socket.get()?.let { s -> runCatching { transmit(s, KodiEventPacket.ping(uid)) } }
                    }
                }
            }
            probe(opened)
        } catch (e: Throwable) {
            // Annulation comprise : un socket conservé sans HELO ni PING perdrait les touches sans erreur.
            if (socket.get() === opened) reset()
            throw e
        }
        return opened
    }

    /**
     * Sous [lock]. Un port fermé donne [PortUnreachableException] ; le silence (normal) ou toute autre erreur n'est pas concluant.
     */
    private suspend fun probe(s: UdpSocket) {
        if (probeTimeoutMs <= 0) return
        try {
            withContext(context) { s.receive(probeTimeoutMs) }
        } catch (e: PortUnreachableException) {
            markUnavailable()
            throw unreachable(e)
        } catch (_: IOException) {
        }
    }

    /**
     * Sous [lock]. Un échec ferme le socket (HELO refait au prochain envoi) et lève [RemoteException] pour le repli JSON-RPC.
     */
    private suspend fun transmit(s: UdpSocket, data: ByteArray) {
        try {
            withContext(context) { s.send(data, destination) }
        } catch (e: PortUnreachableException) {
            markUnavailable()
            throw unreachable(e)
        } catch (e: IOException) {
            reset()
            throw unreachable(e)
        } catch (e: SecurityException) {
            reset()
            throw unreachable(e)
        }
    }

    private fun markUnavailable() {
        unavailable = true
        reset()
    }

    private fun reset() {
        pinger?.cancel()
        pinger = null
        socket.getAndSet(null)?.let { runCatching { it.close() } }
    }

    /** Au mieux ; l'instance n'est plus utilisable ensuite. */
    suspend fun stop() {
        lock.withLock {
            if (closed) return
            closed = true
            pinger?.cancel()
            pinger = null
            socket.getAndSet(null)?.let { s -> withContext(NonCancellable + context) { sayByeAndClose(s) } }
        }
        scope.cancel()
    }

    /**
     * Appelable depuis n'importe quel thread : BYE part sur [context] (adresse déjà résolue), puis le socket est fermé.
     */
    override fun close() {
        if (closed) return
        closed = true
        scope.cancel()
        pinger = null
        val s = socket.getAndSet(null) ?: return
        CoroutineScope(context + NonCancellable).launch { sayByeAndClose(s) }
    }

    private fun sayByeAndClose(s: UdpSocket) {
        try {
            runCatching { s.send(KodiEventPacket.bye(uid), destination) }
        } finally {
            runCatching { s.close() }
        }
    }

    companion object {
        const val DEFAULT_PORT = 9777
        const val PING_INTERVAL_MS = 45_000L

        /** Recueille un éventuel refus ICMP (port fermé). */
        const val PROBE_TIMEOUT_MS = 300

        const val MAP_KEYBOARD = "KB"

        /** Valeur `true`. */
        const val EXTRA_ENABLED = "kodi_eventserver"
        const val EXTRA_PORT = "kodi_eventserver_port"

        /** [DEFAULT_PORT] s'il est absent ou invalide. */
        fun port(device: Device): Int =
            device.extras[EXTRA_PORT]?.trim()?.toIntOrNull()?.takeIf { it in 1..65_535 } ?: DEFAULT_PORT

        fun isEnabled(device: Device): Boolean = device.extras[EXTRA_ENABLED]?.trim().equals("true", ignoreCase = true)

        /** `null` si l'option n'est pas activée. */
        fun fromDevice(device: Device, sockets: UdpSocketFactory = ConnectedUdpSocketFactory()): KodiEventServer? =
            if (isEnabled(device)) KodiEventServer(device.host, port(device), sockets) else null
    }
}
