package io.github.ttbox.kodifin.model

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** [name] : avec extension, utile aux lecteurs. */
class LocalMedia(
    val name: String,
    val mimeType: String,
    /** Négative si inconnue (pas de reprise ni de saut possible). */
    val length: Long,
    val open: (offset: Long) -> InputStream,
)

/**
 * Petit serveur HTTP de diffusion de fichiers du téléphone vers les lecteurs du réseau local
 * (Chromecast, DLNA, Kodi…). Seuls les fichiers explicitement publiés sont servis, chacun sous un
 * chemin aléatoire de 128 bits (`/m/<jeton>/<nom>`) ; tout le reste répond 404. GET et HEAD,
 * requêtes partielles (`Range`) pour le saut dans le média, en-têtes DLNA de diffusion.
 * Aucune donnée ne sort ailleurs que vers le lecteur qui demande le fichier.
 *
 * [socketTimeoutMs] borne chaque attente de lecture, pas l'envoi (un lecteur en pause le suspend) ;
 * [headerTimeoutMs] borne la réception complète de la requête (ligne et en-têtes), pour qu'un client
 * qui envoie un octet de temps en temps (« Slowloris ») ne garde pas indéfiniment une des
 * [maxConnections] places.
 */
class LocalMediaServer(
    private val maxConnections: Int = 8,
    private val socketTimeoutMs: Int = 30_000,
    private val headerTimeoutMs: Int = 15_000,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val random = SecureRandom()
    private val media = ConcurrentHashMap<String, LocalMedia>()
    private val active = AtomicInteger()

    /** Envois en cours, avec le jeton du fichier demandé. */
    private val transfers = ConcurrentHashMap<Socket, String>()

    @Volatile private var socket: ServerSocket? = null
    @Volatile private var pool: ExecutorService? = null
    @Volatile private var host: String? = null

    val isRunning: Boolean get() = socket?.isClosed == false

    val publishedCount: Int get() = media.size

    /** Port libre choisi par le système. */
    @Synchronized
    fun start(bindAddress: InetAddress) {
        if (isRunning && host == bindAddress.hostAddress) return
        stop()
        val server = ServerSocket()
        try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(bindAddress, 0))
        } catch (e: IOException) {
            // Adresse indisponible : le socket ne doit pas rester ouvert.
            runCatching { server.close() }
            throw e
        }
        val executor = Executors.newFixedThreadPool(maxConnections + 1) { r ->
            Thread(r, "kodifin-partage").apply { isDaemon = true }
        }
        socket = server
        pool = executor
        host = bindAddress.hostAddress
        executor.execute { acceptLoop(server, executor) }
    }

    /** Coupe aussi les envois en cours. */
    @Synchronized
    fun stop() {
        media.clear()
        runCatching { socket?.close() }
        closeTransfers { true }
        pool?.shutdownNow()
        socket = null
        pool = null
        host = null
    }

    /**
     * Le serveur doit être démarré. Synchronisé avec [start]/[stop] : une publication concurrente
     * d'un arrêt n'est pas conservée après lui.
     */
    @Synchronized
    fun publish(item: LocalMedia): String {
        val server = socket ?: throw IllegalStateException("Serveur de partage arrêté")
        val bound = host ?: throw IllegalStateException("Serveur de partage arrêté")
        val token = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        media[token] = item
        val address = bound.let { if (':' in it) "[${it.substringBefore('%')}]" else it }
        return "http://$address:${server.localPort}/m/$token/${encodeName(item.name)}"
    }

    /** Coupe aussi les envois en cours de ce fichier. */
    fun unpublish(url: String) {
        val token = tokenOf(url) ?: return
        media.remove(token)
        closeTransfers { it == token }
    }

    /** L'interruption d'un fil ne débloque pas une écriture sur un socket : seule sa fermeture le fait. */
    private fun closeTransfers(matches: (token: String) -> Boolean) {
        transfers.forEach { (client, token) -> if (matches(token)) runCatching { client.close() } }
    }

    private fun acceptLoop(server: ServerSocket, executor: ExecutorService) {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: IOException) {
                return
            }
            if (active.incrementAndGet() > maxConnections) {
                active.decrementAndGet()
                runCatching { client.close() }
                continue
            }
            try {
                executor.execute {
                    try {
                        client.use(::serve)
                    } catch (_: Exception) {
                        // Filet : une erreur imprévue ne doit jamais remonter au fil de l'exécuteur
                        // (exception non rattrapée = arrêt du processus Android).
                    } finally {
                        active.decrementAndGet()
                    }
                }
            } catch (_: Exception) {
                active.decrementAndGet()
                runCatching { client.close() }
            }
        }
    }

    private fun serve(client: Socket) {
        try {
            handle(client)
        } catch (_: IOException) {
            // Client muet ou trop lent (délai dépassé), lecteur parti en cours de route (saut,
            // arrêt), fichier illisible : la connexion est simplement fermée.
        } catch (_: SecurityException) {
            // Accès au fichier retiré (permission révoquée) pendant l'envoi.
        }
    }

    private fun handle(client: Socket) {
        client.soTimeout = socketTimeoutMs
        val deadline = HeaderDeadline(client, client.getInputStream(), socketTimeoutMs, headerTimeoutMs.toLong(), nanoTime)
        val input = BufferedInputStream(deadline)
        val out = client.getOutputStream()
        val requestLine = readLine(input) ?: return
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readLine(input) ?: return
            if (line.isEmpty()) break
            if (headers.size >= MAX_HEADERS) return respond(out, 431, "Request Header Fields Too Large")
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        val parts = requestLine.split(' ')
        if (parts.size != 3) return respond(out, 400, "Bad Request")
        val (method, path) = parts
        if (method != "GET" && method != "HEAD") return respond(out, 405, "Method Not Allowed", "Allow: GET, HEAD")
        val token = tokenOf(path) ?: return respond(out, 404, "Not Found")
        // Inscrit avant de chercher le fichier : un retrait simultané le rend introuvable ou ferme le socket.
        transfers[client] = token
        try {
            val item = media[token] ?: return respond(out, 404, "Not Found")
            // En-têtes reçus : leur échéance ne s'applique pas à l'envoi.
            deadline.finish()
            send(out, item, method == "HEAD", headers["range"])
        } finally {
            transfers.remove(client)
        }
    }

    private fun send(out: OutputStream, item: LocalMedia, headOnly: Boolean, rangeHeader: String?) {
        val length = item.length
        val range = if (rangeHeader != null && length >= 0) parseRange(rangeHeader, length) else null
        if (rangeHeader != null && length >= 0 && range == null) {
            return respond(out, 416, "Range Not Satisfiable", "Content-Range: bytes */$length")
        }
        val start = range?.first ?: 0L
        val count = when {
            range != null -> range.last - range.first + 1
            length >= 0 -> length
            else -> -1
        }
        // Ouvert avant d'écrire l'en-tête : un fichier disparu ou devenu inaccessible répond 404
        // au lieu d'un 200 suivi d'une connexion coupée.
        val source = if (headOnly) {
            null
        } else {
            try {
                item.open(start)
            } catch (_: IOException) {
                return respond(out, 404, "Not Found")
            } catch (_: SecurityException) {
                return respond(out, 404, "Not Found")
            }
        }
        val head = buildString {
            append(if (range != null) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            append("Content-Type: ${safeMimeType(item.mimeType)}\r\n")
            if (count >= 0) append("Content-Length: $count\r\n")
            if (range != null) append("Content-Range: bytes ${range.first}-${range.last}/$length\r\n")
            if (length >= 0) append("Accept-Ranges: bytes\r\n")
            append("transferMode.dlna.org: Streaming\r\n")
            append("contentFeatures.dlna.org: DLNA.ORG_OP=${if (length >= 0) "01" else "00"};DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        source.use {
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            if (source == null) return out.flush()
            val buffer = ByteArray(64 * 1024)
            var remaining = count
            while (remaining != 0L) {
                val wanted = if (remaining < 0) buffer.size else minOf(buffer.size.toLong(), remaining).toInt()
                val read = source.read(buffer, 0, wanted)
                if (read < 0) break
                out.write(buffer, 0, read)
                if (remaining > 0) remaining -= read
            }
        }
        out.flush()
    }

    private fun respond(out: OutputStream, code: Int, reason: String, extra: String? = null) {
        val head = "HTTP/1.1 $code $reason\r\n" + (extra?.let { "$it\r\n" } ?: "") +
            "Content-Length: 0\r\nConnection: close\r\n\r\n"
        runCatching {
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }
    }

    /**
     * Échéance globale de réception de la requête : avant chaque lecture du socket, le délai
     * d'attente est ramené au temps restant (au plus [idleMs]) ; une fois l'échéance passée, la
     * lecture lève [SocketTimeoutException]. [finish] rétablit le délai par opération.
     */
    private class HeaderDeadline(
        private val socket: Socket,
        private val source: InputStream,
        private val idleMs: Int,
        budgetMs: Long,
        private val nanoTime: () -> Long,
    ) : InputStream() {
        private val deadline = nanoTime() + budgetMs * 1_000_000
        private var active = true

        private fun arm() {
            if (!active) return
            val remaining = (deadline - nanoTime()) / 1_000_000
            if (remaining <= 0) throw SocketTimeoutException("Requête reçue trop lentement")
            socket.soTimeout = minOf(remaining, idleMs.toLong()).toInt().coerceAtLeast(1)
        }

        fun finish() {
            active = false
            socket.soTimeout = idleMs
        }

        override fun read(): Int {
            arm()
            return source.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            arm()
            return source.read(b, off, len)
        }
    }

    companion object {
        private const val MAX_LINE = 8 * 1024
        private const val MAX_HEADERS = 64
        private val MIME_TYPE = Regex("^[A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+$")

        /**
         * Type MIME fourni par le système de fichiers (fournisseur de contenu tiers) : seul un
         * `type/sous-type` simple est recopié, pour qu'un CR/LF ne puisse pas injecter d'en-tête.
         */
        internal fun safeMimeType(raw: String): String = raw.takeIf(MIME_TYPE::matches) ?: "application/octet-stream"

        private val TOKEN = Regex("^/m/([0-9a-f]{32})(/[^?#]*)?(\\?.*)?$")

        internal fun tokenOf(pathOrUrl: String): String? {
            val path = pathOrUrl.substringAfter("://", "").let { if (it.isEmpty()) pathOrUrl else "/" + it.substringAfter('/', "") }
            return TOKEN.find(path)?.groupValues?.get(1)
        }

        /** Extension conservée pour que le lecteur devine le format. */
        internal fun encodeName(name: String): String {
            val clean = name.replace(Regex("[\\\\/\\p{Cntrl}]"), "_").ifBlank { "media" }.take(120)
            return URLEncoder.encode(clean, "UTF-8").replace("+", "%20")
        }

        /** Une seule plage `bytes=a-b`, `bytes=a-` ou `bytes=-n` ; `null` si invalide ou hors du fichier. */
        internal fun parseRange(header: String, length: Long): LongRange? {
            val spec = header.trim().removePrefix("bytes=").takeIf { header.trim().startsWith("bytes=") } ?: return null
            if (',' in spec || length <= 0) return null
            val dash = spec.indexOf('-').takeIf { it >= 0 } ?: return null
            val a = spec.substring(0, dash).trim()
            val b = spec.substring(dash + 1).trim()
            return when {
                a.isEmpty() -> b.toLongOrNull()?.takeIf { it > 0 }?.let { n -> (length - minOf(n, length)) until length }
                else -> {
                    val first = a.toLongOrNull() ?: return null
                    val last = if (b.isEmpty()) length - 1 else (b.toLongOrNull() ?: return null).coerceAtMost(length - 1)
                    if (first >= length || last < first) null else first..last
                }
            }
        }

        /** CRLF ou LF, bornée ; `null` en fin de flux. */
        private fun readLine(input: InputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) return if (sb.isEmpty()) null else sb.toString()
                if (c == '\n'.code) return sb.toString().removeSuffix("\r")
                if (sb.length >= MAX_LINE) return null
                sb.append(c.toChar())
            }
        }
    }
}
