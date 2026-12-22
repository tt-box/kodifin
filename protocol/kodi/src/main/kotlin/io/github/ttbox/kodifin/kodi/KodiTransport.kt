package io.github.ttbox.kodifin.kodi

import io.github.ttbox.kodifin.model.DEFAULT_MAX_BODY_BYTES
import io.github.ttbox.kodifin.model.JSON_MEDIA_TYPE
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.await
import io.github.ttbox.kodifin.model.fetchString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory

/** WebSocket uniquement, ex. `Player.OnPlay`. */
data class KodiNotification(val method: String, val params: JsonElement)

/** [code] et [detail] viennent de l'appareil. */
class KodiRpcException(val code: Int, val detail: String?) :
    RemoteException(RemoteError.DeviceRefused(detail = detail, code = code.toString()))

interface KodiTransport {
    suspend fun call(method: String, params: JsonObject? = null): JsonElement
    val notifications: Flow<KodiNotification> get() = emptyFlow()

    /** Vrai pour le WebSocket. */
    val pushesNotifications: Boolean get() = false
    fun close() {}
}

internal object KodiJson {
    val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    fun request(id: Int, method: String, params: JsonObject?): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", method)
        if (params != null) put("params", params)
    }.toString()

    fun result(body: JsonObject): JsonElement {
        val error = body["error"]
        if (error != null && error != JsonNull) {
            // Un champ `error` mal formé (non objet) reste une erreur, sans faire planter l'analyse.
            val obj = error as? JsonObject
            throw KodiRpcException(
                (obj?.get("code") as? JsonPrimitive)?.intOrNull ?: -1,
                (obj?.get("message") as? JsonPrimitive)?.contentOrNull,
            )
        }
        return body["result"] ?: JsonNull
    }
}

/** POST sur `/jsonrpc`, authentification Basic optionnelle. */
class KodiHttpTransport(
    private val client: OkHttpClient,
    private val baseUrl: String,
    private val username: String? = null,
    private val password: String? = null,
) : KodiTransport {
    private val ids = AtomicInteger(1)

    /** Même client et mêmes identifiants. */
    val images: KodiImageFetcher by lazy { KodiImageFetcher(client, baseUrl, username, password) }

    // Adresse validée une fois : un hôte saisi invalide donne une RemoteException, pas un crash.
    private val endpoint by lazy { (baseUrl.trimEnd('/') + "/jsonrpc").toHttpUrlOrNull() }

    override suspend fun call(method: String, params: JsonObject?): JsonElement {
        val url = endpoint ?: throw RemoteException(RemoteError.InvalidAddress(baseUrl))
        val payload = KodiJson.request(ids.getAndIncrement(), method, params)
        val request = Request.Builder()
            .url(url)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .apply {
                if (!username.isNullOrEmpty()) {
                    // Kodi compare les octets UTF-8 : ISO-8859-1 (défaut d'OkHttp) casserait les
                    // mots de passe accentués.
                    header("Authorization", Credentials.basic(username, password.orEmpty(), StandardCharsets.UTF_8))
                }
            }
            .build()
        // Un refus d'identifiants remonte en HttpStatusException(401), que l'application diagnostique.
        val body = client.fetchString(request)
        val obj = runCatching { KodiJson.json.parseToJsonElement(body).jsonObject }
            .getOrElse { throw RemoteException(RemoteError.UnexpectedResponse("Kodi"), it) }
        return KodiJson.result(obj)
    }
}

/**
 * `GET {baseUrl}/image/{clé encodée}`, clé `image://…`. La clé n'est qu'un segment encodé : elle ne peut pas désigner
 * un autre hôte. Basic en UTF-8 comme `/jsonrpc` ; au-delà de [maxBytes], `null` sans lire le reste. Pas de
 * redimensionnement garanti via `/image/`. Tout échec : `null`.
 */
