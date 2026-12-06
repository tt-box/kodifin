package io.github.ttbox.kodifin.firetv

import dadb.AdbKeyPair
import dadb.Dadb
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.Setup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException

internal data class ShellResult(val output: String, val exitCode: Int)

/** Connexion ADB ouverte ; abstraite pour tester la logique de reconnexion sans appareil. */
internal interface AdbLink : AutoCloseable {
    fun shell(command: String): ShellResult
}

/**
 * Connexion ADB TCP avec la bibliothèque dadb. La paire de clés RSA est générée une
 * fois dans le répertoire de clés (stockage privé de l'application) ; le téléviseur
 * demande à l'utilisateur d'autoriser cette clé à la première connexion.
 *
 * Les appels réseau sont bloquants : ils s'exécutent sur [Dispatchers.IO] et sont bornés
 * par des délais (sans eux, dadb attend indéfiniment et le verrou n'est jamais rendu).
 *
 * [connector] reçoit `true` tant qu'aucune connexion n'a abouti (ou après un délai dépassé à
 * l'ouverture) : la poignée de main peut alors attendre l'acceptation de la clé sur le téléviseur.
 * [clock] (millisecondes monotones) date la dernière commande, pour sonder une connexion restée
 * inactive (voir [IDLE_PROBE_MS]). Le connecteur s'exécute sur une [AdbOpening] : il y enregistre
 * son socket ([AdbOpening.closeOnAbort]) pour qu'une ouverture abandonnée (appelant annulé, [close])
 * soit interrompue au lieu d'attendre la fin de la poignée de main.
 */
