package io.github.ttbox.kodifin.upnp

import io.github.ttbox.kodifin.model.TransferableMedia
import io.github.ttbox.kodifin.model.SupportsTransferOut
import io.github.ttbox.kodifin.model.fetchImage
import io.github.ttbox.kodifin.model.HostResolver
import io.github.ttbox.kodifin.model.SYSTEM_HOST_RESOLVER
import io.github.ttbox.kodifin.model.SupportsSeekStep
import io.github.ttbox.kodifin.model.SupportsPlayMode
import io.github.ttbox.kodifin.model.SupportsMediaDetails
import io.github.ttbox.kodifin.model.SupportsImages
import io.github.ttbox.kodifin.model.RepeatMode
import io.github.ttbox.kodifin.model.MediaDetails
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.ControlFeature
import io.github.ttbox.kodifin.model.DeclaresAvailability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.MediaTypes
import io.github.ttbox.kodifin.model.PlaybackState
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.UnsupportedAction
import io.github.ttbox.kodifin.model.UnsupportedActionException
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.fetchString
import io.github.ttbox.kodifin.model.formatHms
import io.github.ttbox.kodifin.model.parseHms
import io.github.ttbox.kodifin.model.parseHmsOrNull
import io.github.ttbox.kodifin.model.requireKey
import io.github.ttbox.kodifin.model.SsdpResponse
import io.github.ttbox.kodifin.model.canonicalHost
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xml.sax.SAXException
import java.io.IOException

