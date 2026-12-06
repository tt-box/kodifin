package io.github.ttbox.kodifin.model

import kotlinx.serialization.Serializable

@Serializable
enum class DeviceKind(val label: String, val defaultPort: Int) {
    KODI("Kodi", 8080),
    JELLYFIN("Jellyfin", 8096),
    EMBY("Emby", 8096),
    PLEX("Plex", 32500),
    UPNP_RENDERER("UPnP / DLNA", 0),
    CHROMECAST("Chromecast", 8009),
    AIRPLAY("AirPlay", 7000),
    ROKU("Roku", 8060),
    FIRE_TV("Fire TV", 5555),
}

/** [extras] : données propres au protocole (URL de description UPnP, session, jeton…). */
@Serializable
data class Device(
    val id: String,
    val name: String,
    val kind: DeviceKind,
    val host: String,
    val port: Int = kind.defaultPort,
    val extras: Map<String, String> = emptyMap(),
) {
    val baseUrl: String get() = "http://${hostForUrl()}:$port"

    private fun hostForUrl(): String = if (':' in host && !host.startsWith("[")) "[$host]" else host

    override fun toString(): String {
        val safe = extras.mapValues { (k, v) -> if (isSecretKey(k)) "***" else v }
        return "Device(id=$id, name=$name, kind=$kind, host=$host, port=$port, extras=$safe)"
    }

    companion object {
        fun manualId(kind: DeviceKind, host: String, port: Int): String = "${kind.name}:$host:$port"

        private val SECRET_MARKERS = listOf("pass", "token", "secret", "pin", "_enc", "auth")

        /** Clé d'extra dont la valeur est un secret (mot de passe, jeton, empreinte chiffrée…). */
        fun isSecretKey(key: String): Boolean = key.lowercase().let { k -> SECRET_MARKERS.any { it in k } && k != "tls_pin" }
    }
}
