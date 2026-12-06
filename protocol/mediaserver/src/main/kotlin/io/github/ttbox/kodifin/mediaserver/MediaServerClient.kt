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
import java.io.IOException
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Variante du serveur : Jellyfin est un fork d'Emby, l'API de contrôle est commune. */
enum class MediaServerFlavor { JELLYFIN, EMBY }

@Serializable
data class AuthResult(
    @SerialName("AccessToken") val accessToken: String,
    @SerialName("User") val user: UserDto,
) {
    /** Le jeton n'apparaît jamais dans un journal ou un message d'erreur. */
    override fun toString() = "AuthResult(accessToken=***, user=$user)"
}

/**
 * Utilisateur listé par `GET /Users/Public` (Jellyfin et Emby) : seuls les comptes que
 * l'administrateur laisse visibles sur l'écran de connexion y figurent.
 */
@Serializable
data class PublicUserDto(
    @SerialName("Id") val id: String = "",
    @SerialName("Name") val name: String = "",
    @SerialName("HasPassword") val hasPassword: Boolean = false,
    @SerialName("HasConfiguredPassword") val hasConfiguredPassword: Boolean = false,
) {
    /** Un mot de passe est à saisir : l'un ou l'autre indicateur suffit (selon serveur et version). */
    val requiresPassword: Boolean get() = hasPassword || hasConfiguredPassword
}

/**
 * Demande Quick Connect (Jellyfin) : [code] est saisi par l'utilisateur dans l'interface
 * Jellyfin d'un appareil déjà connecté ; [secret] permet ensuite d'obtenir le jeton.
 */
@Serializable
data class QuickConnectDto(
    @SerialName("Secret") val secret: String = "",
    @SerialName("Code") val code: String = "",
    @SerialName("Authenticated") val authenticated: Boolean = false,
) {
    /** Le secret vaut un jeton tant que la demande est valide : jamais affiché. */
    override fun toString() = "QuickConnectDto(code=$code, authenticated=$authenticated, secret=***)"
}

/** Réponse publique (sans authentification) de `GET …/System/Info/Public`. */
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

