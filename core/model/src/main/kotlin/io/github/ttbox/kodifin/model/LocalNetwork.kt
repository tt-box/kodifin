package io.github.ttbox.kodifin.model

import java.net.Inet6Address
import java.net.InetAddress

/** Peut bloquer : appeler hors du fil principal. */
typealias HostResolver = (String) -> List<InetAddress>

val SYSTEM_HOST_RESOLVER: HostResolver = { InetAddress.getAllByName(it).toList() }

/**
 * Adresses locales : privées RFC 1918, lien local, IPv6 ULA (`fc00::/7`) et, selon l'appelant,
 * boucle locale. Les adresses littérales sont analysées sans DNS.
 */
object LocalNetwork {
    private val DOTTED_QUAD = Regex("""(0|[1-9]\d{0,2})(\.(0|[1-9]\d{0,2})){3}""")
    private val HEX = Regex("0x[0-9a-f]*")
    private val LABEL = Regex("[a-z0-9]([a-z0-9-]*[a-z0-9])?")

    fun normalize(host: String): String = host.trim().removePrefix("[").removeSuffix("]").lowercase()

    /**
     * `null` si une adresse n'est pas locale. Aucun suffixe (`.local`, `.lan`) n'est cru sur parole :
     * tout nom est résolu via [resolve]. Formes numériques ambiguës, nom invalide, échec ou résultat
     * vide : `null`. Peut bloquer (DNS).
     */
    fun lanAddresses(host: String, resolve: HostResolver, allowLoopback: Boolean = false): List<InetAddress>? {
        val h = normalize(host)
        if (h.isEmpty()) return null
        val addresses = literal(h)?.let(::listOf) ?: run {
            if (!isValidName(h)) return null
            try {
                resolve(h)
            } catch (_: Exception) {
                return null
            }
        }
        return addresses.takeIf { list -> list.isNotEmpty() && list.all { isLocalAddress(it, allowLoopback) } }
    }

    private fun literal(h: String): InetAddress? {
        if (':' !in h && !DOTTED_QUAD.matches(h)) return null
        // Une chaîne contenant « : » ou un quadruplet pointé n'est jamais résolue par getByName.
        return runCatching { InetAddress.getByName(h) }.getOrNull()
    }

    /** Ni forme numérique déguisée, ni label vide (point final) ou invalide. */
    private fun isValidName(h: String): Boolean {
        if (':' in h || DOTTED_QUAD.matches(h)) return false
        val labels = h.split('.')
        // Nombre seul, hexadécimal ou quadruplet non canonique : potentiellement une IPv4 déguisée.
        if (labels.all { it.isNotEmpty() && (it.all(Char::isDigit) || HEX.matches(it)) }) return false
        if (labels.any { !LABEL.matches(it) }) return false
        return !labels.last().all(Char::isDigit)
    }

    fun isLocalAddress(address: InetAddress, allowLoopback: Boolean = true): Boolean {
        val bytes = address.address
        // ::ffff:a.b.c.d : certaines JVM la renvoient en Inet6Address, on évalue l'IPv4 incluse.
        if (address is Inet6Address && bytes.size == 16 &&
            (0 until 10).all { bytes[it].toInt() == 0 } && bytes[10].toInt() == -1 && bytes[11].toInt() == -1
        ) {
            return isLocalAddress(InetAddress.getByAddress(bytes.copyOfRange(12, 16)), allowLoopback)
        }
        val uniqueLocalV6 = address is Inet6Address && (bytes[0].toInt() and 0xfe) == 0xfc
        return address.isSiteLocalAddress || address.isLinkLocalAddress || uniqueLocalV6 ||
            (allowLoopback && address.isLoopbackAddress)
    }
}
