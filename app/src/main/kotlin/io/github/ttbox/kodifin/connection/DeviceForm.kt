package io.github.ttbox.kodifin.connection

import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.data.DeviceSecrets
import io.github.ttbox.kodifin.mediaserver.MediaServerController
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.text.UiText
import java.net.URI

internal fun usesCredentials(kind: DeviceKind) = kind in setOf(DeviceKind.KODI, DeviceKind.JELLYFIN, DeviceKind.EMBY)

object ConfigValidation {
    private val HOST = Regex("""^[A-Za-z0-9.\-:\[\]]+$""")

    /**
     * Un mot de passe sans utilisateur serait ignoré (Kodi n'envoie Basic qu'avec un utilisateur ;
     * Jellyfin/Emby s'authentifient par nom) : l'utilisateur est alors exigé.
     */
    fun error(
        kind: DeviceKind,
        host: String,
        port: String,
        location: String,
        username: String = "",
        password: String = "",
    ): UiText? = when {
        kind == DeviceKind.UPNP_RENDERER && locationEndpoint(location) == null -> UiText.Res(R.string.config_error_upnp_location_required)
        kind != DeviceKind.UPNP_RENDERER && !HOST.matches(host.trim()) -> UiText.Res(R.string.config_error_invalid_address)
        kind != DeviceKind.UPNP_RENDERER && (port.toIntOrNull() ?: 0) !in 1..65535 -> UiText.Res(R.string.config_error_invalid_port)
        usesCredentials(kind) && password.isNotEmpty() && username.isBlank() ->
            UiText.Res(if (kind == DeviceKind.KODI) R.string.config_error_username_required_kodi else R.string.config_error_username_required)
        else -> null
    }

