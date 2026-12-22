package io.github.ttbox.kodifin.connection

import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.text.UiText

/** Une liste [allowedSsids] non vide exige aussi le Wi-Fi. */
data class NetworkPolicy(val wifiOnly: Boolean = false, val allowedSsids: Set<String> = emptySet()) {
    val requiresWifi: Boolean get() = wifiOnly || allowedSsids.isNotEmpty()
}

interface NetworkInfo {
    fun isWifiConnected(): Boolean

    /** Sans guillemets ; `null` sans Wi-Fi, sans autorisation de localisation ou localisation désactivée. */
    fun currentSsid(): String?

    fun canReadSsid(): Boolean

    /** Wi-Fi ou Ethernet, y compris sous un VPN ; `null` sans réseau local. */
    fun link(): NetworkLink? = null
}

sealed interface NetworkCheck {
    /** [warning] : vérification impossible (SSID illisible). */
    data class Allowed(val warning: UiText? = null) : NetworkCheck

    data class Blocked(val message: UiText) : NetworkCheck
}

object NetworkGuard {
    val WIFI_REQUIRED: UiText = UiText.Res(R.string.sys_network_wifi_required)

    val NETWORK_UNVERIFIED: UiText = UiText.Res(R.string.sys_network_unverified_blocked)

    val NETWORK_UNVERIFIED_NEEDS_LOCATION: UiText = UiText.Res(R.string.sys_network_unverified_needs_location_blocked)

    /**
     * [strict] = `false` (interface) : une restriction invérifiable laisse passer avec un avertissement.
     * [strict] = `true` (assistant, widgets : personne ne verrait l'avertissement) : elle BLOQUE.
     */
    fun check(policy: NetworkPolicy, info: NetworkInfo?, strict: Boolean = false): NetworkCheck {
        if (!policy.requiresWifi) return NetworkCheck.Allowed()
        if (info == null) return if (strict) NetworkCheck.Blocked(NETWORK_UNVERIFIED) else NetworkCheck.Allowed()
        if (!info.isWifiConnected()) return NetworkCheck.Blocked(WIFI_REQUIRED)
        if (policy.allowedSsids.isEmpty()) return NetworkCheck.Allowed()
        val ssid = info.currentSsid()
            ?: return when {
                strict && info.canReadSsid() -> NetworkCheck.Blocked(NETWORK_UNVERIFIED)
                strict -> NetworkCheck.Blocked(NETWORK_UNVERIFIED_NEEDS_LOCATION)
                info.canReadSsid() -> NetworkCheck.Allowed(UiText.Res(R.string.sys_network_ssid_unknown))
                else -> NetworkCheck.Allowed(UiText.Res(R.string.sys_network_ssid_needs_location))
            }
        return if (ssid in policy.allowedSsids) {
            NetworkCheck.Allowed()
        } else {
            NetworkCheck.Blocked(UiText.Res(R.string.sys_network_ssid_not_allowed, ssid))
        }
    }

    /** `"Maison"` entre guillemets, `<unknown ssid>` : `null`. */
    fun normalizeSsid(raw: String?): String? {
        val s = raw?.trim() ?: return null
        if (s.isEmpty() || s == UNKNOWN_SSID || s == "0x") return null
        return s.removeSurrounding("\"").takeIf { it.isNotEmpty() }
    }

    /** Renvoyé par Android quand le SSID est masqué (pas d'autorisation). */
    const val UNKNOWN_SSID = "<unknown ssid>"

    /** S'il n'y figure pas déjà. */
    fun addSsid(text: String, ssid: String): String {
        val list = DeviceOptions.parseSsids(text)
        return if (ssid in list) list.joinToString("\n") else (list + ssid).joinToString("\n")
    }
}
