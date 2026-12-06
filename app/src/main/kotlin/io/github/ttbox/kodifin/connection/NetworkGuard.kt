package io.github.ttbox.kodifin.connection

import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.text.UiText

/**
 * Restriction réseau d'un appareil : [wifiOnly] exige le Wi-Fi ; une liste [allowedSsids]
 * non vide l'exige aussi et limite la connexion à ces réseaux.
 */
data class NetworkPolicy(val wifiOnly: Boolean = false, val allowedSsids: Set<String> = emptySet()) {
    val requiresWifi: Boolean get() = wifiOnly || allowedSsids.isNotEmpty()
}

/** État du réseau courant, lu par la plateforme (implémentation Android : [AndroidNetworkInfo]). */
interface NetworkInfo {
    /** Le réseau actif passe par le Wi-Fi. */
    fun isWifiConnected(): Boolean

    /**
     * SSID du Wi-Fi courant (sans guillemets), ou `null` s'il est illisible : pas de Wi-Fi,
     * autorisation de localisation refusée ou localisation désactivée.
     */
    fun currentSsid(): String?

    /** Vrai si [currentSsid] peut aboutir (autorisation de localisation accordée et localisation active). */
    fun canReadSsid(): Boolean
}

/** Verdict de [NetworkGuard.check]. */
sealed interface NetworkCheck {
    /** Connexion autorisée ; [warning] signale une vérification impossible (SSID illisible). */
    data class Allowed(val warning: UiText? = null) : NetworkCheck

    /** Connexion refusée sans rien tenter. */
    data class Blocked(val message: UiText) : NetworkCheck
}

/** Garde réseau appliquée avant chaque connexion (logique pure, testée unitairement). */
object NetworkGuard {
    val WIFI_REQUIRED: UiText = UiText.Res(R.string.sys_network_wifi_required)

    /** Mode strict : restriction de réseau impossible à vérifier (SSID ou état réseau illisible). */
    val NETWORK_UNVERIFIED: UiText = UiText.Res(R.string.sys_network_unverified_blocked)

    /** Mode strict : SSID illisible faute d'autorisation de localisation (ou localisation coupée). */
    val NETWORK_UNVERIFIED_NEEDS_LOCATION: UiText = UiText.Res(R.string.sys_network_unverified_needs_location_blocked)

    /**
     * Verdict pour [policy] sur le réseau [info].
     *
     * [strict] = `false` (interface) : une restriction impossible à vérifier (SSID illisible) laisse
     * passer avec un avertissement ([NetworkCheck.Allowed.warning]) que l'écran affiche.
     * [strict] = `true` : à utiliser par les chemins SANS interface (assistant, widgets), où un
     * avertissement ne serait vu par personne : toute vérification impossible (état réseau
     * inconnu, SSID illisible) BLOQUE la connexion avec un message dédié.
     */
    fun check(policy: NetworkPolicy, info: NetworkInfo?, strict: Boolean = false): NetworkCheck {
        if (!policy.requiresWifi) return NetworkCheck.Allowed()
        if (info == null) return if (strict) NetworkCheck.Blocked(NETWORK_UNVERIFIED) else NetworkCheck.Allowed()
        if (!info.isWifiConnected()) return NetworkCheck.Blocked(WIFI_REQUIRED)
        if (policy.allowedSsids.isEmpty()) return NetworkCheck.Allowed()
        // SSID illisible (autorisation ou localisation) : en mode interactif on ne bloque pas, on
        // prévient ; en mode strict, la restriction ne pouvant être vérifiée, on bloque.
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

    /** Normalise un SSID Android (`"Maison"` entre guillemets, `<unknown ssid>`), `null` si inconnu. */
    fun normalizeSsid(raw: String?): String? {
        val s = raw?.trim() ?: return null
        if (s.isEmpty() || s == UNKNOWN_SSID || s == "0x") return null
        return s.removeSurrounding("\"").takeIf { it.isNotEmpty() }
    }

    /** Valeur renvoyée par Android quand le SSID est masqué (pas d'autorisation). */
    const val UNKNOWN_SSID = "<unknown ssid>"

    /** Ajoute [ssid] à la liste saisie (une ligne par réseau) s'il n'y figure pas déjà. */
    fun addSsid(text: String, ssid: String): String {
        val list = DeviceOptions.parseSsids(text)
        return if (ssid in list) list.joinToString("\n") else (list + ssid).joinToString("\n")
    }
}
