package io.github.ttbox.kodifin.connection

import io.github.ttbox.kodifin.data.DeviceSecrets
import io.github.ttbox.kodifin.data.SettingsStore
import io.github.ttbox.kodifin.kodi.KodiController
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import kotlinx.coroutines.flow.first
import java.net.Inet4Address
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Locale

/** Configuration du réseau local, lisible sans la localisation qu'Android exige pour le SSID. */
data class NetworkLink(
    val gateways: List<InetAddress> = emptyList(),
    /** Adresses du téléphone, avec la longueur de leur préfixe. */
    val addresses: List<Pair<InetAddress, Int>> = emptyList(),
    val dnsServers: List<InetAddress> = emptyList(),
    val domains: String? = null,
)

/**
 * Empreinte SHA-256 du réseau, ou `null` s'il n'a pas de préfixe exploitable. Seul le préfixe des adresses du
 * téléphone compte : ni le bail DHCP ni une adresse IPv6 temporaire ne la changent. Avec de l'IPv4, l'IPv6 publique
 * est ignorée : le fournisseur d'accès renouvelle son préfixe.
 *
 * Limite : deux réseaux de même configuration (box du même modèle aux réglages d'usine) sont indistinguables.
 */
internal fun NetworkLink.fingerprint(): String? {
    val usable = addresses.filterNot { (address, _) -> address.isLinkLocalAddress || address.isLoopbackAddress }
    val hasIpv4 = usable.any { (address, _) -> address is Inet4Address }
    fun stable(address: InetAddress) = address is Inet4Address || !hasIpv4 || !isPublicIpv6(address)

    val prefixes = usable.filter { (address, _) -> stable(address) }.map { (address, length) -> prefixOf(address, length) }
    if (prefixes.isEmpty()) return null
    val parts = listOf(
        prefixes,
        gateways.filter(::stable).map { hex(it.address) },
        dnsServers.filter(::stable).map { hex(it.address) },
        domains.orEmpty().lowercase(Locale.ROOT).split(DOMAIN_SEPARATORS).filter { it.isNotEmpty() },
    )
    val text = parts.joinToString("|") { it.distinct().sorted().joinToString(",") }
    return hex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))
}

private val DOMAIN_SEPARATORS = Regex("[,\\s]+")

/** Ni lien local ni ULA (`fc00::/7`). */
private fun isPublicIpv6(address: InetAddress): Boolean =
    address !is Inet4Address && !address.isLinkLocalAddress && (address.address[0].toInt() and 0xFE) != 0xFC

private fun prefixOf(address: InetAddress, length: Int): String {
    val bytes = address.address
    for (i in bytes.indices) {
        val kept = (length - i * 8).coerceIn(0, 8)
        bytes[i] = (bytes[i].toInt() and (0xFF shl (8 - kept))).toByte()
    }
    return "${hex(bytes)}/$length"
}

private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

/**
 * Réseaux où l'utilisateur a déjà piloté un appareil : ailleurs, l'application n'envoie pas d'elle-même un mot de
 * passe ou un jeton à l'adresse d'un appareil enregistré. Un réseau impossible à identifier est inconnu.
 */
class KnownNetworks(
    private val store: SettingsStore,
    private val network: NetworkInfo?,
    /** Compte Plex lié : son jeton est joint à tout serveur Plex sans jeton propre. */
    private val plexLinked: suspend () -> Boolean = { false },
) {
    private fun current(): String? = network?.link()?.fingerprint()

    suspend fun isCurrentKnown(): Boolean {
        val current = current() ?: return false
        return current in store.settings.first().knownNetworks
    }

    /** Sans geste de l'utilisateur. */
    suspend fun mayContact(device: Device): Boolean = !carriesSecret(device) || isCurrentKnown()

    /** Un nom d'utilisateur suffit : il part avec chaque requête, même sans mot de passe. */
    private suspend fun carriesSecret(device: Device): Boolean =
        device.extras.keys.any { it in DeviceSecrets.SECRET_KEYS || it == KodiController.EXTRA_USERNAME } ||
            (device.kind == DeviceKind.PLEX && plexLinked())

    /** Le plus ancien est oublié au-delà de [MAX_NETWORKS]. */
    suspend fun rememberCurrent() {
        val current = current() ?: return
        if (store.settings.first().knownNetworks.lastOrNull() == current) return
        store.update { it.copy(knownNetworks = (it.knownNetworks - current + current).takeLast(MAX_NETWORKS)) }
    }

    internal companion object {
        const val MAX_NETWORKS = 16
    }
}