    /** `null` si l'URL est invalide. Gère IPv6 (`[fe80::1]`) et le port implicite (80 / 443). */
    fun locationEndpoint(location: String): Pair<String, Int>? {
        val uri = runCatching { URI(location.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.takeIf { it.isNotEmpty() } ?: return null
        val port = if (uri.port in 1..65535) uri.port else if (scheme == "https") 443 else 80
        return host to port
    }
}

/** Le mot de passe est à part (`null` : identifiants inchangés) ; le dépôt décide de son sort. */
internal data class DeviceDraft(val device: Device, val password: String?) {
    override fun toString(): String {
        val masked = device.copy(extras = device.extras.mapValues { (k, v) -> if (k in DeviceSecrets.SECRET_KEYS) "***" else v })
        return "DeviceDraft(device=$masked, password=${if (password == null) "null" else "***"})"
    }
}

/** Propre à un compte et à une cible, comme dans [quickConnectDevice]. */
private val PINNED_SESSION = setOf(MediaServerController.EXTRA_SESSION_ID, MediaServerController.EXTRA_SESSION_DEVICE_ID)

/** Extras liés à l'ancien compte, invalides dès que de nouveaux identifiants sont saisis. */
private val STALE_CREDENTIALS = setOf(
    DeviceSecrets.PASSWORD,
    DeviceSecrets.ENCRYPTED_PASSWORD,
    MediaServerController.EXTRA_TOKEN,
    DeviceSecrets.ENCRYPTED_TOKEN,
    MediaServerController.EXTRA_USER_ID,
) + PINNED_SESSION

internal fun buildDevice(
    prefill: Device?,
    kind: DeviceKind,
    name: String,
    host: String,
    port: String,
    location: String,
    username: String,
    password: String,
    /** `null` : celles de l'appareil pré-rempli sont conservées. */
    options: AdvancedOptions? = null,
    /** `null` : inchangé ; vide : effacé ; sinon remplacé (chiffré par le dépôt). */
    plexToken: String? = null,
    /** AirPlay, sans utilisateur à vider : retire le mot de passe enregistré, sauf si un nouveau est saisi. */
    removePassword: Boolean = false,
): DeviceDraft {
    // Changement de type : les extras (jeton Plex/Jellyfin, identifiant de session…) et
    // l'identifiant de l'appareil pré-rempli appartiennent à un autre protocole.
    val base = prefill?.takeIf { it.kind == kind }
    val endpoint = if (kind == DeviceKind.UPNP_RENDERER) ConfigValidation.locationEndpoint(location) else null
    val effectiveHost = endpoint?.first ?: host.trim()
    val effectivePort = endpoint?.second ?: port.toInt()
    // Édition : même utilisateur et mot de passe laissé vide = identifiants inchangés
    // (jeton et mot de passe chiffré conservés).
    val sameAccount = base != null && username.trim() == base.extras["username"] && password.isEmpty()
    val newCredentials = when {
        usesCredentials(kind) -> username.isNotBlank() && !sameAccount
        // AirPlay : mot de passe seul (pas d'utilisateur) ; vide = inchangé.
        kind == DeviceKind.AIRPLAY -> password.isNotEmpty()
        else -> false
    }
    // Utilisateur vidé : l'appareil n'a plus de compte, son mot de passe ou son jeton ne doit pas rester.
    val accountRemoved = usesCredentials(kind) && username.isBlank() && !base?.extras?.get("username").isNullOrBlank()
    val extras = buildMap {
        base?.extras?.let { putAll(it - DeviceSecrets.PASSWORD) }
        if (kind == DeviceKind.UPNP_RENDERER) put("location", location.trim())
        if (newCredentials || accountRemoved) {
            STALE_CREDENTIALS.forEach { remove(it) }
            if (accountRemoved) remove("username") else if (usesCredentials(kind)) put("username", username.trim())
        }
        if (removePassword) remove(DeviceSecrets.ENCRYPTED_PASSWORD)
    }.let { if (options != null) DeviceOptions.apply(it, kind, options) else it }
        // Cible changée (hôte, port ou schéma) : mot de passe chiffré et jetons de l'ancienne cible
        // ne la suivent pas, sauf ressaisie (même règle que l'import, DeviceExport.preservedSecrets).
        // La session imposée non plus : la machine visée n'existe pas forcément sur la nouvelle cible.
        .let { if (base != null && !sameTarget(base, effectiveHost, effectivePort, it)) it - DeviceSecrets.SECRET_KEYS - PINNED_SESSION else it }
        .let { if (kind == DeviceKind.PLEX && plexToken != null) withPlexDeviceToken(it, plexToken) else it }
    val device = Device(
        id = base?.id ?: Device.manualId(kind, effectiveHost, effectivePort),
        name = name.trim().ifBlank { "${kind.label} $effectiveHost" },
        kind = kind,
        host = effectiveHost,
        port = effectivePort,
        extras = extras,
    )
    return DeviceDraft(device, password.takeIf { newCredentials })
}

/** Un secret enregistré ne doit jamais partir vers un autre hôte ou port, ni passer de HTTPS à HTTP. */
private fun sameTarget(base: Device, host: String, port: Int, extras: Map<String, String>): Boolean =
    base.host.equals(host, ignoreCase = true) && base.port == port &&
        base.extras[DeviceOptions.SCHEME] == extras[DeviceOptions.SCHEME]

/**
 * Même règle que [buildDevice] ; un port illisible compte comme un changement. Changement de type :
 * `false` (tous les extras sont abandonnés).
 */
internal fun targetChanged(
    prefill: Device?,
    kind: DeviceKind,
    host: String,
    port: String,
    location: String,
    options: AdvancedOptions?,
): Boolean {
    val base = prefill?.takeIf { it.kind == kind } ?: return false
    val endpoint = if (kind == DeviceKind.UPNP_RENDERER) ConfigValidation.locationEndpoint(location) else null
    val effectiveHost = endpoint?.first ?: host.trim()
    val effectivePort = endpoint?.second ?: port.trim().toIntOrNull() ?: return true
    val extras = if (options != null) DeviceOptions.apply(base.extras, kind, options) else base.extras
    return !sameTarget(base, effectiveHost, effectivePort, extras)
}

/** Secret enregistré que le changement de cible va supprimer, et que l'utilisateur doit ressaisir. */
internal enum class RetypeHint {
    PASSWORD,

    /** Jeton Jellyfin/Emby : la connexion suivante se ré-authentifie avec le mot de passe. */
    MEDIA_SERVER_TOKEN,

    PLEX_TOKEN,
}

/** `null` si la cible ne change pas ou si aucun secret ne serait supprimé. */
internal fun retypeHint(prefill: Device?, targetChanged: Boolean): RetypeHint? {
    val extras = prefill?.extras ?: return null
    if (!targetChanged || extras.keys.none { it in DeviceSecrets.SECRET_KEYS }) return null
    return when {
        DeviceSecrets.ENCRYPTED_PASSWORD in extras || DeviceSecrets.PASSWORD in extras -> RetypeHint.PASSWORD
        prefill.kind == DeviceKind.PLEX -> RetypeHint.PLEX_TOKEN
        else -> RetypeHint.MEDIA_SERVER_TOKEN
    }
}

/** Vide : effacé. */
private fun withPlexDeviceToken(extras: Map<String, String>, token: String): Map<String, String> {
    val cleared = extras - DeviceSecrets.TOKEN - DeviceSecrets.ENCRYPTED_TOKEN
    return if (token.isBlank()) cleared else cleared + (DeviceSecrets.TOKEN to token.trim())
}

/** La session imposée n'est retirée que si la cible ou le compte change. */
internal fun quickConnectDevice(prefill: Device?, draft: Device, token: String, userId: String, userName: String): Device {
    val sameTarget = prefill != null && prefill.kind == draft.kind && prefill.host == draft.host && prefill.port == draft.port
    val sameAccount = prefill?.extras?.get(MediaServerController.EXTRA_USER_ID)?.let { it == userId }
        ?: (prefill?.extras?.get(MediaServerController.EXTRA_USERNAME) == userName)
    val stale = setOf(DeviceSecrets.PASSWORD, DeviceSecrets.ENCRYPTED_PASSWORD, DeviceSecrets.ENCRYPTED_TOKEN) +
        if (sameTarget && sameAccount) emptySet() else setOf(MediaServerController.EXTRA_SESSION_ID, MediaServerController.EXTRA_SESSION_DEVICE_ID)
    return draft.copy(
        extras = draft.extras - stale + mapOf(
            MediaServerController.EXTRA_TOKEN to token,
            MediaServerController.EXTRA_USER_ID to userId,
            MediaServerController.EXTRA_USERNAME to userName,
        ),
    )
}
