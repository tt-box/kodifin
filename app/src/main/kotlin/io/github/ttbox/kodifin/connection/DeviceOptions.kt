package io.github.ttbox.kodifin.connection

import androidx.annotation.StringRes
import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.mediaserver.MediaServerController
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.DEFAULT_CONNECT_TIMEOUT_S
import io.github.ttbox.kodifin.model.InsecureTls
import io.github.ttbox.kodifin.model.MAX_CONNECT_TIMEOUT_S
import io.github.ttbox.kodifin.model.MIN_CONNECT_TIMEOUT_S
import io.github.ttbox.kodifin.plex.PlexController
import io.github.ttbox.kodifin.text.UiText

enum class ConnectionMode(@param:StringRes val labelRes: Int) {
    HTTP(R.string.sys_connection_mode_http),
    HTTPS(R.string.sys_connection_mode_https),

    /** Certificat auto-signé accepté sans vérification (choix explicite, risque d'interception). */
    HTTPS_INSECURE(R.string.sys_connection_mode_https_insecure),
    ;

    val text: UiText get() = UiText.Res(labelRes)

    val secure: Boolean get() = this != HTTP
}

/** Valeurs textuelles telles que saisies ; stockées dans [Device.extras] par [DeviceOptions.apply]. */
data class AdvancedOptions(
    val mode: ConnectionMode = ConnectionMode.HTTP,
    /** Secondes (1 à 60). */
    val timeoutS: String = DEFAULT_CONNECT_TIMEOUT_S.toString(),
    val wifiOnly: Boolean = false,
    /** Un SSID par ligne ; vide = tous. */
    val wifiSsids: String = "",
    val kodiEventServer: Boolean = false,
    val kodiEventServerPort: String = DeviceOptions.DEFAULT_KODI_EVENTSERVER_PORT.toString(),
    /** UPnP/DLNA : métadonnées DIDL-Lite alternatives pour les renderers capricieux. */
    val upnpAltDidl: Boolean = false,
    val kodiWebSocket: Boolean = false,
    val kodiWebSocketPort: String = DeviceOptions.DEFAULT_KODI_WS_PORT.toString(),
    /** Vide = désactivé. */
    val wolMac: String = "",
    val wolBroadcast: String = DeviceOptions.DEFAULT_BROADCAST,
    val wolPort: String = DeviceOptions.DEFAULT_WOL_PORT.toString(),
    /** À l'ouverture demandée par l'utilisateur, puis patiente pendant le démarrage. */
    val wolAuto: Boolean = false,
    /** « URL de base » du serveur, ex. `/jellyfin`. */
    val basePath: String = "",
    /** Empreinte SHA-256 du certificat accepté en mode non vérifié, vide si aucune. Ce n'est pas un secret. */
    val tlsPin: String = "",
    /** `clientIdentifier` du lecteur ciblé, vide = résolu à la connexion. */
    val plexClientId: String = "",
) {
    val https: Boolean get() = mode.secure
}

data class WakeTarget(val mac: ByteArray, val broadcast: String, val port: Int) {
    override fun equals(other: Any?) =
        other is WakeTarget && mac.contentEquals(other.mac) && broadcast == other.broadcast && port == other.port

    override fun hashCode() = (mac.contentHashCode() * 31 + broadcast.hashCode()) * 31 + port
}

object DeviceOptions {
    /** Même clé que la découverte Jellyfin/Emby (`MediaServerDiscovery.EXTRA_SCHEME`). */
    const val SCHEME = "scheme"
    /** `"true"` : certificat TLS non vérifié (avec [SCHEME] = `https`). */
    const val TLS_INSECURE = "tls_insecure"

    /**
     * Empreinte SHA-256 (`AB:CD:…`) du certificat FEUILLE accepté en mode non vérifié. Certificat plutôt que
     * SPKI : c'est l'empreinte qu'affichent le test de connexion, `openssl x509 -fingerprint -sha256` et les
     * navigateurs ; en contrepartie, un certificat régénéré impose de refaire confiance. Exportable.
     */
    const val TLS_PIN = "tls_pin"
    const val TIMEOUT = "timeout_s"
    const val WIFI_ONLY = "wifi_only"
    const val WIFI_SSIDS = "wifi_ssids"
    const val KODI_EVENTSERVER = "kodi_eventserver"
    const val KODI_EVENTSERVER_PORT = "kodi_eventserver_port"
    const val UPNP_ALT_DIDL = "upnp_alt_didl"
    const val KODI_WEBSOCKET = "kodi_ws"
    const val KODI_WEBSOCKET_PORT = "kodi_ws_port"
    const val WOL_MAC = "wol_mac"
    const val WOL_BROADCAST = "wol_broadcast"
    const val WOL_PORT = "wol_port"
    const val WOL_AUTO = "wol_auto"
    const val BASE_PATH = MediaServerController.EXTRA_BASE_PATH
    const val PLEX_CLIENT_ID = PlexController.EXTRA_CLIENT_ID

