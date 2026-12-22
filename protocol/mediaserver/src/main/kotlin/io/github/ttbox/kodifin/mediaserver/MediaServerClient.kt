package io.github.ttbox.kodifin.mediaserver

import io.github.ttbox.kodifin.model.EMPTY_BODY
import io.github.ttbox.kodifin.model.HttpStatusException
import io.github.ttbox.kodifin.model.JSON_MEDIA_TYPE
import io.github.ttbox.kodifin.model.RedirectRefusedException
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.await
import io.github.ttbox.kodifin.model.connectionFailure
import io.github.ttbox.kodifin.model.fetchString
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** Variante du serveur : Jellyfin est un fork d'Emby, l'API de contrôle est commune. */
enum class MediaServerFlavor { JELLYFIN, EMBY }

@Serializable
data class AuthResult(
    @SerialName("AccessToken") val accessToken: String,
    @SerialName("User") val user: UserDto,
) {
    override fun toString() = "AuthResult(accessToken=***, user=$user)"
}

/** `GET /Users/Public` : seuls les comptes que l'administrateur laisse visibles sur l'écran de connexion. */
@Serializable
data class PublicUserDto(
    @SerialName("Id") val id: String = "",
    @SerialName("Name") val name: String = "",
    @SerialName("HasPassword") val hasPassword: Boolean = false,
    @SerialName("HasConfiguredPassword") val hasConfiguredPassword: Boolean = false,
) {
    /** L'un ou l'autre indicateur suffit (selon serveur et version). */
    val requiresPassword: Boolean get() = hasPassword || hasConfiguredPassword
}

/** Quick Connect (Jellyfin) : [code] est saisi sur un appareil déjà connecté ; [secret] permet d'obtenir le jeton. */
@Serializable
data class QuickConnectDto(
    @SerialName("Secret") val secret: String = "",
    @SerialName("Code") val code: String = "",
    @SerialName("Authenticated") val authenticated: Boolean = false,
) {
    /** Le secret vaut un jeton tant que la demande est valide. */
    override fun toString() = "QuickConnectDto(code=$code, authenticated=$authenticated, secret=***)"
}

/** `GET …/System/Info/Public`, sans authentification. */
@Serializable
data class PublicInfoDto(
    @SerialName("Id") val id: String = "",
    @SerialName("ServerName") val serverName: String? = null,
    @SerialName("Version") val version: String? = null,
    /** « Jellyfin Server » ; absent chez Emby. */
    @SerialName("ProductName") val productName: String? = null,
)

@Serializable
data class UserDto(@SerialName("Id") val id: String, @SerialName("Name") val name: String = "")

/** 1 tick = 100 ns. */
const val TICKS_PER_MS = 10_000L

