package io.github.ttbox.kodifin.firetv

import dadb.Dadb
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.Setup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.Buffer
import okio.BufferedSource
import java.io.IOException
import java.io.InterruptedIOException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.UnknownHostException
import kotlin.coroutines.cancellation.CancellationException

internal data class ShellResult(val output: String, val exitCode: Int)

/** Abstraite pour tester la reconnexion sans appareil. */
internal interface AdbLink : AutoCloseable {
    fun shell(command: String): ShellResult
}

/**
 * Connexion ADB TCP via dadb ; la clé RSA, conservée par [AdbKeyStorage], est à autoriser sur le téléviseur
 * à la première connexion.
 * 
 * Appels réseau bloquants, sur [Dispatchers.IO] et bornés par des délais (sinon dadb attend indéfiniment
 * et le verrou n'est jamais rendu). [connector] reçoit `true` tant qu'aucune connexion n'a abouti : la
 * poignée de main peut attendre l'acceptation de la clé. Il enregistre son socket ([AdbOpening.closeOnAbort])
 * pour qu'une ouverture abandonnée soit interrompue. [clock] : millisecondes monotones (voir [IDLE_PROBE_MS]).
 */
class DadbShell internal constructor(
    private val label: String,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val connector: AdbOpening.(awaitKeyApproval: Boolean) -> AdbLink,
) : AdbShell {

    /** [timeoutMs] : réglage « Délai » ; [tls] : appairé par « Débogage sans fil » (port `adb-tls-connect`). */
    constructor(host: String, port: Int, keys: AdbKeyStorage, timeoutMs: Int = DEFAULT_TIMEOUT_MS, tls: Boolean = false) : this(
        "$host:$port",
        connector = if (tls) {
            { _ -> tlsLink(host, port, keys, timeoutMs) }
        } else {
            { awaitKeyApproval -> dadbLink(host, port, keys, timeoutMs, awaitKeyApproval) }
        },
    )

    private val lock = Mutex()

    /** Pour les erreurs « injoignable ». */
    private val host = label.substringBeforeLast(':')

    @Volatile
    private var connection: AdbLink? = null

    /** Définitif : plus aucune (re)connexion ni commande. */
    @Volatile
    private var closed = false

    /** Clé acceptée : inutile d'attendre l'utilisateur. */
    @Volatile
    private var keyApproved = false

    /** À interrompre si [close] passe pendant celle-ci. */
    @Volatile
    private var opening: AdbOpening? = null

    /** Selon [clock]. */
    private var lastUse = 0L

    /**
     * L'E/S de dadb est bloquante et ignore l'annulation : la commande tourne hors de la coroutine appelante,
     * rendue tout de suite à l'annulation ; fermer le lien débloque l'E/S au lieu d'attendre ses délais.
     */
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override suspend fun shell(command: String): String {
        val call = ShellCall(::dropLink)
        val work = worker.async { lock.withLock { execute(command, call) { isActive } } }
        return try {
            work.await()
        } catch (e: CancellationException) {
            // Appelant annulé : la commande non commencée est abandonnée, celle en cours est
            // interrompue en fermant son lien (elle échoue, la connexion sera rouverte).
            work.cancel()
            call.abandon()
            throw e
        }
    }

    private suspend fun execute(command: String, call: ShellCall, active: () -> Boolean): String {
        val result = try {
            run(command, call, active)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ShellFailure) {
            // Jamais rejouée : une fois envoyée, la commande a pu être exécutée même si la
            // réponse s'est perdue (`input text`, `am start` ne doivent pas l'être deux fois).
            // Les connexions mortes sont écartées AVANT l'envoi (voir [run]).
            dropConnection()
            throw toRemote(e)
        }
        if (result.exitCode != 0) {
            throw RemoteException(
                RemoteError.DeviceRefused(detail = result.output.trim().take(200), code = result.exitCode.toString()),
            )
        }
        return result.output
    }

    /**
     * Une connexion inactive depuis [IDLE_PROBE_MS] (veille, Wi-Fi coupé) est d'abord sondée par [PROBE_COMMAND] et
     * remplacée si morte, avant d'écrire [command] : elle n'est ainsi jamais rejouée. Appelant parti ([active] faux) :
     * [command] n'est pas écrite.
     */
    private suspend fun run(command: String, call: ShellCall, active: () -> Boolean): ShellResult {
        ensureOpen()
        try {
            connection?.let { kept ->
                call.attach(kept)
                if (clock() - lastUse >= IDLE_PROBE_MS && !probe(kept)) {
                    dropConnection()
                    ensureOpen()
                }
            }
            val link = connection ?: openLink()
            if (!active()) throw CancellationException("commande abandonnée par l'appelant")
            call.attach(link)
            return try {
                link.shell(command).also { lastUse = clock() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw ShellFailure(e, connecting = false)
            }
        } finally {
            // Avant de rendre le verrou : le lien passe ensuite à la commande suivante.
            call.detach()
        }
    }

    /** Tout échec déclare la connexion morte. */
    private fun probe(link: AdbLink): Boolean = try {
        link.shell(PROBE_COMMAND)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    /**
     * Le connecteur (bloquant, jusqu'à [KEY_APPROVAL_TIMEOUT_MS]) tourne hors de la coroutine qui tient le verrou :
     * annulation ou [close] rendent le verrou aussitôt et interrompent l'ouverture ([AdbOpening.abort]). Un lien
     * obtenu malgré tout est fermé dès sa remise, jamais fui.
     */
    private suspend fun openLink(): AdbLink {
        val pending = AdbOpening()
        opening = pending
        // [close] a pu passer avant l'enregistrement de l'ouverture : il ne l'a pas vue.
        if (closed) pending.abort(RemoteException(RemoteError.Interrupted(host)))
        val awaitKeyApproval = !keyApproved
        if (!pending.aborted) worker.launch { connect(pending, awaitKeyApproval) }
        val link = try {
            pending.result.await()
        } catch (e: CancellationException) {
            pending.abort(e)
            throw e
        } finally {
            if (opening === pending) opening = null
        }
        // Ne peut échouer que si [close] a abandonné l'ouverture entre-temps (le lien est alors fermé).
        if (!pending.claim()) throw RemoteException(RemoteError.Interrupted(host))
        lastUse = clock()
        connection = link
        // [close] a pu passer pendant la connexion : il n'a pas vu ce lien, on le ferme ici.
        if (closed) {
            dropConnection()
            ensureOpen()
        }
        return link
    }

    /** Sur un fil d'E/S ; remet le lien ou l'échec. */
    private fun connect(pending: AdbOpening, awaitKeyApproval: Boolean) {
        val link = try {
            connector(pending, awaitKeyApproval)
        } catch (e: Exception) {
            // Délai dépassé à l'ouverture : la clé a pu être révoquée, on laissera à nouveau
            // le temps de l'accepter sur le téléviseur à la prochaine tentative.
            if (e is InterruptedIOException && !pending.aborted) keyApproved = false
            pending.fail(ShellFailure(e, connecting = true))
            return
        } catch (e: Throwable) {
            // Erreur grave : remise quand même, sinon l'appelant attendrait sous le verrou indéfiniment.
            pending.fail(e)
            throw e
        }
        // Même abandonnée, une ouverture aboutie prouve que la clé est acceptée.
        keyApproved = true
        pending.deliver(link)
    }

    private fun ensureOpen() {
        if (closed) throw RemoteException(RemoteError.Interrupted(host))
    }

    private fun dropConnection() {
        val current = synchronized(this) { connection.also { connection = null } }
        runCatching { current?.close() }
    }

    /** Depuis un autre fil ; oublié s'il est encore la connexion conservée. */
    private fun dropLink(link: AdbLink) {
        synchronized(this) { if (connection === link) connection = null }
        runCatching { link.close() }
    }

    /**
     * Seuls un port fermé ou un refus de l'appareil (clé non acceptée, débogage désactivé) demandent un réglage sur le téléviseur.
     */
    private fun toRemote(failure: ShellFailure): RemoteException {
        val cause = failure.cause
        if (cause is RemoteException) return cause
        if (closed) return RemoteException(RemoteError.Interrupted(host), cause)
        val reason = when {
            cause is InterruptedIOException -> RemoteError.Timeout
            cause is UnknownHostException || cause is NoRouteToHostException || cause is PortUnreachableException ->
                RemoteError.Unreachable(host)
            failure.connecting -> RemoteError.SetupRequired(Setup.ADB_DEBUGGING)
            else -> RemoteError.Interrupted(host)
        }
        return RemoteException(reason, cause)
    }

    /**
     * Sans attendre le verrou : fermer le socket débloque une commande en cours. Définitif : les commandes
     * suivantes échouent au lieu de rouvrir une connexion qui ne serait jamais fermée. Exécuté même si
     * l'appelant est annulé, sinon la connexion resterait ouverte.
     */
    override suspend fun close() = withContext(NonCancellable + Dispatchers.IO) {
        closed = true
        opening?.abort(RemoteException(RemoteError.Interrupted(host)))
        dropConnection()
    }

    private class ShellFailure(override val cause: Exception, val connecting: Boolean) : Exception(cause)

    companion object {
        /** `"true"` : connexion TLS (appairé par « Débogage sans fil »). */
        const val EXTRA_TLS = "adbTls"

        /** GUID annoncé à l'appairage (information). */
        const val EXTRA_GUID = "adbGuid"

        const val DEFAULT_TIMEOUT_MS = 5_000

        /**
         * Poignée de main en ADB classique à la première connexion : l'utilisateur doit accepter la clé avant que
         * le téléviseur ne réponde. Ensuite, [MIN_READ_TIMEOUT_MS] s'applique.
         */
        internal const val KEY_APPROVAL_TIMEOUT_MS = 30_000

        /** Une commande (`am start`…) peut prendre quelques secondes. */
        internal const val MIN_READ_TIMEOUT_MS = 10_000

        /** Au-delà, une connexion conservée est sondée avant d'envoyer une commande. */
        internal const val IDLE_PROBE_MS = 10_000L

        /** Sans effet sur l'appareil. */
        internal const val PROBE_COMMAND = "true"

        /** [AdbTimeouts.handshake] quand la clé peut être à accepter, [AdbTimeouts.read] pour tout le reste. */
        internal fun timeouts(timeoutMs: Int, tls: Boolean): AdbTimeouts {
            val connect = timeoutMs.coerceAtLeast(1)
            val read = maxOf(connect, MIN_READ_TIMEOUT_MS)
            // Appareil appairé (TLS) : la clé est déjà autorisée, aucune confirmation à attendre.
            val handshake = if (tls) read else maxOf(connect, KEY_APPROVAL_TIMEOUT_MS)
            return AdbTimeouts(connect, handshake, read)
        }

        /** Le socket est enregistré sur l'ouverture pour pouvoir l'interrompre. */
        private fun AdbOpening.dadbLink(host: String, port: Int, storage: AdbKeyStorage, timeoutMs: Int, awaitKeyApproval: Boolean): AdbLink {
            val t = timeouts(timeoutMs, tls = false)
            val handshake = if (awaitKeyApproval) t.handshake else t.read
            val keys = AdbKeys.load(storage)
            return DadbLink(AdbClassicConnection.open(host, port, keys, t.connect, handshake, t.read) { closeOnAbort(it) }, host)
        }

        private fun AdbOpening.tlsLink(host: String, port: Int, storage: AdbKeyStorage, timeoutMs: Int): AdbLink {
            val t = timeouts(timeoutMs, tls = true)
            val identity = AdbIdentity.load(storage)
            return DadbLink(AdbTlsConnection.open(host, port, identity, t.connect, t.read) { closeOnAbort(it) }, host)
        }
    }
}

/**
 * `Dadb.shell` ouvre toujours `shell,v2,raw:`, que refusent les appareils sans `shell_v2` (Fire OS 5,
 * Android 5.1) : ceux-ci passent par le protocole `shell:` d'origine, sans code de sortie, que
 * [LEGACY_EXIT_MARKER] fait écrire à la suite de la sortie.
 *
 * Sortie lue ici, bornée à [MAX_OUTPUT_BYTES] : `Dadb.shell` l'accumule sans limite.
 */
internal class DadbLink(private val dadb: Dadb, private val host: String) : AdbLink {
    override fun shell(command: String): ShellResult =
        if (dadb.supportsFeature(SHELL_V2)) {
            dadb.open("shell,v2,raw:$command").use { readShellV2(it.source) }
        } else {
            val raw = dadb.open("shell:$command; echo $LEGACY_EXIT_MARKER$?").use {
                if (it.source.request(MAX_OUTPUT_BYTES + 1)) throw tooLarge()
                it.source.readUtf8()
            }
            parseLegacyShell(raw)
        }

    /** Trames d'AOSP `shell_protocol.h` : type (1 octet), taille (32 bits petit-boutiste), données. */
    private fun readShellV2(source: BufferedSource): ShellResult {
        val output = Buffer()
        val errors = Buffer()
        while (true) {
            val type = source.readByte().toInt()
            val length = source.readIntLe().toLong()
            if (length < 0) throw IOException("Trame shell invalide")
            if (output.size + errors.size + length > MAX_OUTPUT_BYTES) throw tooLarge()
            when (type) {
                STDOUT -> source.readFully(output, length)
                STDERR -> source.readFully(errors, length)
                EXIT -> {
                    if (length != 1L) throw IOException("Trame shell invalide")
                    return ShellResult(output.readUtf8() + errors.readUtf8(), source.readByte().toInt() and 0xFF)
                }
                else -> throw IOException("Trame shell inattendue (type $type)")
            }
        }
    }

    private fun tooLarge() = RemoteException(RemoteError.ResponseTooLarge(host, MAX_OUTPUT_BYTES))

    override fun close() = dadb.close()

    companion object {
        const val SHELL_V2 = "shell_v2"
        const val LEGACY_EXIT_MARKER = "__kodifin_exit="

        /** Très au-delà de la sortie des commandes envoyées (`input`, `am start`, `getprop`). */
        const val MAX_OUTPUT_BYTES = 1024L * 1024

        private const val STDOUT = 1
        private const val STDERR = 2
        private const val EXIT = 3

        /** Sans marqueur (sortie tronquée), la commande est réputée réussie : on ne peut rien en dire de plus. */
        fun parseLegacyShell(raw: String): ShellResult {
            val at = raw.lastIndexOf(LEGACY_EXIT_MARKER)
            if (at < 0) return ShellResult(raw, 0)
            // Pseudo-terminal des anciens adbd : fins de ligne en \r\n.
            val code = raw.substring(at + LEGACY_EXIT_MARKER.length).trim().toIntOrNull() ?: 0
            return ShellResult(raw.substring(0, at).removeSuffix("\n").removeSuffix("\r"), code)
        }
    }
}

/**
 * Interruptible depuis un autre fil : [abort] ferme les ressources de [closeOnAbort] (le socket), ce qui
 * débloque la connexion en cours. Le lien d'une ouverture abandonnée avant [claim] est fermé, jamais fui.
 */
internal class AdbOpening {
    val result = CompletableDeferred<AdbLink>()

    private val resources = mutableListOf<AutoCloseable>()
    private var link: AdbLink? = null
    private var claimed = false

    @Volatile
    var aborted = false
        private set

    /** La ferme tout de suite si l'ouverture est déjà abandonnée. */
    fun closeOnAbort(resource: AutoCloseable) {
        val now = synchronized(this) {
            if (!aborted) resources += resource
            aborted
        }
        if (now) runCatching { resource.close() }
    }

    /** Fermé aussitôt si l'ouverture a été abandonnée entre-temps. */
    fun deliver(opened: AdbLink) {
        val accepted = synchronized(this) {
            if (!aborted) {
                link = opened
                resources.clear()
                result.complete(opened)
            }
            !aborted
        }
        if (!accepted) runCatching { opened.close() }
    }

    /** Ignoré si déjà abandonnée. */
    fun fail(cause: Throwable) {
        result.completeExceptionally(cause)
    }

    /** Faux si l'ouverture a été abandonnée avant. */
    fun claim(): Boolean = synchronized(this) {
        if (!aborted) claimed = true
        claimed
    }

    /** Ferme les ressources enregistrées et le lien remis non réclamé. Sans effet après [claim]. */
    fun abort(cause: Throwable) {
        val toClose = synchronized(this) {
            if (aborted || claimed) return
            aborted = true
            result.completeExceptionally(cause)
            (resources + listOfNotNull(link)).also { resources.clear() }
        }
        toClose.forEach { runCatching { it.close() } }
    }
}

/**
 * [abandon] et [detach] partagent un moniteur : un appelant parti après sa commande ne peut pas fermer
 * le lien que la commande suivante vient de reprendre.
 */
internal class ShellCall(private val drop: (AdbLink) -> Unit) {
    private var link: AdbLink? = null
    private var abandoned = false

    /** Refusé si l'appelant est déjà parti. */
    @Synchronized
    fun attach(used: AdbLink) {
        if (abandoned) throw CancellationException("commande abandonnée par l'appelant")
        link = used
    }

    @Synchronized
    fun detach() {
        link = null
    }

    @Synchronized
    fun abandon() {
        abandoned = true
        link?.let(drop)
        link = null
    }
}

/** En ms : ouverture TCP, poignée de main, lecture une fois connecté. */
internal data class AdbTimeouts(val connect: Int, val handshake: Int, val read: Int)