    const val DEFAULT_KODI_WS_PORT = 9090
    const val DEFAULT_KODI_EVENTSERVER_PORT = 9777
    /** Un SSID fait au plus 32 octets. */
    private const val MAX_SSID_BYTES = 32
    const val DEFAULT_WOL_PORT = 9
    const val DEFAULT_BROADCAST = "255.255.255.255"

    private val KEYS = setOf(
        SCHEME, TLS_INSECURE, TIMEOUT, WIFI_ONLY, WIFI_SSIDS, KODI_EVENTSERVER, KODI_EVENTSERVER_PORT, UPNP_ALT_DIDL,
        KODI_WEBSOCKET, KODI_WEBSOCKET_PORT, WOL_MAC, WOL_BROADCAST, WOL_PORT, WOL_AUTO, BASE_PATH, TLS_PIN,
        PLEX_CLIENT_ID,
    )
    private val IPV4 = Regex("""^(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)(\.(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)){3}$""")

    /**
     * Pas Plex : l'API du lecteur (port 32500) ne parle pas HTTPS en pratique ; un `scheme=https`
     * enregistré pour Plex est toutefois reconduit ([readsHttps]).
     */
    fun supportsHttps(kind: DeviceKind) =
        kind == DeviceKind.KODI || kind == DeviceKind.JELLYFIN || kind == DeviceKind.EMBY

    fun readsHttps(kind: DeviceKind) = supportsHttps(kind) || kind == DeviceKind.PLEX

    fun supportsPlexOptions(kind: DeviceKind) = kind == DeviceKind.PLEX

    /** Chromecast passe par le SDK Cast : ni délai ni restriction réseau propres. */
    fun supportsTimeout(kind: DeviceKind) = kind != DeviceKind.CHROMECAST
    fun supportsNetworkRestriction(kind: DeviceKind) = kind != DeviceKind.CHROMECAST
    fun supportsEventServer(kind: DeviceKind) = kind == DeviceKind.KODI
    fun supportsAltDidl(kind: DeviceKind) = kind == DeviceKind.UPNP_RENDERER
    fun supportsWebSocket(kind: DeviceKind) = kind == DeviceKind.KODI
    fun supportsBasePath(kind: DeviceKind) = kind == DeviceKind.JELLYFIN || kind == DeviceKind.EMBY

    /** Chromecast se réveille par le réseau Cast ; tous les autres peuvent être une machine à allumer. */
    fun supportsWakeOnLan(kind: DeviceKind) = kind != DeviceKind.CHROMECAST

    fun read(device: Device?): AdvancedOptions {
        val e = device?.extras ?: return AdvancedOptions()
        return AdvancedOptions(
            mode = connectionMode(device),
            timeoutS = timeoutSeconds(device).toString(),
            wifiOnly = e[WIFI_ONLY] == "true",
            wifiSsids = parseSsids(e[WIFI_SSIDS].orEmpty()).joinToString("\n"),
            kodiEventServer = e[KODI_EVENTSERVER] == "true",
            kodiEventServerPort = e[KODI_EVENTSERVER_PORT] ?: DEFAULT_KODI_EVENTSERVER_PORT.toString(),
            upnpAltDidl = e[UPNP_ALT_DIDL] == "true",
            kodiWebSocket = e[KODI_WEBSOCKET] == "true",
            kodiWebSocketPort = e[KODI_WEBSOCKET_PORT] ?: DEFAULT_KODI_WS_PORT.toString(),
            wolMac = e[WOL_MAC].orEmpty(),
            wolBroadcast = e[WOL_BROADCAST] ?: DEFAULT_BROADCAST,
            wolPort = e[WOL_PORT] ?: DEFAULT_WOL_PORT.toString(),
            wolAuto = e[WOL_AUTO] == "true",
            basePath = e[BASE_PATH].orEmpty(),
            tlsPin = e[TLS_PIN].orEmpty(),
            plexClientId = e[PLEX_CLIENT_ID].orEmpty(),
        )
    }

