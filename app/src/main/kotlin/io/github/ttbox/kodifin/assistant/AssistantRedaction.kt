package io.github.ttbox.kodifin.assistant

import io.github.ttbox.kodifin.model.Device
import java.util.Locale

private val IPV4 = Regex("""(?<!\d)\d{1,3}(\.\d{1,3}){3}(?!\d)(:\d+)?""")
private val EMPTY_BRACKETS = Regex("""\(\s*\)|\[\s*]""")
private val SPACES = Regex("""\s+""")

/** Adresse (encodée ou non) ou paramètre de requête, qui peut porter un jeton. */
private val URL_PART = Regex("""://|%3a%2f%2f|[?&#][^=\s?&#]+=""", RegexOption.IGNORE_CASE)

/**
 * Appareils sous le nom donné à l'assistant : sans l'adresse que contiennent les noms par défaut
 * (« Roku 192.168.1.20 »), et numérotés si plusieurs portent alors le même nom.
 */
internal fun withAssistantNames(devices: List<Device>): List<Device> {
    val names = devices.map(::nameWithoutAddress)
    val count = names.groupingBy(::nameKey).eachCount()
    val used = names.mapTo(mutableSetOf(), ::nameKey)
    return devices.zip(names) { device, name ->
        val unique = if (count.getValue(nameKey(name)) == 1) {
            name
        } else {
            generateSequence(1) { it + 1 }.map { "$name $it" }.first { used.add(nameKey(it)) }
        }
        device.copy(name = unique)
    }
}

private fun nameKey(name: String) = name.lowercase(Locale.ROOT)

private fun nameWithoutAddress(device: Device): String {
    val host = device.host
    var name = device.name.replace(IPV4, "")
    // Un hôte d'un seul mot (« salon ») ne se distingue pas d'un nom choisi par l'utilisateur.
    if ('.' in host || ':' in host) name = name.replace(host, "", ignoreCase = true)
    if (name == device.name) return name
    return name.replace(EMPTY_BRACKETS, "").replace(SPACES, " ").trim(' ', '-', ':', ',', '@').ifEmpty { device.kind.label }
}

/** `null` si le titre publié par l'appareil ressemble à une adresse, qui peut contenir un jeton. */
internal fun safeTitle(title: String?): String? =
    title?.takeUnless { URL_PART.containsMatchIn(it) || IPV4.containsMatchIn(it) }