class KodiImageFetcher(
    private val client: OkHttpClient,
    private val baseUrl: String,
    private val username: String? = null,
    private val password: String? = null,
    private val maxBytes: Long = DEFAULT_MAX_BODY_BYTES,
) {
    private val base by lazy { baseUrl.trimEnd('/').toHttpUrlOrNull() }

    suspend fun fetch(imageKey: String): ByteArray? {
        if (!imageKey.startsWith(IMAGE_SCHEME) || imageKey.length > MAX_KEY_LENGTH) return null
        val root = base ?: return null
        // URLEncoder code l'espace en « + » : « %20 » est décodé sans ambiguïté dans un chemin.
        val segment = URLEncoder.encode(imageKey, StandardCharsets.UTF_8.name()).replace("+", "%20")
        val url = root.newBuilder().addPathSegment("image").addEncodedPathSegment(segment).build()
        if (url.host != root.host || url.port != root.port) return null
        val request = Request.Builder()
            .url(url)
            .get()
            .apply {
                if (!username.isNullOrEmpty()) {
                    header("Authorization", Credentials.basic(username, password.orEmpty(), StandardCharsets.UTF_8))
                }
            }
            .build()
        return try {
            client.newCall(request).await().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body
                val type = body.contentType()
                if (type != null && type.type != "image") return null
                if (body.contentLength() > maxBytes) return null
                val source = body.source()
                // Plus de maxBytes octets disponibles : refus sans lire le corps en entier.
                if (source.request(maxBytes + 1)) return null
                source.buffer.readByteArray().takeIf { it.isNotEmpty() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            null
        }
    }

    companion object {
        const val IMAGE_SCHEME = "image://"

        private const val MAX_KEY_LENGTH = 4096
    }
}

/**
 * Requêtes corrélées par `id`. Ping toutes les [PING_INTERVAL_MS] si le client n'en a pas. Connexion perdue :
 * les appels en cours échouent, reconnexion avec délai croissant ([reconnectDelaysMs]) puis [RECONNECTED] ; un
 * appel pendant ce délai rouvre aussitôt. Ouverture paresseuse (premier appel ou [open]). Erreur sans `id` :
 * imputée à l'appel en attente le plus ancien.
 */
class KodiWebSocketTransport(
    client: OkHttpClient,
    private val url: String,
    private val timeoutMs: Long = defaultTimeoutMs(client),
    private val reconnectDelaysMs: List<Long> = DEFAULT_RECONNECT_DELAYS_MS,
    /** Au-delà, la connexion est coupée et les appels en attente échouent. */
    private val maxMessageBytes: Long = MAX_MESSAGE_BYTES,
) : KodiTransport {
    private val http: OkHttpClient = client.newBuilder()
        .apply { if (client.pingIntervalMillis <= 0) pingInterval(PING_INTERVAL_MS, TimeUnit.MILLISECONDS) }
        // Compression jamais négociée : décompressé, un petit message pourrait dépasser [maxMessageBytes].
        .addInterceptor { chain ->
            val request = chain.request().newBuilder().removeHeader(EXTENSIONS_HEADER).build()
            chain.proceed(request).newBuilder().removeHeader(EXTENSIONS_HEADER).build()
        }
        .build()

    /** `null` si l'adresse est illisible. */
    private val host: String? = runCatching { java.net.URI(url).host }.getOrNull()

    internal val pingIntervalMs: Long get() = http.pingIntervalMillis.toLong()

    /** `null` tant que le transport est utilisable. */
    @Volatile
    private var closedError: RemoteException? = null

    private val ids = AtomicInteger(1)
    private val _notifications = MutableSharedFlow<KodiNotification>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val notifications: Flow<KodiNotification> = _notifications.asSharedFlow()
    override val pushesNotifications: Boolean get() = true

    /** Annulée par [close]. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Remis à zéro au premier message reçu, pas à l'ouverture : un serveur qui accepte puis ferme aussitôt
     * ferait sinon reconnecter au premier délai, sans fin.
     */
    private val attempts = AtomicInteger(0)

    internal val reconnectAttempts: Int get() = attempts.get()

    /** Remplacée à chaque reconnexion. */
    private inner class Connection(val reconnect: Boolean) {
        val opened = CompletableDeferred<Unit>()

        /**
         * Par connexion : la fermeture tardive d'une connexion perdue ne touche pas les appels de celle qui l'a remplacée.
         */
        val pending = ConcurrentHashMap<Int, CompletableDeferred<JsonObject>>()

        @Volatile
        var error: RemoteException? = null

        private val sockets = LimitedSocketFactory(maxMessageBytes)

        val socket: WebSocket = http.newBuilder().socketFactory(sockets).build().newWebSocket(
            Request.Builder().url(url).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    opened.complete(Unit)
                    if (reconnect) _notifications.tryEmit(KodiNotification(RECONNECTED, JsonNull))
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    sockets.messageReceived()
                    handle(text, pending)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val reason = if (t is MessageTooLargeException) {
                        RemoteError.ResponseTooLarge(host.orEmpty(), maxMessageBytes)
                    } else {
                        RemoteError.Interrupted(host)
                    }
                    lost(RemoteException(reason, t))
                }

                // Fermeture demandée par Kodi : on répond pour terminer la poignée de main
                // et on libère tout de suite les appels en attente.
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    lost(RemoteException(RemoteError.Interrupted(host)))
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) =
                    lost(RemoteException(RemoteError.Interrupted(host)))
            },
        )

        /** Reconnexion programmée une seule fois. */
        fun lost(e: RemoteException) {
            val first = synchronized(this) {
                if (error != null) {
                    false
                } else {
                    error = e
                    true
                }
            }
            opened.completeExceptionally(e)
            failPending(pending, e)
            if (first) scheduleReconnect(this)
        }
    }

    /** Jamais ouverte à la construction ni après [close]. */
    @Volatile
    private var connection: Connection? = null

    private fun currentConnection(): Connection {
        connection?.let { return it }
        return synchronized(this) {
            closedError?.let { throw it }
            connection ?: Connection(reconnect = false).also { connection = it }
        }
    }

    /**
     * Connexion perdue en attente de reconnexion : une nouvelle est ouverte tout de suite plutôt que d'échouer
     * avec l'erreur mémorisée. Des appels simultanés partagent la même nouvelle connexion.
     */
    private fun liveConnection(): Connection {
        val conn = currentConnection()
        if (conn.error == null) return conn
        return synchronized(this) {
            closedError?.let { throw it }
            val current = connection
            if (current != null && current !== conn && current.error == null) {
                current
            } else {
                Connection(reconnect = true).also { connection = it }
            }
        }
    }

    /** Sans effet après [close]. */
    fun open() {
        runCatching { currentConnection() }
    }

    private fun scheduleReconnect(failed: Connection) {
        if (closedError != null || reconnectDelaysMs.isEmpty()) return
        // Borné au dernier délai : le compteur ne déborde pas, l'attente reste plafonnée.
        val attempt = attempts.getAndUpdate { (it + 1).coerceAtMost(reconnectDelaysMs.size) }
        val wait = reconnectDelaysMs[attempt.coerceAtMost(reconnectDelaysMs.lastIndex)]
        scope.launch {
            delay(wait)
            synchronized(this@KodiWebSocketTransport) {
                if (closedError == null && connection === failed) connection = Connection(reconnect = true)
            }
        }
    }

    /** Tests. */
    internal fun handle(text: String) = handle(text, connection?.pending ?: ConcurrentHashMap())

    private fun handle(text: String, pending: MutableMap<Int, CompletableDeferred<JsonObject>>) {
        val obj = runCatching { KodiJson.json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        attempts.set(0)
        val id = (obj["id"] as? JsonPrimitive)?.intOrNull
        if (id != null) {
            pending.remove(id)?.complete(obj)
            return
        }
        // Erreur sans identifiant (`"id": null`, ex. requête illisible -32700) : elle ne peut
        // concerner qu'un appel en attente, le plus ancien ; sinon il finirait en délai dépassé.
        val error = obj["error"]
        if (error != null && error != JsonNull) {
            pending.keys.minOrNull()?.let { oldest -> pending.remove(oldest)?.complete(obj) }
            return
        }
        val method = (obj["method"] as? JsonPrimitive)?.contentOrNull ?: return
        _notifications.tryEmit(KodiNotification(method, obj["params"] ?: JsonNull))
    }

    private fun failPending(pending: MutableMap<Int, CompletableDeferred<JsonObject>>, error: RemoteException) {
        // Retrait un par un : une entrée ajoutée pendant le parcours n'est pas perdue sans réponse.
        pending.keys.forEach { id -> pending.remove(id)?.completeExceptionally(error) }
    }

    override suspend fun call(method: String, params: JsonObject?): JsonElement {
        val id = ids.getAndIncrement()
        val deferred = CompletableDeferred<JsonObject>()
        val conn = liveConnection()
        conn.pending[id] = deferred
        try {
            // Revérifié après l'enregistrement : couvre une fermeture ou une perte concurrente.
            closedError?.let { throw it }
            conn.error?.let { throw it }
            // withTimeoutOrNull plutôt que withTimeout : une TimeoutCancellationException
            // serait prise pour une annulation et silencieusement ignorée par l'appelant.
            val response = withTimeoutOrNull(timeoutMs) {
                conn.opened.await()
                if (!conn.socket.send(KodiJson.request(id, method, params))) {
                    throw conn.error ?: closedError ?: RemoteException(RemoteError.Interrupted(host))
                }
                deferred.await()
            } ?: throw RemoteException(RemoteError.Timeout)
            return KodiJson.result(response)
        } finally {
            conn.pending.remove(id)
        }
    }

    override fun close() {
        val error = RemoteException(RemoteError.Interrupted(host))
        synchronized(this) { if (closedError == null) closedError = error }
        scope.cancel()
        val conn = connection ?: return
        failPending(conn.pending, error)
        conn.opened.completeExceptionally(error)
        // Fermeture propre ; OkHttp coupe de lui-même si Kodi ne répond pas à la trame de fermeture.
        conn.socket.close(1000, null)
    }

    companion object {
        /** Émise après une reconnexion réussie (l'état a pu changer entre-temps). */
        const val RECONNECTED = "Kodifin.OnReconnected"

        const val PING_INTERVAL_MS = 30_000L

        const val MAX_MESSAGE_BYTES = 16L * 1024 * 1024

        private const val EXTENSIONS_HEADER = "Sec-WebSocket-Extensions"

        val DEFAULT_RECONNECT_DELAYS_MS = listOf(1_000L, 2_000L, 5_000L, 10_000L, 30_000L)

        /** Délai de lecture du client, sinon délai global, sinon 10 s. */
        fun defaultTimeoutMs(client: OkHttpClient): Long =
            client.readTimeoutMillis.takeIf { it > 0 }?.toLong()
                ?: client.callTimeoutMillis.takeIf { it > 0 }?.toLong()
                ?: 10_000L
    }
}