    fun error(kind: DeviceKind, o: AdvancedOptions): UiText? = when {
        supportsTimeout(kind) && o.timeoutS.trim().toIntOrNull() !in MIN_CONNECT_TIMEOUT_S..MAX_CONNECT_TIMEOUT_S ->
            UiText.Res(R.string.sys_options_invalid_timeout, MIN_CONNECT_TIMEOUT_S, MAX_CONNECT_TIMEOUT_S)
        supportsNetworkRestriction(kind) && parseSsids(o.wifiSsids).any { it.toByteArray(Charsets.UTF_8).size > MAX_SSID_BYTES } ->
            UiText.Res(R.string.sys_options_ssid_too_long, MAX_SSID_BYTES)
        supportsEventServer(kind) && o.kodiEventServer && o.kodiEventServerPort.trim().toIntOrNull() !in 1..65535 ->
            UiText.Res(R.string.sys_options_invalid_eventserver_port)
        supportsWebSocket(kind) && o.kodiWebSocket && o.kodiWebSocketPort.toIntOrNull() !in 1..65535 ->
            UiText.Res(R.string.sys_options_invalid_websocket_port)
        supportsBasePath(kind) && o.basePath.isNotBlank() && MediaServerController.normalizeBasePath(o.basePath) == null ->
            UiText.Res(R.string.sys_options_invalid_base_path)
        o.mode == ConnectionMode.HTTPS_INSECURE && o.tlsPin.isNotBlank() && InsecureTls.normalizeFingerprint(o.tlsPin) == null ->
            UiText.Res(R.string.sys_options_invalid_fingerprint)
        supportsPlexOptions(kind) && o.plexClientId.trim().any { it.isWhitespace() || it.isISOControl() } ->
            UiText.Res(R.string.sys_options_invalid_plex_client_id)
        !supportsWakeOnLan(kind) -> null
        o.wolMac.isBlank() && o.wolAuto -> UiText.Res(R.string.sys_options_mac_required)
        o.wolMac.isBlank() -> null
        WakeOnLan.parseMac(o.wolMac) == null -> UiText.Res(R.string.sys_options_invalid_mac)
        !IPV4.matches(o.wolBroadcast.trim()) -> UiText.Res(R.string.sys_options_invalid_broadcast)
        !isLocalBroadcast(o.wolBroadcast.trim()) -> UiText.Res(R.string.sys_options_broadcast_not_local)
        o.wolPort.toIntOrNull() !in 1..65535 -> UiText.Res(R.string.sys_options_invalid_wol_port)
        else -> null
    }

    /** Seules les options utiles au type [kind] et différentes du défaut sont conservées. */
    fun apply(extras: Map<String, String>, kind: DeviceKind, o: AdvancedOptions): Map<String, String> = buildMap {
        putAll(extras - KEYS)
        // Plex : HTTPS absent du formulaire, mais un réglage déjà enregistré est reconduit.
        if (readsHttps(kind) && o.mode.secure) {
            put(SCHEME, "https")
            if (o.mode == ConnectionMode.HTTPS_INSECURE) {
                put(TLS_INSECURE, "true")
                InsecureTls.normalizeFingerprint(o.tlsPin)?.let { put(TLS_PIN, it) }
            }
        }
        if (supportsTimeout(kind)) {
            o.timeoutS.trim().toIntOrNull()
                ?.takeIf { it in MIN_CONNECT_TIMEOUT_S..MAX_CONNECT_TIMEOUT_S && it != DEFAULT_CONNECT_TIMEOUT_S }
                ?.let { put(TIMEOUT, it.toString()) }
        }
        if (supportsNetworkRestriction(kind)) {
            if (o.wifiOnly) put(WIFI_ONLY, "true")
            parseSsids(o.wifiSsids).takeIf { it.isNotEmpty() }?.let { put(WIFI_SSIDS, it.joinToString("\n")) }
        }
        if (supportsEventServer(kind) && o.kodiEventServer) {
            put(KODI_EVENTSERVER, "true")
            put(KODI_EVENTSERVER_PORT, o.kodiEventServerPort.trim())
        }
        if (supportsAltDidl(kind) && o.upnpAltDidl) put(UPNP_ALT_DIDL, "true")
        if (supportsBasePath(kind)) MediaServerController.normalizeBasePath(o.basePath)?.let { put(BASE_PATH, it) }
        if (supportsPlexOptions(kind)) o.plexClientId.trim().takeIf { it.isNotEmpty() }?.let { put(PLEX_CLIENT_ID, it) }
        if (supportsWebSocket(kind) && o.kodiWebSocket) {
            put(KODI_WEBSOCKET, "true")
            put(KODI_WEBSOCKET_PORT, o.kodiWebSocketPort.trim())
        }
        val mac = WakeOnLan.parseMac(o.wolMac)
        if (supportsWakeOnLan(kind) && mac != null) {
            put(WOL_MAC, WakeOnLan.formatMac(mac))
            if (o.wolBroadcast.trim() != DEFAULT_BROADCAST) put(WOL_BROADCAST, o.wolBroadcast.trim())
            if (o.wolPort.trim() != DEFAULT_WOL_PORT.toString()) put(WOL_PORT, o.wolPort.trim())
            if (o.wolAuto) put(WOL_AUTO, "true")
        }
    }