class DadbShell internal constructor(
    private val label: String,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val connector: AdbOpening.(awaitKeyApproval: Boolean) -> AdbLink,
) : AdbShell {

    /**
     * [timeoutMs] : délai de connexion de l'appareil (réglage « Délai » du formulaire).
     * [tls] : appareil appairé par « Débogage sans fil » (port `adb-tls-connect`), sinon ADB classique.
     */
    constructor(host: String, port: Int, keyDir: File, timeoutMs: Int = DEFAULT_TIMEOUT_MS, tls: Boolean = false) : this(
        "$host:$port",
        connector = if (tls) {
            { _ -> tlsLink(host, port, keyDir, timeoutMs) }
        } else {
            { awaitKeyApproval -> dadbLink(host, port, keyDir, timeoutMs, awaitKeyApproval) }
        },
    )

    private val lock = Mutex()

    /** Hôte seul (sans le port), pour les erreurs « injoignable ». */
    private val host = label.substringBeforeLast(':')

    @Volatile
    private var connection: AdbLink? = null

    /** Posé par [close] : plus aucune (re)connexion ni commande n'est permise ensuite. */
    @Volatile
    private var closed = false

    /** Vrai dès qu'une connexion a abouti : la clé est acceptée, inutile d'attendre l'utilisateur. */
    @Volatile
    private var keyApproved = false

    /** Ouverture en cours (sous le verrou), à interrompre si [close] passe pendant celle-ci. */
    @Volatile
    private var opening: AdbOpening? = null

    /** Instant ([clock]) de la dernière commande réussie sur la connexion conservée. */
    private var lastUse = 0L

    /**
     * Portée des commandes : l'E/S de dadb est bloquante et ignore l'annulation coopérative. La
     * commande s'exécute donc hors de la coroutine appelante, qui peut être rendue tout de suite à
     * l'annulation (délai d'un widget…) ; la connexion utilisée est alors fermée, ce qui débloque
     * l'E/S en cours au lieu d'attendre ses délais (lecture, poignée de main).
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
            // Sortie de la commande : texte de l'appareil, affiché tel quel.
            throw RemoteException(
                RemoteError.DeviceRefused(detail = result.output.trim().take(200), code = result.exitCode.toString()),
            )
        }
        return result.output
    }

    /**
     * Exécute [command] ; les échecs sont rangés par phase (connexion ou commande). Une connexion
     * conservée mais inactive depuis [IDLE_PROBE_MS] (téléviseur passé en veille, Wi-Fi coupé)
     * est d'abord sondée par une commande sans effet ([PROBE_COMMAND]) : si elle est morte, elle
     * est remplacée avant que [command] ne soit écrite, ce qui permet de ne jamais rejouer celle-ci.
     * Appelant parti entre-temps ([active] faux, après une connexion longue) : [command] n'est pas
     * écrite du tout.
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

    /** Vrai si la connexion [link] répond encore ; tout échec la déclare morte. */
    private fun probe(link: AdbLink): Boolean = try {
        link.shell(PROBE_COMMAND)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    /**
     * Ouvre une connexion. Le connecteur (bloquant, jusqu'à [KEY_APPROVAL_TIMEOUT_MS] le temps
     * d'accepter la clé sur le téléviseur) tourne hors de la coroutine qui tient le verrou, laquelle
     * ne fait que l'attendre : si l'appelant est annulé ou si [close] passe, l'attente cesse tout de
     * suite, le verrou est rendu et l'ouverture est interrompue ([AdbOpening.abort] ferme son socket).
     * Une commande suivante n'attend donc jamais une ouverture abandonnée ; si celle-ci aboutit
     * malgré tout, son lien est fermé dès sa remise (jamais conservé ni fui).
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

    /** Exécute le connecteur pour [pending] (fil d'E/S) et lui remet le lien ou l'échec. */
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

    /** Ferme [link] (depuis un autre fil) ; oublié s'il est encore la connexion conservée. */
    private fun dropLink(link: AdbLink) {
        synchronized(this) { if (connection === link) connection = null }
        runCatching { link.close() }
    }

    /**
     * Traduit un échec : délai dépassé ou appareil injoignable ne sont pas des refus ;
     * seul un port fermé ou une connexion refusée par l'appareil (clé non acceptée,
     * débogage désactivé) demande un réglage sur le téléviseur.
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
     * Ferme sans attendre le verrou : fermer le socket débloque une commande en cours
     * au lieu d'attendre l'expiration de son délai. Définitif : les commandes suivantes
     * échouent au lieu de rouvrir une connexion qui ne serait jamais fermée.
     */
    override suspend fun close() = withContext(Dispatchers.IO) {
        closed = true
        // Ouverture en cours : son socket est fermé et la commande qui l'attend échoue tout de suite.
        opening?.abort(RemoteException(RemoteError.Interrupted(host)))
        dropConnection()
    }

    /** Échec d'une phase : [connecting] vrai si la connexion n'a pas pu s'ouvrir. */
    private class ShellFailure(override val cause: Exception, val connecting: Boolean) : Exception(cause)

    companion object {
        /** Extra d'appareil : `"true"` si appairé par « Débogage sans fil » (connexion TLS). */
        const val EXTRA_TLS = "adbTls"

        /** Extra d'appareil : GUID annoncé par le téléviseur à l'appairage (information). */
        const val EXTRA_GUID = "adbGuid"

        /** Délai par défaut si l'appareil n'en précise pas. */
        const val DEFAULT_TIMEOUT_MS = 5_000

        /**
         * Minimum du délai de la poignée de main en ADB classique, à la première connexion
         * seulement : l'utilisateur doit accepter la clé sur le téléviseur avant que celui-ci
         * ne réponde. Une fois la connexion établie, c'est [MIN_READ_TIMEOUT_MS] qui s'applique.
         */
        internal const val KEY_APPROVAL_TIMEOUT_MS = 30_000

        /** Minimum du délai de lecture d'une connexion établie : une commande (`am start`…) peut prendre quelques secondes. */
        internal const val MIN_READ_TIMEOUT_MS = 10_000

        /** Inactivité au-delà de laquelle une connexion conservée est sondée avant d'envoyer une commande. */
        internal const val IDLE_PROBE_MS = 10_000L

        /** Commande de sondage, sans effet sur l'appareil. */
        internal const val PROBE_COMMAND = "true"

        /**
         * Délais dérivés du délai de l'appareil : [AdbTimeouts.handshake] pour la poignée de main
         * quand la clé peut être à accepter, [AdbTimeouts.read] pour tout le reste.
         */
        internal fun timeouts(timeoutMs: Int, tls: Boolean): AdbTimeouts {
            val connect = timeoutMs.coerceAtLeast(1)
            val read = maxOf(connect, MIN_READ_TIMEOUT_MS)
            // Appareil appairé (TLS) : la clé est déjà autorisée, aucune confirmation à attendre.
            val handshake = if (tls) read else maxOf(connect, KEY_APPROVAL_TIMEOUT_MS)
            return AdbTimeouts(connect, handshake, read)
        }

        /** Connecteur ADB classique ; le socket est enregistré sur l'ouverture pour pouvoir l'interrompre. */
        private fun AdbOpening.dadbLink(host: String, port: Int, keyDir: File, timeoutMs: Int, awaitKeyApproval: Boolean): AdbLink {
            val t = timeouts(timeoutMs, tls = false)
            val handshake = if (awaitKeyApproval) t.handshake else t.read
            val keys = AdbKeys.load(keyDir)
            return DadbLink(AdbClassicConnection.open(host, port, keys, t.connect, handshake, t.read) { closeOnAbort(it) })
        }

        /** Connecteur TLS (appareil appairé) ; même enregistrement du socket. */
        private fun AdbOpening.tlsLink(host: String, port: Int, keyDir: File, timeoutMs: Int): AdbLink {
            val t = timeouts(timeoutMs, tls = true)
            val identity = AdbIdentity.load(keyDir)
            return DadbLink(AdbTlsConnection.open(host, port, identity, t.connect, t.read) { closeOnAbort(it) })
        }
    }

    private class DadbLink(private val dadb: Dadb) : AdbLink {
        override fun shell(command: String): ShellResult =
            dadb.shell(command).let { ShellResult(it.allOutput, it.exitCode) }

        override fun close() = dadb.close()
    }
}

/**
 * Ouverture d'une connexion ADB, interruptible depuis un autre fil. Le connecteur y enregistre ses
 * ressources bloquantes ([closeOnAbort], typiquement le socket dès sa création) : [abort] les ferme,
 * ce qui débloque la connexion TCP ou la poignée de main en cours. Le lien obtenu est remis par
 * [deliver] ; celui d'une ouverture déjà abandonnée, ou abandonnée avant d'être réclamée par
 * [claim], est fermé : il n'est jamais fui.
 */
internal class AdbOpening {
    /** Lien ouvert, ou échec de l'ouverture (y compris son abandon). */
    val result = CompletableDeferred<AdbLink>()

    private val resources = mutableListOf<AutoCloseable>()
    private var link: AdbLink? = null
    private var claimed = false

    @Volatile
    var aborted = false
        private set

    /** Fermera [resource] si l'ouverture est abandonnée ; la ferme tout de suite si elle l'est déjà. */
    fun closeOnAbort(resource: AutoCloseable) {
        val now = synchronized(this) {
            if (!aborted) resources += resource
            aborted
        }
        if (now) runCatching { resource.close() }
    }

    /** Remet le lien ouvert ; fermé aussitôt si l'ouverture a été abandonnée entre-temps. */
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

    /** Échec de l'ouverture (ignoré si elle a déjà été abandonnée). */
    fun fail(cause: Throwable) {
        result.completeExceptionally(cause)
    }

    /** Le lien remis devient la connexion de l'appelant : faux si l'ouverture a été abandonnée avant. */
    fun claim(): Boolean = synchronized(this) {
        if (!aborted) claimed = true
        claimed
    }

    /**
     * Abandonne l'ouverture ([cause] est remise à qui l'attend encore) : ferme les ressources
     * enregistrées et le lien déjà remis mais pas encore réclamé. Sans effet après [claim].
     */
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
 * Lien utilisé par une commande, à fermer si son appelant abandonne. [abandon] et [detach] partagent
 * un moniteur : un appelant parti après la fin de sa commande ne peut pas fermer le lien que la
 * commande suivante vient de reprendre.
 */
internal class ShellCall(private val drop: (AdbLink) -> Unit) {
    private var link: AdbLink? = null
    private var abandoned = false

    /** La commande va écrire sur [used] ; refusé si l'appelant est déjà parti. */
    @Synchronized
    fun attach(used: AdbLink) {
        if (abandoned) throw CancellationException("commande abandonnée par l'appelant")
        link = used
    }

    @Synchronized
    fun detach() {
        link = null
    }

    /** L'appelant est parti : le lien encore utilisé par sa commande est fermé. */
    @Synchronized
    fun abandon() {
        abandoned = true
        link?.let(drop)
        link = null
    }
}

/** Délais d'une connexion ADB (ms) : ouverture TCP, poignée de main, lecture une fois connecté. */
internal data class AdbTimeouts(val connect: Int, val handshake: Int, val read: Int)

/** Gestion de la paire de clés ADB, partagée par toutes les connexions Fire TV. */
internal object AdbKeys {
    private val locks = ConcurrentHashMap<String, Any>()

    /**
     * Charge la paire de clés, ou la (re)génère si elle est absente ou illisible.
     * Sérialisé par répertoire : deux appareils connectés en même temps ne doivent pas
     * générer deux paires différentes (clé privée et publique dépareillées).
     */
    fun load(keyDir: File, generate: (File, File) -> Unit = AdbKeyPair::generate): AdbKeyPair =
        locked(keyDir) {
            val private = File(keyDir, PRIVATE)
            val public = File(keyDir, PUBLIC)
            val existing = if (private.isFile && public.isFile) {
                runCatching { AdbKeyPair.read(private, public) }.getOrNull()
            } else {
                null
            }
            existing ?: run {
                generateAtomically(keyDir, generate)
                AdbKeyPair.read(private, public)
            }
        }

    /**
     * Exécute [block] sous le verrou du répertoire [keyDir] (réentrant) : toute lecture des
     * fichiers de clé doit s'y faire, sinon elle peut voir une paire en cours de régénération.
     */
    fun <T> locked(keyDir: File, block: () -> T): T =
        synchronized(locks.computeIfAbsent(keyDir.canonicalPath) { Any() }, block)

    /** Génère dans des fichiers temporaires puis renomme : jamais de paire à moitié écrite. */
    internal fun generateAtomically(keyDir: File, generate: (File, File) -> Unit) {
        if (!keyDir.isDirectory && !keyDir.mkdirs()) throw IOException("Impossible de créer $keyDir")
        val tmpPrivate = File(keyDir, "$PRIVATE.tmp")
        val tmpPublic = File(keyDir, "$PUBLIC.tmp")
        try {
            generate(tmpPrivate, tmpPublic)
            Files.move(tmpPublic.toPath(), File(keyDir, PUBLIC).toPath(), StandardCopyOption.REPLACE_EXISTING)
            Files.move(tmpPrivate.toPath(), File(keyDir, PRIVATE).toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmpPrivate.delete()
            tmpPublic.delete()
        }
    }

    private const val PRIVATE = "adbkey"
    private const val PUBLIC = "adbkey.pub"
}