private class MessageTooLargeException(maxBytes: Long) : IOException("Message WebSocket de plus de $maxBytes octets")

/**
 * OkHttp assemble chaque message en mémoire, sans borne ni réglage : les octets reçus depuis le dernier message
 * complet sont comptés sur le socket, et la lecture échoue au-delà de [maxBytes].
 */
private class LimitedSocketFactory(private val maxBytes: Long) : SocketFactory() {
    private val received = AtomicLong()

    fun messageReceived() = received.set(0)

    override fun createSocket(): Socket = object : Socket() {
        override fun getInputStream(): InputStream = LimitedInput(super.getInputStream())
    }

    override fun createSocket(host: String, port: Int): Socket =
        createSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        createSocket().apply { bind(InetSocketAddress(localHost, localPort)); connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: InetAddress, port: Int): Socket =
        createSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        createSocket().apply { bind(InetSocketAddress(localAddress, localPort)); connect(InetSocketAddress(address, port)) }

    private inner class LimitedInput(source: InputStream) : FilterInputStream(source) {
        override fun read(): Int = super.read().also { if (it >= 0) count(1) }

        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) count(it) }

        private fun count(bytes: Int) {
            if (received.addAndGet(bytes.toLong()) > maxBytes) throw MessageTooLargeException(maxBytes)
        }
    }
}