    /** `scheme=https` sans `tls_insecure` donne [ConnectionMode.HTTPS]. */
    fun connectionMode(device: Device): ConnectionMode = when {
        !readsHttps(device.kind) || device.extras[SCHEME] != "https" -> ConnectionMode.HTTP
        device.extras[TLS_INSECURE] == "true" -> ConnectionMode.HTTPS_INSECURE
        else -> ConnectionMode.HTTPS
    }

    /** Pour cet appareil seulement, jamais pour les autres. */
    fun insecureTls(device: Device): Boolean = connectionMode(device) == ConnectionMode.HTTPS_INSECURE

    /**
     * `null` en mode non vérifié sans empreinte (importé, confiance jamais accordée) : connexions refusées
     * ([io.github.ttbox.kodifin.model.CertificatePinMissingException]) jusqu'à ce que l'utilisateur refasse confiance.
     */
    fun tlsPin(device: Device): String? =
        device.extras[TLS_PIN]?.takeIf { it.isNotBlank() && insecureTls(device) }

    /** Défaut si absent ou invalide. */
    fun timeoutSeconds(device: Device?): Int = device?.extras?.get(TIMEOUT)?.toIntOrNull()
        ?.takeIf { it in MIN_CONNECT_TIMEOUT_S..MAX_CONNECT_TIMEOUT_S } ?: DEFAULT_CONNECT_TIMEOUT_S

    fun networkPolicy(device: Device): NetworkPolicy {
        if (!supportsNetworkRestriction(device.kind)) return NetworkPolicy()
        return NetworkPolicy(device.extras[WIFI_ONLY] == "true", parseSsids(device.extras[WIFI_SSIDS].orEmpty()).toSet())
    }

    /** Espaces de bord et guillemets retirés, doublons et lignes vides ignorés. */
    fun parseSsids(text: String): List<String> =
        text.lines().map { it.trim().removeSurrounding("\"") }.filter { it.isNotEmpty() }.distinct()

    /** `null` si l'hôte ou le port est invalide. */
    fun formBaseUrl(mode: ConnectionMode, host: String, port: Int, basePath: String = ""): String? {
        val h = host.trim()
        if (h.isEmpty() || port !in 1..65535 || h.any { it.isWhitespace() || it == '/' }) return null
        val bracketed = if (':' in h && !h.startsWith("[")) "[$h]" else h
        val scheme = if (mode.secure) "https" else "http"
        return "$scheme://$bracketed:$port" + MediaServerController.normalizeBasePath(basePath).orEmpty()
    }

    fun httpBaseUrl(device: Device): String =
        if (device.extras[SCHEME] == "https") "https" + device.baseUrl.removePrefix("http") else device.baseUrl

    /**
     * Toujours `ws://` : le serveur JSON-RPC de Kodi (port 9090) ne fait jamais de TLS ni
     * d'authentification, même quand l'interface web est en HTTPS.
     */
    fun kodiWebSocketUrl(device: Device): String? {
        if (device.kind != DeviceKind.KODI || device.extras[KODI_WEBSOCKET] != "true") return null
        val port = device.extras[KODI_WEBSOCKET_PORT]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: DEFAULT_KODI_WS_PORT
        val host = if (':' in device.host && !device.host.startsWith("[")) "[${device.host}]" else device.host
        return "ws://$host:$port/jsonrpc"
    }

    /** `null` sans adresse MAC valide. */
    fun wakeTarget(device: Device?): WakeTarget? {
        if (device == null || !supportsWakeOnLan(device.kind)) return null
        val mac = WakeOnLan.parseMac(device.extras[WOL_MAC].orEmpty()) ?: return null
        // Adresse enregistrée hors réseau local : ignorée, repli sur la diffusion générale.
        val broadcast = device.extras[WOL_BROADCAST]?.trim()?.takeIf(::isLocalBroadcast) ?: DEFAULT_BROADCAST
        val port = device.extras[WOL_PORT]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: DEFAULT_WOL_PORT
        return WakeTarget(mac, broadcast, port)
    }

    /**
     * Diffusion générale, adresse privée (RFC 1918) ou lien local (169.254/16) : une adresse publique
     * enverrait de l'UDP hors du réseau local (Kodifin ne parle qu'aux appareils pilotés).
     */
    fun isLocalBroadcast(address: String): Boolean {
        if (!IPV4.matches(address)) return false
        if (address == DEFAULT_BROADCAST) return true
        val (a, b) = address.split('.').map { it.toInt() }
        return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254)
    }

    fun autoWake(device: Device): Boolean = device.extras[WOL_AUTO] == "true" && wakeTarget(device) != null
}