/** Téléviseurs, enceintes, Kodi en mode DLNA… */
class UpnpRendererController(
    override val device: Device,
    private val http: OkHttpClient,
    private val soap: SoapClient = SoapClient(http),
    private val pollIntervalMs: Long = 1_000,
    /** Politique de [fetchImage] ; injectable pour les tests. */
    private val resolve: HostResolver = SYSTEM_HOST_RESOLVER,
) : RemoteController, SupportsMediaDetails, SupportsPlayMode, SupportsSeekStep, SupportsImages, SupportsTransferOut,
    DeclaresAvailability {

    override val capabilities = setOf(
        Capability.PLAYBACK, Capability.VOLUME, Capability.SEEK, Capability.PLAY_URL, Capability.NOW_PLAYING,
    )
    override val supportedKeys = setOf(
        RemoteKey.PLAY_PAUSE, RemoteKey.STOP, RemoteKey.NEXT, RemoteKey.PREVIOUS,
        RemoteKey.VOLUME_UP, RemoteKey.VOLUME_DOWN, RemoteKey.MUTE,
    )

    private val lock = Mutex()
    private var description: UpnpDeviceDescription? = null

    private suspend fun describe(): UpnpDeviceDescription = lock.withLock {
        description ?: run {
            val location = device.extras[EXTRA_LOCATION] ?: throw RemoteException(RemoteError.UnexpectedResponse("UPnP"))
            val request = runCatching { Request.Builder().url(location).build() }
                .getOrElse { throw RemoteException(RemoteError.InvalidAddress(location), it) }
            // Une location importée ou modifiée pourrait viser un autre hôte, voire Internet : seul l'appareil est contacté.
            if (request.url.host != canonicalHost(device.host)) throw RemoteException(RemoteError.InvalidAddress(location))
            val xml = http.fetchString(request)
            val parsed = try {
                UpnpXml.parseDescription(xml, location)
            } catch (e: SAXException) {
                throw RemoteException(RemoteError.UnexpectedResponse("UPnP"), e)
            } catch (e: IOException) {
                throw RemoteException(RemoteError.UnexpectedResponse("UPnP"), e)
            }
            parsed.also { description = it }
        }
    }

    /** Lue dans le SCPD de RenderingControl. */
    @Volatile
    private var volumeRange: VolumeRange? = null

    /**
     * `InstanceID` = 0 : instance par défaut réservée par UPnP AV ; les autres n'existent que via
     * `PrepareForConnection`, que les renderers grand public n'exposent pratiquement jamais.
     */
    private suspend fun avTransport(action: String, vararg args: Pair<String, String>): Map<String, String> {
        val service = describe().service(UpnpXml.AV_TRANSPORT) ?: throw RemoteException(RemoteError.UnexpectedResponse("UPnP"))
        return soap.invoke(service.controlUrl, service.serviceType, action, listOf("InstanceID" to INSTANCE_ID) + args)
    }

    /** Instance 0 et canal `Master`. */
    private suspend fun rendering(action: String, vararg args: Pair<String, String>): Map<String, String> {
        val service = describe().service(UpnpXml.RENDERING_CONTROL) ?: throw RemoteException(RemoteError.UnexpectedResponse("UPnP"))
        return soap.invoke(
            service.controlUrl,
            service.serviceType,
            action,
            listOf("InstanceID" to INSTANCE_ID, "Channel" to "Master") + args,
        )
    }

    /**
     * Lue une fois ; SCPD ou plage absents, incohérents ou en erreur : 0–100, mémorisé aussi (sinon relu à chaque sondage).
     */
    private suspend fun volumeRange(): VolumeRange {
        volumeRange?.let { return it }
        val range = scpd(UpnpXml.RENDERING_CONTROL)
            ?.let { runCatching { UpnpXml.parseVolumeRange(it) }.getOrNull() }
            ?: VolumeRange.DEFAULT
        volumeRange = range
        return range
    }

    /** `null` s'il n'est pas annoncé ou pas lisible. */
    private suspend fun scpd(prefix: String): String? {
        val url = describe().service(prefix)?.scpdUrl ?: return null
        val request = runCatching { Request.Builder().url(url).build() }.getOrNull() ?: return null
        return try {
            http.fetchString(request)
        } catch (_: RemoteException) {
            null
        }
    }

    /** Lues à la connexion ; `null` si inconnues : les fonctions facultatives restent proposées. */
    @Volatile
    private var avTransportActions: Set<String>? = null

    /** Malgré son SCPD. */
    @Volatile
    private var playModeMissing = false

    /** SetPlayMode est facultative dans AVTransport : beaucoup de téléviseurs ne l'ont pas. */
    override fun isAvailable(feature: ControlFeature): Boolean = when (feature) {
        ControlFeature.PLAY_MODE -> !playModeMissing && avTransportActions?.contains(SET_PLAY_MODE) != false
        else -> true
    }

    override suspend fun connect() {
        describe()
        avTransportActions = scpd(UpnpXml.AV_TRANSPORT)
            ?.let { runCatching { UpnpXml.parseActionNames(it) }.getOrNull() }
            ?.takeIf { it.isNotEmpty() }
    }

    override suspend fun send(key: RemoteKey) {
        requireKey(key)
        when (key) {
            RemoteKey.PLAY_PAUSE -> {
                val state = avTransport("GetTransportInfo")["CurrentTransportState"]
                when {
                    state != "PLAYING" -> avTransport("Play", "Speed" to "1")
                    // Pause est facultative dans AVTransport:1 : sans elle, seul Stop interrompt la lecture.
                    avTransportActions?.contains("Pause") == false -> avTransport("Stop")
                    else -> avTransport("Pause")
                }
            }
            RemoteKey.STOP -> avTransport("Stop")
            RemoteKey.NEXT -> avTransport("Next")
            RemoteKey.PREVIOUS -> avTransport("Previous")
            RemoteKey.VOLUME_UP -> setRawVolume(volumeRange().adjust(currentRawVolume(), VOLUME_STEP))
            RemoteKey.VOLUME_DOWN -> setRawVolume(volumeRange().adjust(currentRawVolume(), -VOLUME_STEP))
            RemoteKey.MUTE -> {
                val muted = currentMute() ?: throw RemoteException(RemoteError.UnexpectedResponse("UPnP"))
                rendering("SetMute", "DesiredMute" to if (muted) "0" else "1")
            }
            else -> Unit
        }
    }

    /** Volume brut (unités du renderer) ; une valeur illisible lève une erreur plutôt que de repartir de 0. */
    private suspend fun currentRawVolume(): Int = rendering("GetVolume")["CurrentVolume"]?.trim()?.toIntOrNull()
        ?: throw RemoteException(RemoteError.UnexpectedResponse("UPnP"))

    private suspend fun currentVolume(): Int = volumeRange().toPercent(currentRawVolume())

    private suspend fun currentMute(): Boolean? = parseUpnpBoolean(rendering("GetMute")["CurrentMute"])

    private suspend fun setRawVolume(raw: Int) {
        rendering("SetVolume", "DesiredVolume" to raw.toString())
    }

    /** Converti dans la plage `Volume` du renderer. */
    override suspend fun setVolume(percent: Int) {
        setRawVolume(volumeRange().fromPercent(percent))
    }

    override suspend fun seekTo(positionMs: Long) {
        avTransport("Seek", "Unit" to "REL_TIME", "Target" to formatHms(positionMs.coerceAtLeast(0)))
    }

    /** Une position illisible lève une erreur plutôt que de sauter depuis le début. */
    override suspend fun seekBy(deltaMs: Long) {
        val position = avTransport("GetPositionInfo")
        val duration = parseHms(position["TrackDuration"])
        val current = parseHmsOrNull(position["RelTime"]) ?: throw RemoteException(RemoteError.UnexpectedResponse("UPnP"))
        val target = current + deltaMs
        seekTo(if (duration > 0) target.coerceAtMost(duration - 1_000) else target)
    }

    override suspend fun mediaDetails(): MediaDetails {
        val playing = avTransport("GetTransportInfo")["CurrentTransportState"] == "PLAYING"
        // GetTransportSettings est obligatoire selon UPnP AV, mais des renderers l'omettent.
        val mode = try {
            avTransport("GetTransportSettings")["PlayMode"]?.trim()?.uppercase()
        } catch (_: RemoteException) {
            null
        }
        return MediaDetails(
            repeat = when (mode) {
                null -> null
                "REPEAT_ONE" -> RepeatMode.ONE
                "REPEAT_ALL" -> RepeatMode.ALL
                else -> RepeatMode.OFF
            },
            shuffle = mode?.let { it == "SHUFFLE" || it == "RANDOM" },
            speed = if (playing) 1 else 0,
        )
    }

    override suspend fun setRepeat(mode: RepeatMode) = setPlayMode(
        when (mode) {
            RepeatMode.OFF -> "NORMAL"
            RepeatMode.ONE -> "REPEAT_ONE"
            RepeatMode.ALL -> "REPEAT_ALL"
        },
    )

    override suspend fun setShuffle(enabled: Boolean) = setPlayMode(if (enabled) "SHUFFLE" else "NORMAL")

    private suspend fun setPlayMode(mode: String) {
        try {
            avTransport(SET_PLAY_MODE, "NewPlayMode" to mode)
        } catch (e: UpnpSoapFault) {
            // 712 (mode refusé) ne vise que ce mode ; 401 et 602 disent que l'action n'existe pas.
            if (e.errorCode == "401" || e.errorCode == "602") playModeMissing = true
            throw UnsupportedActionException(UnsupportedAction.PlayMode, device.kind, e)
        }
    }

    /** `GetMediaInfo` → CurrentURI, si c'est une adresse HTTP. */
    override suspend fun currentMedia(): TransferableMedia? {
        val info = avTransport("GetMediaInfo")
        val uri = info["CurrentURI"]?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: return null
        val position = avTransport("GetPositionInfo")
        val title = listOf(position["TrackMetaData"], info["CurrentURIMetaData"])
            .firstNotNullOfOrNull { metadata -> metadata?.let(::didlInfo)?.title }
        return TransferableMedia(uri, title, positionMs = parseHms(position["RelTime"]))
    }

    /**
     * `upnp:albumArtURI`, sans authentification, seulement depuis le renderer ou un hôte du réseau local (NAS) :
     * une adresse publique n'est jamais contactée, `null`.
     */
    override suspend fun image(imageKey: String, maxWidth: Int): ByteArray? =
        http.fetchImage(imageKey, device.host, resolve = resolve)

    /** Métadonnées minimales pour les renderers capricieux. */
    private val alternativeDidl: Boolean
        get() = device.extras[EXTRA_ALT_DIDL]?.trim().equals("true", ignoreCase = true)

    override suspend fun playUrl(url: String, title: String?) {
        if (alternativeDidl) {
            try {
                setUri(url, didlMetadataAlternative(url, title))
            } catch (_: UpnpSoapFault) {
                // Certains renderers refusent toute métadonnée qu'ils ne savent pas analyser :
                // nouvel essai avec CurrentURIMetaData vide (autorisé par UPnP AV).
                setUri(url, "")
            }
        } else {
            setUri(url, didlMetadata(url, title))
        }
        avTransport("Play", "Speed" to "1")
    }

    private suspend fun setUri(url: String, metadata: String) {
        avTransport("SetAVTransportURI", "CurrentURI" to url, "CurrentURIMetaData" to metadata)
    }

    /** Volume et sourdine facultatifs ; une erreur AVTransport termine le flux par une [RemoteException]. */
    override fun playbackState(): Flow<PlaybackState> = flow {
        while (true) {
            val transport = avTransport("GetTransportInfo")
            val position = avTransport("GetPositionInfo")
            val volume = try { currentVolume() } catch (_: RemoteException) { null }
            val muted = try { currentMute() } catch (_: RemoteException) { null }
            val meta = position["TrackMetaData"]?.let(::didlInfo)
            emit(
                PlaybackState(
                    title = meta?.title,
                    artist = meta?.artist,
                    album = meta?.album,
                    artworkKey = meta?.artUrl,
                    isPlaying = transport["CurrentTransportState"] == "PLAYING",
                    positionMs = parseHms(position["RelTime"]),
                    durationMs = parseHms(position["TrackDuration"]),
                    volumePercent = volume,
                    muted = muted ?: false,
                ),
            )
            delay(pollIntervalMs)
        }
    }

    companion object {
        const val EXTRA_LOCATION = "location"

        /** Repérage des renderers BubbleUPnP Server. */
        const val EXTRA_MANUFACTURER = "upnp_manufacturer"
        const val EXTRA_MODEL = "upnp_model"

        /** Chromecast ou autre lecteur présenté en DLNA ; repéré au fabricant, au modèle ou au nom. */
        fun isBubbleUpnpServer(device: Device): Boolean =
            device.kind == DeviceKind.UPNP_RENDERER &&
                listOfNotNull(device.extras[EXTRA_MANUFACTURER], device.extras[EXTRA_MODEL], device.name)
                    .any { it.contains("bubbleupnp", ignoreCase = true) }

        /** Valeur `true`. */
        const val EXTRA_ALT_DIDL = "upnp_alt_didl"
        /** En pourcentage de la plage. */
        private const val VOLUME_STEP = 5

        private const val INSTANCE_ID = "0"

        private const val SET_PLAY_MODE = "SetPlayMode"

        /** Le résultat est échappé une seconde fois dans l'enveloppe SOAP. */
        fun didlMetadata(url: String, title: String?): String {
            val mime = guessMime(url)
            val upnpClass = when {
                mime.startsWith("audio") -> "object.item.audioItem.musicTrack"
                mime.startsWith("image") -> "object.item.imageItem.photo"
                else -> "object.item.videoItem"
            }
            return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
                "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
                "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
                "<item id=\"0\" parentID=\"-1\" restricted=\"1\">" +
                "<dc:title>${xmlEscape(title ?: MediaTypes.titleOf(url))}</dc:title>" +
                "<upnp:class>$upnpClass</upnp:class>" +
                "<res protocolInfo=\"http-get:*:$mime:*\">${xmlEscape(url)}</res>" +
                "</item></DIDL-Lite>"
        }

        /**
         * protocolInfo générique `http-get:*:*:*` (ni MIME ni `DLNA.ORG_*`), identifiants neutres ; la classe UPnP reste
         * déduite de l'extension pour que le renderer choisisse le bon lecteur.
         */
        fun didlMetadataAlternative(url: String, title: String?): String {
            val mime = guessMime(url)
            val upnpClass = when {
                mime.startsWith("audio") -> "object.item.audioItem"
                mime.startsWith("image") -> "object.item.imageItem"
                else -> "object.item.videoItem"
            }
            return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
                "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
                "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
                "<item id=\"1\" parentID=\"0\" restricted=\"1\">" +
                "<dc:title>${xmlEscape(title ?: MediaTypes.titleOf(url))}</dc:title>" +
                "<upnp:class>$upnpClass</upnp:class>" +
                "<res protocolInfo=\"http-get:*:*:*\">${xmlEscape(url)}</res>" +
                "</item></DIDL-Lite>"
        }

        fun guessMime(url: String): String = MediaTypes.forUrl(url) ?: "video/mp4"

        /** UDA 1.1 : « 0 », « 1 », « false », « true », « no », « yes ». */
        internal fun parseUpnpBoolean(value: String?): Boolean? = when (value?.trim()?.lowercase()) {
            "1", "true", "yes" -> true
            "0", "false", "no" -> false
            else -> null
        }

        /** `null` si absentes ou illisibles. */
        internal fun didlInfo(metadata: String): DidlInfo? = runCatching {
            if (metadata.isBlank() || metadata == "NOT_IMPLEMENTED") return null
            with(UpnpXml) {
                val root = UpnpXml.parseDocument(metadata)
                fun text(name: String) = root.find(name)?.textContent?.trim()?.ifEmpty { null }
                DidlInfo(
                    title = text("title"),
                    artist = text("artist") ?: text("creator"),
                    album = text("album"),
                    artUrl = text("albumArtURI")?.takeIf { it.startsWith("http://") || it.startsWith("https://") },
                )
            }
        }.getOrNull()

        /** `null` si LOCATION est invalide. */
        fun deviceFrom(response: SsdpResponse, description: UpnpDeviceDescription): Device? {
            val url = response.location?.toHttpUrlOrNull() ?: return null
            return Device(
                id = "UPNP:${description.udn.ifEmpty { response.usn ?: url.toString() }}",
                name = description.friendlyName,
                kind = DeviceKind.UPNP_RENDERER,
                host = url.host,
                port = url.port,
                extras = buildMap {
                    put(EXTRA_LOCATION, url.toString())
                    description.manufacturer?.takeIf { it.isNotBlank() }?.let { put(EXTRA_MANUFACTURER, it.take(80)) }
                    description.modelName?.takeIf { it.isNotBlank() }?.let { put(EXTRA_MODEL, it.take(80)) }
                },
            )
        }
    }
}

data class DidlInfo(val title: String?, val artist: String?, val album: String?, val artUrl: String?)
