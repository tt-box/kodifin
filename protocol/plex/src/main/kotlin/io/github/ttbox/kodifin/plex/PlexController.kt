package io.github.ttbox.kodifin.plex

import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.HttpStatusException
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.LocalNetwork
import io.github.ttbox.kodifin.model.PinnedDns
import io.github.ttbox.kodifin.model.fetchString
import io.github.ttbox.kodifin.model.requireKey
import io.github.ttbox.kodifin.model.UdpDestination
import io.github.ttbox.kodifin.model.UdpOptions
import io.github.ttbox.kodifin.model.UdpSocketFactory
import io.github.ttbox.kodifin.model.discover
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * API « Remote Control » du lecteur (port 32500). Avec [EXTRA_SCHEME] = `https`, la vérification du certificat relève du client [http].
 */
class PlexController(
    override val device: Device,
    private val http: OkHttpClient,
    private val identity: PlexIdentity,
    /** Décide de l'envoi du jeton ; par défaut celui du client [http], qui servira à la connexion. */
    private val dns: Dns = http.dns,
    /** Remplaçable dans les tests. */
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : RemoteController {

    override val capabilities = setOf(Capability.NAVIGATION, Capability.PLAYBACK, Capability.VOLUME, Capability.SEEK)
    override val supportedKeys = COMMANDS.keys + setOf(RemoteKey.VOLUME_UP, RemoteKey.VOLUME_DOWN)

    private val base: HttpUrl? = baseUrl(device).toHttpUrlOrNull()
    private val commandId = AtomicInteger(0)

    /** 0–100, avec l'instant où il a été lu ou fixé. */
    @Volatile
    private var knownVolume: Pair<Int, TimeMark>? = null

    /** Après une frise illisible, aucune relecture avant cet instant. */
    @Volatile
    private var timelineRetry: TimeMark? = null

    /** Média piloté (`video`, `music`, `photo`) et instant où le relire. */
    @Volatile
    private var knownType: Pair<String, TimeMark>? = null

    /** Résolu par [connect] s'il n'est pas dans les extras. */
    @Volatile
    private var targetClientId: String? = device.extras[EXTRA_CLIENT_ID]
        // Identifiant `PLEX:<id>` issu de GDM ; un identifiant manuel `PLEX:hôte:port` n'en est pas un.
        ?: device.id.takeIf { it.startsWith("PLEX:") }?.removePrefix("PLEX:")?.takeIf { it.isNotBlank() && ':' !in it }

    /** Transmis uniquement à un lecteur local (voir [request]). */
    private val token: String? = device.extras[EXTRA_TOKEN]?.ifBlank { null }

    /**
     * Le jeton n'est joint que si l'hôte EFFECTIF est local, même en HTTPS (un certificat auto-signé n'authentifie
     * pas l'hôte). Un nom DNS n'est jugé local qu'après résolution vers des adresses toutes privées, et la connexion
     * est ÉPINGLÉE sur ces adresses ([PinnedDns]) : pas de DNS rebinding vers un hôte public.
     */
    private suspend fun get(url: HttpUrl, accept: String? = null, timeout: Duration? = null): String {
        val builder = identity.apply(Request.Builder().url(url))
        targetClientId?.let {
            if (!isHeaderValue(it)) throw RemoteException(RemoteError.UnexpectedResponse("Plex"))
            builder.header("X-Plex-Target-Client-Identifier", it)
        }
        accept?.let { builder.header("Accept", it) }
        var client = http
        if (token != null) {
            val addresses = withContext(Dispatchers.IO) { tokenAddresses(url.host, dns::lookup) }
            if (addresses != null) {
                builder.plexToken(token)
                client = http.newBuilder().dns(PinnedDns(url.host, addresses)).build()
            }
        }
        if (timeout != null) client = client.newBuilder().callTimeout(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS).build()
        return client.fetchString(builder.get().build())
    }

    private fun url(path: String, params: Map<String, String>): HttpUrl {
        val root = base ?: throw RemoteException(RemoteError.InvalidAddress("${device.host}:${device.port}"))
        return root.newBuilder().encodedPath(path).apply {
            params.forEach { (k, v) -> addQueryParameter(k, v) }
            addQueryParameter("commandID", commandId.incrementAndGet().toString())
        }.build()
    }

    internal suspend fun command(path: String, params: Map<String, String> = emptyMap()) {
        get(url(path, params))
    }

    /**
     * `/resources` donne l'identifiant d'un appareil saisi à la main. S'il est déjà connu, l'échange vérifie seulement
     * que le lecteur répond : une erreur HTTP ou une réponse sans `Player` suffit à le prouver.
     */
    override suspend fun connect() {
        val known = targetClientId != null
        val xml = try {
            get(url("/resources", emptyMap()), accept = "application/xml", timeout = CONNECT_TIMEOUT.takeIf { known })
        } catch (e: HttpStatusException) {
            if (known) return
            throw e
        }
        if (known) return
        targetClientId = xmlElements(xml, "Player")
            .firstNotNullOfOrNull { player -> player["machineIdentifier"]?.takeIf { it.isNotBlank() && isHeaderValue(it) } }
            ?: throw RemoteException(RemoteError.UnexpectedResponse("Plex"))
    }

    override suspend fun send(key: RemoteKey) {
        requireKey(key)
        when (key) {
            RemoteKey.VOLUME_UP -> setVolume(currentVolume() + VOLUME_STEP)
            RemoteKey.VOLUME_DOWN -> setVolume(currentVolume() - VOLUME_STEP)
            else -> {
                val path = COMMANDS.getValue(key)
                // Les commandes /player/playback/* exigent le type de média visé.
                val params = if (path.startsWith("/player/playback/")) mapOf("type" to mediaType()) else emptyMap()
                command(path, params)
            }
        }
    }

    /**
     * Le volume mémorisé ne vaut que [VOLUME_CACHE] (appuis rapprochés) : au-delà il est relu sur la frise, sinon le
     * pas suivant partirait d'une valeur périmée. Frise illisible : dernier volume connu, sinon 50.
     */
    private suspend fun currentVolume(): Int {
        val known = knownVolume
        if (known != null && known.second.elapsedNow() < VOLUME_CACHE) return known.first
        return readTimeline()?.let(::parseTimelineVolume) ?: known?.first ?: DEFAULT_VOLUME
    }

    /** Une commande visant une autre frise que celle en lecture peut être ignorée sans erreur. */
    private suspend fun mediaType(): String {
        knownType?.takeIf { it.second.hasNotPassedNow() }?.let { return it.first }
        readTimeline()
        return knownType?.first ?: DEFAULT_MEDIA_TYPE
    }

    /**
     * Frise brute, ou `null` si elle est illisible. Lecture bornée à [TIMELINE_TIMEOUT] et non retentée avant
     * [TIMELINE_RETRY] : un lecteur qui ne publie pas sa frise ne doit pas retarder chaque touche.
     */
    private suspend fun readTimeline(): String? {
        if (timelineRetry?.hasNotPassedNow() == true) return null
        val xml = try {
            get(url("/player/timeline/poll", mapOf("wait" to "0")), accept = "application/xml", timeout = TIMELINE_TIMEOUT)
        } catch (_: RemoteException) {
            null
        }
        val type = if (xml == null) knownType?.first else parseTimelineType(xml)
        timelineRetry = if (xml == null) timeSource.markNow() + TIMELINE_RETRY else null
        knownType = Pair(type ?: DEFAULT_MEDIA_TYPE, timeSource.markNow() + VOLUME_CACHE)
        return xml
    }

    override suspend fun setVolume(percent: Int) {
        val target = percent.coerceIn(0, 100)
        knownVolume = target to timeSource.markNow()
        command("/player/playback/setParameters", mapOf("volume" to target.toString(), "type" to mediaType()))
    }

    override suspend fun seekTo(positionMs: Long) {
        command("/player/playback/seekTo", mapOf("offset" to positionMs.coerceAtLeast(0).toString(), "type" to mediaType()))
    }

    companion object {
        const val EXTRA_TOKEN = "token"
        const val EXTRA_CLIENT_ID = "clientIdentifier"

        /** `https` ou, par défaut, `http`. */
        const val EXTRA_SCHEME = "scheme"
        const val GDM_ADDRESS = "239.0.0.250"
        const val GDM_PLAYER_PORT = 32412
        private const val DEFAULT_MEDIA_TYPE = "video"
        private val MEDIA_TYPES = setOf("video", "music", "photo")
        private const val VOLUME_STEP = 10
        private const val DEFAULT_VOLUME = 50

        /** Avant relecture sur le lecteur. */
        internal val VOLUME_CACHE = 3.seconds

        private val CONNECT_TIMEOUT = 5.seconds
        private val TIMELINE_TIMEOUT = 2.seconds

        /** Nouvel essai après une frise illisible. */
        private val TIMELINE_RETRY = 60.seconds

        val COMMANDS: Map<RemoteKey, String> = mapOf(
            RemoteKey.UP to "/player/navigation/moveUp",
            RemoteKey.DOWN to "/player/navigation/moveDown",
            RemoteKey.LEFT to "/player/navigation/moveLeft",
            RemoteKey.RIGHT to "/player/navigation/moveRight",
            RemoteKey.SELECT to "/player/navigation/select",
            RemoteKey.BACK to "/player/navigation/back",
            RemoteKey.HOME to "/player/navigation/home",
            RemoteKey.MENU to "/player/navigation/contextMenu",
            RemoteKey.INFO to "/player/navigation/toggleOSD",
            RemoteKey.PLAY_PAUSE to "/player/playback/playPause",
            RemoteKey.STOP to "/player/playback/stop",
            RemoteKey.NEXT to "/player/playback/skipNext",
            RemoteKey.PREVIOUS to "/player/playback/skipPrevious",
            RemoteKey.REWIND to "/player/playback/stepBack",
            RemoteKey.FAST_FORWARD to "/player/playback/stepForward",
        )

        internal fun baseUrl(device: Device): String =
            if (device.extras[EXTRA_SCHEME].equals("https", ignoreCase = true)) {
                "https://" + device.baseUrl.removePrefix("http://")
            } else {
                device.baseUrl
            }

        private val ELEMENT = Regex("<(\\w+)\\s([^>]*)>")
        private val ATTRIBUTE = Regex("([\\w:-]+)\\s*=\\s*\"([^\"]*)\"")

        /** Lecture minimale, sans entités ni imbrication. */
        internal fun xmlElements(xml: String, name: String): List<Map<String, String>> =
            ELEMENT.findAll(xml).filter { it.groupValues[1] == name }.map { element ->
                ATTRIBUTE.findAll(element.groupValues[2]).associate { it.groupValues[1] to it.groupValues[2] }
            }.toList()

        /** Type de la frise en lecture, sinon en pause ; `null` si tout est arrêté. */
        internal fun parseTimelineType(xml: String): String? {
            val active = xmlElements(xml, "Timeline")
                .filter { it["type"] in MEDIA_TYPES && it["state"] != null && it["state"] != "stopped" }
            return (active.firstOrNull { it["state"] == "playing" } ?: active.firstOrNull())?.get("type")
        }

        /** Frise active, sinon la première qui en annonce un. */
        internal fun parseTimelineVolume(xml: String): Int? {
            val timelines = xmlElements(xml, "Timeline")
            val active = timelines.filter { it["state"] != null && it["state"] != "stopped" }
            return (active + timelines).firstNotNullOfOrNull { it["volume"]?.toIntOrNull() }?.coerceIn(0, 100)
        }

        /**
         * Toutes locales (boucle comprise), sans croire aucun suffixe sur parole ; `null` : jeton refusé. Voir [LocalNetwork.lanAddresses].
         */
        internal fun tokenAddresses(host: String, resolve: (String) -> List<InetAddress>): List<InetAddress>? =
            LocalNetwork.lanAddresses(host, resolve, allowLoopback = true)

        /** `HTTP/1.0 200 OK` + en-têtes `Clé: valeur`. */
        fun parseGdm(payload: String, address: String): Device? {
            val lines = payload.split("\r\n", "\n")
            if (lines.firstOrNull()?.contains("200 OK") != true) return null
            val headers = lines.drop(1).mapNotNull {
                val i = it.indexOf(':')
                if (i <= 0) null else it.substring(0, i).trim().lowercase() to it.substring(i + 1).trim()
            }.toMap()
            if (headers["content-type"]?.contains("player") != true) return null
            val id = headers["resource-identifier"]?.takeIf { it.isNotBlank() && isHeaderValue(it) } ?: return null
            return Device(
                id = "PLEX:$id",
                name = headers["name"]?.ifBlank { null } ?: "Plex",
                kind = DeviceKind.PLEX,
                host = address,
                port = headers["port"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: DeviceKind.PLEX.defaultPort,
                extras = mapOf(EXTRA_CLIENT_ID to id),
            )
        }

        /** Multicast et diffusion ; l'échec d'une destination n'empêche pas l'autre. */
        suspend fun discover(
            timeoutMs: Int = 2_000,
            sockets: UdpSocketFactory = UdpSocketFactory.Default,
            timeSource: TimeSource = TimeSource.Monotonic,
        ): List<Device> = sockets.discover(
            options = UdpOptions(broadcast = true),
            destinations = listOf(UdpDestination(GDM_ADDRESS, GDM_PLAYER_PORT), UdpDestination("255.255.255.255", GDM_PLAYER_PORT)),
            payload = "M-SEARCH * HTTP/1.0\r\n\r\n".toByteArray(Charsets.US_ASCII),
            timeoutMs = timeoutMs.toLong(),
            timeSource = timeSource,
        ) { datagram ->
            val source = datagram.sourceAddress ?: return@discover null
            parseGdm(datagram.text(), source)?.let { it.id to it }
        }
    }
}