class MediaServerClient(
    private val http: OkHttpClient,
    baseUrl: String,
    private val flavor: MediaServerFlavor,
    private val deviceId: String,
    accessToken: String? = null,
    private val appVersion: String = "1.0",
    private val maxSessionsBytes: Long = MAX_SESSIONS_BYTES,
) {
    /** Lu et écrit depuis plusieurs coroutines (commandes et suivi de lecture). */
    @Volatile
    var accessToken: String? = accessToken

    @Volatile
    private var base: HttpUrl? = baseUrl.trimEnd('/').toHttpUrlOrNull()

    /** Chemin de base compris. */
    val baseUrl: String? get() = base?.toString()

    /** Ex. `http://hôte:8096/jellyfin`. */
    internal fun rebase(baseUrl: String) {
        base = baseUrl.trimEnd('/').toHttpUrlOrNull() ?: throw RemoteException(RemoteError.InvalidAddress(baseUrl))
    }

    private val unexpected: RemoteError
        get() = RemoteError.UnexpectedResponse(
            when (flavor) {
                MediaServerFlavor.JELLYFIN -> "Jellyfin"
                MediaServerFlavor.EMBY -> "Emby"
            },
        )

    /** `coerceInputValues` : un `null` reçu pour un champ non nullable prend sa valeur par défaut. */
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    /** Retire guillemets, virgules et contrôles, qui casseraient la syntaxe `Clé="valeur"`. */
    private fun headerParam(value: String): String = value.filterNot { it == '"' || it == ',' || it.isISOControl() }

    /** Emby l'attend dans `X-Emby-Authorization` (`UserId=…`). */
    @Volatile
    var userId: String? = null

    /**
     * `MediaBrowser Client=…` (Jellyfin, `Authorization`) ou `Emby UserId=…, Client=…` (Emby, `X-Emby-Authorization`).
     */
    internal fun authorizationValue(): String = buildString {
        when (flavor) {
            MediaServerFlavor.JELLYFIN -> append("MediaBrowser ")
            MediaServerFlavor.EMBY -> {
                append("Emby ")
                userId?.takeIf { it.isNotBlank() }?.let { append("UserId=\"").append(headerParam(it)).append("\", ") }
            }
        }
        append("Client=\"Kodifin\", Device=\"Android\", DeviceId=\"")
        append(headerParam(deviceId))
        append("\", Version=\"").append(headerParam(appVersion)).append('"')
        accessToken?.let { append(", Token=\"").append(headerParam(it)).append('"') }
    }

    /**
     * Pour les adresses lues par un autre lecteur : Jellyfin 12 refuse `api_key` (autorisation héritée
     * désactivée) et accepte `ApiKey` depuis 10.8 ; Emby ne connaît que `api_key`.
     */
    internal val tokenQueryParameter: String
        get() = when (flavor) {
            MediaServerFlavor.JELLYFIN -> "ApiKey"
            MediaServerFlavor.EMBY -> "api_key"
        }

    private fun authHeaderName() = when (flavor) {
        MediaServerFlavor.JELLYFIN -> "Authorization"
        MediaServerFlavor.EMBY -> "X-Emby-Authorization"
    }

    /** Chaque segment est encodé : un identifiant ne peut pas sortir de son segment. */
    internal fun url(vararg segments: String, query: Map<String, String> = emptyMap()): HttpUrl {
        val root = base ?: throw RemoteException(RemoteError.InvalidAddress())
        return root.newBuilder().apply {
            segments.forEach { addPathSegment(it) }
            query.forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()
    }

    private fun request(url: HttpUrl): Request.Builder = Request.Builder()
        .url(url)
        .header(authHeaderName(), authorizationValue())
        .header("Accept", "application/json")
        .apply {
            // Emby lit le jeton dans X-Emby-Token ; Jellyfin le prend dans l'en-tête Authorization.
            val token = accessToken
            if (flavor == MediaServerFlavor.EMBY && token != null) header("X-Emby-Token", headerParam(token))
        }

    private fun <T> decode(serializer: DeserializationStrategy<T>, text: String): T = try {
        json.decodeFromString(serializer, text)
    } catch (e: SerializationException) {
        throw RemoteException(unexpected, e)
    } catch (e: IllegalArgumentException) {
        throw RemoteException(unexpected, e)
    }

    /** Le mot de passe n'est ni conservé ni repris dans un message d'erreur. */
    suspend fun authenticate(username: String, password: String): AuthResult {
        val body = buildJsonObject { put("Username", username); put("Pw", password) }.toString()
        val text = http.fetchString(
            request(url("Users", "AuthenticateByName")).post(body.toRequestBody(JSON_MEDIA_TYPE)).build(),
        )
        val result = decode(AuthResult.serializer(), text)
        if (result.accessToken.isBlank()) throw RemoteException(unexpected)
        accessToken = result.accessToken
        userId = result.user.id
        return result
    }

    /** `GET /Users/Public`, sans authentification ; entrées sans nom ignorées. */
    suspend fun publicUsers(): List<PublicUserDto> {
        val text = http.fetchString(request(url("Users", "Public")).get().build())
        return decode(ListSerializer(PublicUserDto.serializer()), text).filter { it.name.isNotBlank() }
    }

    /** `GET /QuickConnect/Enabled`. */
    suspend fun quickConnectEnabled(): Boolean {
        val text = http.fetchString(request(url("QuickConnect", "Enabled")).get().build())
        return decode(Boolean.serializer(), text)
    }

    /** `POST /QuickConnect/Initiate` ; Jellyfin 10.8 n'accepte que `GET` (405), d'où le second essai. */
    suspend fun quickConnectInitiate(): QuickConnectDto {
        val target = url("QuickConnect", "Initiate")
        val text = try {
            http.fetchString(request(target).post(EMPTY_BODY).build())
        } catch (e: HttpStatusException) {
            if (e.code != 405) throw e
            http.fetchString(request(target).get().build())
        }
        val result = decode(QuickConnectDto.serializer(), text)
        if (result.secret.isBlank() || result.code.isBlank()) throw RemoteException(unexpected)
        return result
    }

    /** `GET /QuickConnect/Connect?secret=…` ; 404 si la demande a expiré. */
    suspend fun quickConnectState(secret: String): QuickConnectDto {
        val text = http.fetchString(request(url("QuickConnect", "Connect", query = mapOf("secret" to secret))).get().build())
        return decode(QuickConnectDto.serializer(), text)
    }

    /** `POST /Users/AuthenticateWithQuickConnect`. */
    suspend fun authenticateWithQuickConnect(secret: String): AuthResult {
        val body = buildJsonObject { put("Secret", secret) }.toString()
        val text = http.fetchString(
            request(url("Users", "AuthenticateWithQuickConnect")).post(body.toRequestBody(JSON_MEDIA_TYPE)).build(),
        )
        val result = decode(AuthResult.serializer(), text)
        if (result.accessToken.isBlank()) throw RemoteException(unexpected)
        accessToken = result.accessToken
        userId = result.user.id
        return result
    }

    /**
     * `""` si l'URL actuelle expose l'API, sinon le premier de [candidates] qui répond (client recalé), ou `null`.
     * Erreurs réseau et accès refusé sont propagés (voir [isServer]).
     */
    suspend fun locateBasePath(candidates: List<String> = DEFAULT_BASE_PATHS): String? {
        val root = baseUrl ?: return null
        if (isServer()) return ""
        for (path in candidates) {
            val candidate = root.trimEnd('/') + path
            if (isServer(candidate)) {
                rebase(candidate)
                return path
            }
        }
        return null
    }

    /** Même classement des échecs que [fetchString]. */
    private suspend fun open(request: Request): Response = try {
        http.newCall(request).await()
    } catch (e: RedirectRefusedException) {
        throw RemoteException(RemoteError.RedirectRefused, e)
    } catch (e: IOException) {
        throw RemoteException(connectionFailure(e, request.url.host), e)
    }

    /**
     * Décodé au fil de la lecture : Jellyfin joint à chaque session la fiche complète de tous les éléments de sa file
     * (`NowPlayingQueueFullItems`), soit plusieurs mébioctets inutiles pour une longue file.
     */
    @OptIn(ExperimentalSerializationApi::class)
    suspend fun sessions(userId: String? = null): List<SessionDto> {
        val query = if (userId != null) mapOf("ControllableByUserId" to userId) else emptyMap()
        val target = url("Sessions", query = query)
        return open(request(target).get().build()).use { response ->
            if (!response.isSuccessful) throw HttpStatusException(response.code)
            try {
                json.decodeFromStream(
                    ListSerializer(SessionDto.serializer()),
                    BoundedInput(response.body.byteStream(), maxSessionsBytes),
                )
            } catch (e: BodyTooLargeException) {
                throw RemoteException(RemoteError.ResponseTooLarge(target.host, maxSessionsBytes), e)
            } catch (e: IOException) {
                throw RemoteException(RemoteError.Interrupted(target.host), e)
            } catch (e: IllegalArgumentException) {
                // SerializationException comprise.
                throw RemoteException(unexpected, e)
            }
        }
    }

    /** `PlayPause`, `Stop`, `NextTrack`, `Seek`… */
    suspend fun playstate(sessionId: String, command: String, seekPositionTicks: Long? = null) {
        val query = seekPositionTicks?.let { mapOf("seekPositionTicks" to it.coerceAtLeast(0).toString()) } ?: emptyMap()
        http.fetchString(request(url("Sessions", sessionId, "Playing", command, query = query)).post(EMPTY_BODY).build())
    }

    /** `MoveUp`, `Select`, `GoHome`, `VolumeUp`… */
    suspend fun generalCommand(sessionId: String, name: String, arguments: Map<String, String> = emptyMap()) {
        val body = buildJsonObject {
            put("Name", name)
            putJsonObject("Arguments") { arguments.forEach { (k, v) -> put(k, v) } }
        }.toString()
        http.fetchString(request(url("Sessions", sessionId, "Command")).post(body.toRequestBody(JSON_MEDIA_TYPE)).build())
    }

    /**
     * `POST /Sessions/{id}/Playing` ; [playCommand] : `PlayNow`, `PlayNext` ou `PlayLast` ; identifiants séparés par des virgules.
     */
    suspend fun play(
        sessionId: String,
        playCommand: String,
        itemIds: List<String>,
        startIndex: Int? = null,
        startPositionTicks: Long? = null,
    ) {
        val query = buildMap {
            put("playCommand", playCommand)
            put("itemIds", itemIds.joinToString(","))
            startIndex?.let { put("startIndex", it.toString()) }
            startPositionTicks?.takeIf { it > 0 }?.let { put("startPositionTicks", it.toString()) }
        }
        http.fetchString(request(url("Sessions", sessionId, "Playing", query = query)).post(EMPTY_BODY).build())
    }

    /** `POST /Sessions/{id}/Message`. */
    suspend fun sendMessage(sessionId: String, header: String, text: String, timeoutMs: Long) {
        val body = buildJsonObject {
            put("Header", header)
            put("Text", text)
            put("TimeoutMs", timeoutMs)
        }.toString()
        http.fetchString(request(url("Sessions", sessionId, "Message")).post(body.toRequestBody(JSON_MEDIA_TYPE)).build())
    }

    /** `POST /Library/Refresh`, réservé aux administrateurs. */
    suspend fun refreshLibrary() {
        http.fetchString(request(url("Library", "Refresh")).post(EMPTY_BODY).build())
    }

    /**
     * Jellyfin 10.9+ : `/UserViews`, `/Items/{id}`… avec `?userId=` ; Emby et Jellyfin plus ancien : `/Users/{userId}/…`.
     * Retenu au premier repli réussi.
     */
    @Volatile
    private var userScopedRoutes = flavor == MediaServerFlavor.EMBY

    /** [modern] d'abord, puis [legacy] sur 404 : un 404 des deux (élément absent) laisse la variante inchangée. */
    private suspend fun fetchUserRoute(modern: HttpUrl, legacy: HttpUrl): String {
        if (userScopedRoutes) return http.fetchString(request(legacy).get().build())
        return try {
            http.fetchString(request(modern).get().build())
        } catch (e: HttpStatusException) {
            if (e.code != 404) throw e
            http.fetchString(request(legacy).get().build()).also { userScopedRoutes = true }
        }
    }

    /** `GET /UserViews?userId=…` ou `GET /Users/{userId}/Views`. */
    suspend fun userViews(userId: String): List<ItemDto> {
        val text = fetchUserRoute(url("UserViews", query = mapOf("userId" to userId)), url("Users", userId, "Views"))
        return decode(ItemsResultDto.serializer(), text).items
    }

    /** `GET /Items?userId=…` (Jellyfin récent) ou `GET /Users/{userId}/Items` (Emby). */
    suspend fun items(userId: String, query: Map<String, String>): ItemsResultDto {
        val target = when (flavor) {
            MediaServerFlavor.JELLYFIN -> url("Items", query = mapOf("userId" to userId) + query)
            MediaServerFlavor.EMBY -> url("Users", userId, "Items", query = query)
        }
        return decode(ItemsResultDto.serializer(), http.fetchString(request(target).get().build()))
    }

    /** `GET /Items/{id}?userId=…` ou `GET /Users/{userId}/Items/{id}` ; pistes comprises. */
    suspend fun item(userId: String, itemId: String): ItemDto {
        val text = fetchUserRoute(url("Items", itemId, query = mapOf("userId" to userId)), url("Users", userId, "Items", itemId))
        return decode(ItemDto.serializer(), text)
    }

    /** Pour `/Shows` et `/Artists`. */
    private fun userParam() = if (flavor == MediaServerFlavor.EMBY) "UserId" else "userId"

    /** `GET /Shows/{seriesId}/Seasons?userId=…`. */
    suspend fun seasons(userId: String, seriesId: String, query: Map<String, String> = emptyMap()): ItemsResultDto {
        val target = url("Shows", seriesId, "Seasons", query = mapOf(userParam() to userId) + query)
        return decode(ItemsResultDto.serializer(), http.fetchString(request(target).get().build()))
    }

    /** `GET /Shows/{seriesId}/Episodes?seasonId=…&userId=…`, dans l'ordre de diffusion. */
    suspend fun episodes(userId: String, seriesId: String, seasonId: String, query: Map<String, String> = emptyMap()): ItemsResultDto {
        val params = mapOf(userParam() to userId, "seasonId" to seasonId) + query
        val target = url("Shows", seriesId, "Episodes", query = params)
        return decode(ItemsResultDto.serializer(), http.fetchString(request(target).get().build()))
    }

    /**
     * `GET /Artists` : les `MusicArtist` ne sont pas rattachés aux bibliothèques, `/Items` ne les renvoie pas toujours.
     */
    suspend fun artists(userId: String, query: Map<String, String>): ItemsResultDto {
        val target = url("Artists", query = mapOf(userParam() to userId) + query)
        return decode(ItemsResultDto.serializer(), http.fetchString(request(target).get().build()))
    }

    /**
     * `GET /Items/{id}/Images/{type}` avec l'en-tête d'authentification (aucun jeton dans l'URL) ; même hôte
     * que l'API, au plus [maxBytes] octets. 404 : `null`.
     */
    suspend fun image(itemId: String, type: String, tag: String?, maxWidth: Int, quality: Int, maxBytes: Long): ByteArray? {
        val query = buildMap {
            put("maxWidth", maxWidth.toString())
            put("quality", quality.toString())
            tag?.let { put("tag", it) }
        }
        val target = url("Items", itemId, "Images", type, query = query)
        open(request(target).header("Accept", "image/*").get().build()).use {
            val final = it.request.url
            if (final.host != target.host || final.port != target.port) {
                throw RemoteException(RemoteError.RedirectRefused)
            }
            if (it.code == 404) return null
            if (!it.isSuccessful) throw HttpStatusException(it.code)
            val tooLarge = { RemoteException(RemoteError.ResponseTooLarge(target.host, maxBytes)) }
            val body = it.body
            if (body.contentLength() > maxBytes) throw tooLarge()
            return try {
                val source = body.source()
                if (source.request(maxBytes + 1)) throw tooLarge()
                source.buffer.readByteArray()
            } catch (e: IOException) {
                throw RemoteException(RemoteError.Interrupted(target.host), e)
            }
        }
    }

    /**
     * `GET …/System/Info/Public` renvoie un objet JSON avec `Id`. Redirection vers l'interface web, page HTML, corps
     * démesuré ou autre statut d'échec : `false`. Les échecs qui ne disent rien du chemin (réseau, délai, TLS,
     * redirection refusée, 401/403) sont propagés, pour ne pas réclamer à tort un chemin de base.
     */
    suspend fun isServer(rootUrl: String? = null): Boolean {
        val root = (rootUrl?.trimEnd('/')?.toHttpUrlOrNull() ?: base) ?: return false
        val url = root.newBuilder().addPathSegments("System/Info/Public").build()
        val text = try {
            http.fetchString(Request.Builder().url(url).header("Accept", "application/json").get().build())
        } catch (e: HttpStatusException) {
            if (e.code == 401 || e.code == 403) throw e
            return false
        } catch (e: RemoteException) {
            if (e.reason is RemoteError.ResponseTooLarge) return false
            throw e
        }
        return try {
            json.decodeFromString(PublicInfoDto.serializer(), text).id.isNotBlank()
        } catch (_: SerializationException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    suspend fun publicInfo(): PublicInfoDto {
        val text = http.fetchString(request(url("System", "Info", "Public")).get().build())
        val info = decode(PublicInfoDto.serializer(), text)
        if (info.id.isBlank()) throw RemoteException(unexpected)
        return info
    }

    suspend fun requireToken(): String = accessToken ?: throw RemoteException(RemoteError.SessionExpired)

    override fun toString() = "MediaServerClient(baseUrl=$baseUrl, flavor=$flavor, token=${if (accessToken == null) "null" else "***"})"

    companion object {
        /** Serveur publié derrière un proxy (« URL de base »). */
        val DEFAULT_BASE_PATHS = listOf("/jellyfin", "/emby")

        private const val MAX_SESSIONS_BYTES = 64L * 1024 * 1024
    }
}

private class BodyTooLargeException : IOException("Corps trop volumineux")

private class BoundedInput(source: InputStream, private var remaining: Long) : FilterInputStream(source) {
    override fun read(): Int = super.read().also { if (it >= 0) count(1) }

    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) count(it) }

    private fun count(bytes: Int) {
        remaining -= bytes
        if (remaining < 0) throw BodyTooLargeException()
    }
}
