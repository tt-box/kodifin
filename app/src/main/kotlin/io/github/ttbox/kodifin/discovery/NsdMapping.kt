package io.github.ttbox.kodifin.discovery

import io.github.ttbox.kodifin.connection.DeviceOptions
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

object NsdMapping {
    const val KODI = "_xbmc-jsonrpc-h._tcp"

    /** Son port est aussi celui du serveur WebSocket (9090 par défaut). */
    const val KODI_TCP = "_xbmc-jsonrpc._tcp"
    const val AIRPLAY = "_airplay._tcp"
    const val FIRE_TV = "_amzn-wplay._tcp"

    /** Port 6466, protocole non utilisé ici. */
    const val ANDROID_TV_REMOTE = "_androidtvremote2._tcp"

    /** Débogage sans fil Android 11+ (ADB sur TLS, port aléatoire, appairage par code). */
    const val ADB_TLS = "_adb-tls-connect._tcp"

    /** Conservé pour information. */
    const val EXTRA_ADB_TLS_PORT = "adb_tls_port"

    /** Marqueur interne d'un appareil Kodi issu de [KODI_TCP], retiré par [consolidate]. */
    private const val KODI_TCP_MARKER = "_nsd_kodi_tcp"

    /**
     * Ordre significatif : à identifiant égal, le premier donne son nom ([consolidate]) ; le nom convivial
     * d'Android TV Remote passe donc avant celui, technique, du débogage sans fil.
     */
    val serviceTypes = listOf(KODI, KODI_TCP, AIRPLAY, FIRE_TV, ANDROID_TV_REMOTE, ADB_TLS)

    /** Android renvoie parfois le type avec un point final ou un préfixe point. */
    fun normalize(type: String): String = type.trim('.').removeSuffix(".local")

    /**
     * - [KODI_TCP] donne un Kodi portant [DeviceOptions.KODI_WEBSOCKET_PORT], fusionné par [consolidate].
     * - [FIRE_TV], [ANDROID_TV_REMOTE] et [ADB_TLS] donnent un Fire TV piloté en ADB TCP classique (5555) :
     *   la bibliothèque ADB ne gère ni le TLS ni l'appairage par code ; le port ADB-TLS reste dans [EXTRA_ADB_TLS_PORT].
     */
    fun toDevice(serviceType: String, serviceName: String, host: String, port: Int): Device? {
        if (host.isBlank()) return null
        val type = normalize(serviceType)
        val kind = when (type) {
            KODI, KODI_TCP -> DeviceKind.KODI
            AIRPLAY -> DeviceKind.AIRPLAY
            FIRE_TV, ANDROID_TV_REMOTE, ADB_TLS -> DeviceKind.FIRE_TV
            else -> return null
        }
        val validPort = port.takeIf { it in 1..65535 }
        var name = unescape(serviceName)
        val (effectivePort, extras) = when (type) {
            KODI_TCP -> {
                val wsPort = validPort ?: return null
                DeviceKind.KODI.defaultPort to mapOf(DeviceOptions.KODI_WEBSOCKET_PORT to wsPort.toString(), KODI_TCP_MARKER to "1")
            }
            // Fire TV annonce son service de diffusion ; le pilotage passe par ADB (5555).
            FIRE_TV, ANDROID_TV_REMOTE -> DeviceKind.FIRE_TV.defaultPort to emptyMap()
            ADB_TLS -> {
                // Nom d'instance technique (« adb-<série>-<suffixe> ») : remplacé par un libellé lisible.
                name = "Android TV ($host)"
                DeviceKind.FIRE_TV.defaultPort to validPort?.let { mapOf(EXTRA_ADB_TLS_PORT to it.toString()) }.orEmpty()
            }
            else -> port to emptyMap()
        }
        return Device(
            id = "${kind.name}:$host:$effectivePort",
            name = name,
            kind = kind,
            host = host,
            port = effectivePort,
            extras = extras,
        )
    }

    /**
     * Un Kodi issu de [KODI_TCP] apporte son port WebSocket au(x) Kodi HTTP du même hôte puis disparaît
     * (seul, il reste). À identifiant égal, le premier est gardé et les extras réunis (les siens l'emportent).
     */
    fun consolidate(devices: List<Device>): List<Device> {
        val (kodiTcp, others) = devices.partition { it.kind == DeviceKind.KODI && KODI_TCP_MARKER in it.extras }
        val wsPortByHost = LinkedHashMap<String, String>()
        kodiTcp.forEach { d -> d.extras[DeviceOptions.KODI_WEBSOCKET_PORT]?.let { wsPortByHost.putIfAbsent(d.host, it) } }
        val httpKodiHosts = others.filter { it.kind == DeviceKind.KODI }.mapTo(HashSet()) { it.host }
        val enriched = others.map { d ->
            val wsPort = wsPortByHost[d.host]
            if (d.kind == DeviceKind.KODI && wsPort != null && DeviceOptions.KODI_WEBSOCKET_PORT !in d.extras) {
                d.copy(extras = d.extras + (DeviceOptions.KODI_WEBSOCKET_PORT to wsPort))
            } else {
                d
            }
        }
        val orphans = kodiTcp.filter { it.host !in httpKodiHosts }.map { it.copy(extras = it.extras - KODI_TCP_MARKER) }
        val byId = LinkedHashMap<String, Device>()
        (enriched + orphans).forEach { d ->
            val first = byId[d.id]
            byId[d.id] = if (first == null) d else first.copy(extras = d.extras + first.extras)
        }
        return byId.values.toList()
    }

    /**
     * IPv4 d'abord (identifiant stable), puis IPv6 routable. IPv6 lien-local écartées : injoignables sans
     * zone (`%wlan0`), et avec elle l'URL de [Device.baseUrl] est invalide.
     */
    fun preferredHost(addresses: List<InetAddress>): String? {
        addresses.firstOrNull { it is Inet4Address }?.let { return it.hostAddress }
        return addresses
            .firstOrNull { it is Inet6Address && !it.isLinkLocalAddress && !it.isLoopbackAddress }
            ?.hostAddress?.substringBefore('%')
    }

    /** DNS-SD échappe en `\DDD` (octet décimal, UTF-8 pour les accents), `\.` et `\\`. */
    fun unescape(name: String): String {
        if ('\\' !in name) return name
        val out = StringBuilder()
        val pending = ByteArrayOutputStream()
        fun flushBytes() {
            if (pending.size() > 0) out.append(pending.toString(Charsets.UTF_8.name()))
            pending.reset()
        }
        var i = 0
        while (i < name.length) {
            val digits = if (name[i] == '\\' && i + 3 < name.length) name.substring(i + 1, i + 4) else null
            when {
                digits != null && digits.all { it in '0'..'9' } && digits.toInt() <= 255 -> {
                    pending.write(digits.toInt())
                    i += 4
                }
                name[i] == '\\' && i + 1 < name.length -> {
                    flushBytes()
                    out.append(name[i + 1])
                    i += 2
                }
                else -> {
                    flushBytes()
                    out.append(name[i])
                    i++
                }
            }
        }
        flushBytes()
        return out.toString()
    }
}