/** Client REST commun Jellyfin / Emby (authentification + contrôle de session). */
class MediaServerClient(
    private val http: OkHttpClient,
    baseUrl: String,
    private val flavor: MediaServerFlavor,
    private val deviceId: String,
    accessToken: String? = null,
    private val appVersion: String = "1.0",
) {
    /** Jeton courant ; lu et écrit depuis plusieurs coroutines (commandes et suivi de lecture). */
    @Volatile
    var accessToken: String? = accessToken

    @Volatile
    private var base: HttpUrl? = baseUrl.trimEnd('/').toHttpUrlOrNull()

    /** URL racine courante de l'API (chemin de base compris). */
    val baseUrl: String? get() = base?.toString()

    /** Change l'URL racine (chemin de base détecté, ex. `http://hôte:8096/jellyfin`). */
    internal fun rebase(baseUrl: String) {
        base = baseUrl.trimEnd('/').toHttpUrlOrNull() ?: throw RemoteException(RemoteError.InvalidAddress(baseUrl))
    }

    /** Raison d'une réponse illisible ou incomplète, au nom du produit attendu. */
    private val unexpected: RemoteError
        get() = RemoteError.UnexpectedResponse(
            when (flavor) {
                MediaServerFlavor.JELLYFIN -> "Jellyfin"
                MediaServerFlavor.EMBY -> "Emby"
            },
        )

    /** `coerceInputValues` : un `null` reçu pour un champ non nullable prend sa valeur par défaut. */
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    /** Retire ce qui casserait la syntaxe `Clé="valeur"` de l'en-tête (guillemets, virgules, contrôles). */
    private fun headerParam(value: String): String = value.filterNot { it == '"' || it == ',' || it.isISOControl() }

    /**
     * Utilisateur authentifié : Emby l'attend dans `X-Emby-Authorization` (`UserId=…`).
     * Renseigné à l'authentification ou depuis les extras enregistrés.
     */
    @Volatile
    var userId: String? = null

    /**
     * Valeur de l'en-tête d'autorisation : `MediaBrowser Client=…` (Jellyfin, en-tête
     * `Authorization`) ou `Emby UserId=…, Client=…` (format documenté de l'API REST Emby,
     * en-tête `X-Emby-Authorization`).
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
     * Paramètre d'URL portant le jeton, pour les adresses lues par un autre lecteur : Jellyfin 12
     * refuse `api_key` (autorisation héritée désactivée) et accepte `ApiKey` depuis 10.8 ; Emby
     * ne connaît que `api_key`.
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

    /** Construit l'URL en encodant chaque segment : un identifiant ne peut pas sortir de son segment. */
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

    /**
     * Comptes visibles sur l'écran de connexion (`GET /Users/Public`), sans authentification.
     * Les entrées sans nom sont ignorées.
     */
    suspend fun publicUsers(): List<PublicUserDto> {
        val text = http.fetchString(request(url("Users", "Public")).get().build())
        return decode(ListSerializer(PublicUserDto.serializer()), text).filter { it.name.isNotBlank() }
    }

    /** `true` si Quick Connect est activé sur le serveur Jellyfin (`GET /QuickConnect/Enabled`). */
    suspend fun quickConnectEnabled(): Boolean {
        val text = http.fetchString(request(url("QuickConnect", "Enabled")).get().build())
        return decode(Boolean.serializer(), text)
    }

    /**
     * Ouvre une demande Quick Connect (`POST /QuickConnect/Initiate`) ; les serveurs
     * Jellyfin 10.8 n'acceptent que `GET` (405 sur `POST`), d'où le second essai.
     */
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

    /** État de la demande (`GET /QuickConnect/Connect?secret=…`) ; 404 si elle a expiré. */
    suspend fun quickConnectState(secret: String): QuickConnectDto {
        val text = http.fetchString(request(url("QuickConnect", "Connect", query = mapOf("secret" to secret))).get().build())
        return decode(QuickConnectDto.serializer(), text)
    }

    /** Échange une demande approuvée contre un jeton (`POST /Users/AuthenticateWithQuickConnect`). */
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
     * Recale le client sur l'URL qui expose l'API : `""` si l'URL actuelle convient, sinon le
     * premier chemin de [candidates] qui répond (client recalé dessus), ou `null` si aucun.
     * Une erreur réseau ou un accès refusé est propagé (voir [isServer]) : `null` signifie
     * seulement qu'aucune URL n'expose l'API.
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

    suspend fun sessions(userId: String? = null): List<SessionDto> {
        val query = if (userId != null) mapOf("ControllableByUserId" to userId) else emptyMap()
        val text = http.fetchString(request(url("Sessions", query = query)).get().build())
        return decode(ListSerializer(SessionDto.serializer()), text)
    }

    /** Commande de lecture : `PlayPause`, `Stop`, `NextTrack`, `Seek`… */
    suspend fun playstate(sessionId: String, command: String, seekPositionTicks: Long? = null) {
        val query = seekPositionTicks?.let { mapOf("seekPositionTicks" to it.coerceAtLeast(0).toString()) } ?: emptyMap()
        http.fetchString(request(url("Sessions", sessionId, "Playing", command, query = query)).post(EMPTY_BODY).build())
    }

    /** Commande générale : `MoveUp`, `Select`, `GoHome`, `VolumeUp`… */
    suspend fun generalCommand(sessionId: String, name: String, arguments: Map<String, String> = emptyMap()) {
        val body = buildJsonObject {
            put("Name", name)
            putJsonObject("Arguments") { arguments.forEach { (k, v) -> put(k, v) } }
        }.toString()
        http.fetchString(request(url("Sessions", sessionId, "Command")).post(body.toRequestBody(JSON_MEDIA_TYPE)).build())
    }

    /**
     * Lance ou met en file des éléments sur la session (`POST /Sessions/{id}/Playing`) ;
     * [playCommand] : `PlayNow`, `PlayNext` ou `PlayLast`. Les identifiants sont séparés par
     * des virgules (forme acceptée par Jellyfin et Emby). [startPositionTicks] : reprise à cette position.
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

    /** Affiche un message sur l'écran de la session (`POST /Sessions/{id}/Message`). */
    suspend fun sendMessage(sessionId: String, header: String, text: String, timeoutMs: Long) {
        val body = buildJsonObject {
            put("Header", header)
            put("Text", text)
            put("TimeoutMs", timeoutMs)
        }.toString()
        http.fetchString(request(url("Sessions", sessionId, "Message")).post(body.toRequestBody(JSON_MEDIA_TYPE)).build())
    }

    /** Analyse de toutes les bibliothèques (`POST /Library/Refresh`, réservé aux administrateurs). */
    suspend fun refreshLibrary() {
        http.fetchString(request(url("Library", "Refresh")).post(EMPTY_BODY).build())
    }

    /**
     * Vues (bibliothèques racines) de l'utilisateur. Jellyfin récent n'expose plus que
     * `GET /UserViews?userId=…` ; Emby conserve `GET /Users/{userId}/Views`.
     */
    suspend fun userViews(userId: String): List<ItemDto> {
        val target = when (flavor) {
            MediaServerFlavor.JELLYFIN -> url("UserViews", query = mapOf("userId" to userId))
            MediaServerFlavor.EMBY -> url("Users", userId, "Views")
        }
        return decode(ItemsResultDto.serializer(), http.fetchString(request(target).get().build())).items
    }

    /**
     * Recherche d'éléments : `GET /Items?userId=…` (Jellyfin récent) ou
     * `GET /Users/{userId}/Items` (Emby), avec les paramètres [query] (`ParentId`, `Ids`…).
     */
    suspend fun items(userId: String, query: Map<String, String>): ItemsResultDto {
        val target = when (flavor) {
            MediaServerFlavor.JELLYFIN -> url("Items", query = mapOf("userId" to userId) + query)
            MediaServerFlavor.EMBY -> url("Users", userId, "Items", query = query)
        }
        return decode(ItemsResultDto.serializer(), http.fetchString(request(target).get().build()))
    }

    /** Détail d'un élément (pistes comprises) : `GET /Items/{id}?userId=…` ou `GET /Users/{userId}/Items/{id}`. */
    suspend fun item(userId: String, itemId: String): ItemDto {
        val target = when (flavor) {
            MediaServerFlavor.JELLYFIN -> url("Items", itemId, query = mapOf("userId" to userId))
            MediaServerFlavor.EMBY -> url("Users", userId, "Items", itemId)
        }
        return decode(ItemDto.serializer(), http.fetchString(request(target).get().build()))
    }

    /** Nom du paramètre d'utilisateur des routes `/Shows` et `/Artists` (insensible à la casse côté serveur). */
    private fun userParam() = if (flavor == MediaServerFlavor.EMBY) "UserId" else "userId"

    /** Saisons d'une série : `GET /Shows/{seriesId}/Seasons?userId=…` (Jellyfin et Emby). */
    suspend fun seasons(userId: String, seriesId: String, query: Map<String, String> = emptyMap()): ItemsResultDto {
        val target = url("Shows", seriesId, "Seasons", query = mapOf(userParam() to userId) + query)
        return decode(ItemsResultDto.serializer(), http.fetchString(request(target).get().build()))
    }

    /**
     * Épisodes d'une saison, triés par le serveur dans l'ordre de diffusion :
     * `GET /Shows/{seriesId}/Episodes?seasonId=…&userId=…` (Jellyfin et Emby).
     */
    suspend fun episodes(userId: String, seriesId: String, seasonId: String, query: Map<String, String> = emptyMap()): ItemsResultDto {
        val params = mapOf(userParam() to userId, "seasonId" to seasonId) + query
        val target = url("Shows", seriesId, "Episodes", query = params)
        return decode(ItemsResultDto.serializer(), http.fetchString(request(target).get().build()))
    }

    /**
     * Artistes : `GET /Artists?searchTerm=…&userId=…`. Les éléments `MusicArtist` ne sont pas
     * rattachés aux bibliothèques de l'utilisateur, `/Items` ne les renvoie donc pas toujours.
     */
    suspend fun artists(userId: String, query: Map<String, String>): ItemsResultDto {
        val target = url("Artists", query = mapOf(userParam() to userId) + query)
        return decode(ItemsResultDto.serializer(), http.fetchString(request(target).get().build()))
    }

    /**
     * Image d'un élément : `GET /Items/{id}/Images/{type}?maxWidth=…&quality=…&tag=…`, avec
     * l'en-tête d'authentification habituel (aucun jeton dans l'URL). La réponse doit venir du
     * même hôte que l'API (redirection vers un autre hôte refusée) et ne pas dépasser
     * [maxBytes] octets (lus au plus `maxBytes + 1`). 404 : `null`.
     */
    suspend fun image(itemId: String, type: String, tag: String?, maxWidth: Int, quality: Int, maxBytes: Long): ByteArray? {
        val query = buildMap {
            put("maxWidth", maxWidth.toString())
            put("quality", quality.toString())
            tag?.let { put("tag", it) }
        }
        val target = url("Items", itemId, "Images", type, query = query)
        val request = request(target).header("Accept", "image/*").get().build()
        val response = try {
            http.newCall(request).await()
        } catch (e: RedirectRefusedException) {
            throw RemoteException(RemoteError.RedirectRefused, e)
        } catch (e: IOException) {
            // Même classement que fetchString : TLS refusé, délai dépassé ou injoignable.
            throw RemoteException(connectionFailure(e, target.host), e)
        }
        response.use {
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
     * `true` si [rootUrl] (par défaut l'URL courante) expose l'API publique du serveur :
     * `GET …/System/Info/Public` renvoie un objet JSON portant un `Id`. Une redirection vers
     * l'interface web (chemin de base mal réglé), une page HTML, un corps démesuré ou un statut
     * d'échec autre qu'un refus d'accès donnent `false`.
     *
     * Les échecs qui ne disent rien du chemin sont propagés plutôt que pris pour « pas un
     * serveur » (ce qui conduirait à réclamer à tort un chemin de base) : réseau injoignable,
     * délai dépassé, TLS, redirection refusée ([RemoteException]) et accès refusé (401/403,
     * [HttpStatusException]).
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

    /** Informations publiques du serveur (nom, version, produit) à l'URL courante. */
    suspend fun publicInfo(): PublicInfoDto {
        val text = http.fetchString(request(url("System", "Info", "Public")).get().build())
        val info = decode(PublicInfoDto.serializer(), text)
        if (info.id.isBlank()) throw RemoteException(unexpected)
        return info
    }

    suspend fun requireToken(): String = accessToken ?: throw RemoteException(RemoteError.SessionExpired)

    override fun toString() = "MediaServerClient(baseUrl=$baseUrl, flavor=$flavor, token=${if (accessToken == null) "null" else "***"})"

    companion object {
        /** Chemins de base usuels quand le serveur est publié derrière un proxy (« URL de base »). */
        val DEFAULT_BASE_PATHS = listOf("/jellyfin", "/emby")
    }
}
