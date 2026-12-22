package io.github.ttbox.kodifin.data

import io.github.ttbox.kodifin.discovery.NsdMapping
import io.github.ttbox.kodifin.firetv.DadbShell
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.canonicalHost
import io.github.ttbox.kodifin.upnp.UpnpRendererController

/**
 * Appareils enregistrés retrouvés à une autre adresse. N'importe quelle machine du réseau peut annoncer
 * l'identifiant d'une autre : à la même IP, le port est suivi sans rien demander ; une autre IP n'est adoptée
 * que si l'utilisateur choisit l'appareil. Un appareil portant un secret n'est jamais déplacé.
 */
internal object DeviceRelocation {
    /** Identifiant indépendant de l'adresse (UDN, numéro de série). */
    private val STABLE_ID_KINDS = setOf(DeviceKind.UPNP_RENDERER, DeviceKind.ROKU)

    private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

    /** [saved] sur le port (et l'URL de description) annoncé par [found] à la même IP ; `null` si rien ne change. */
    fun withCurrentPort(saved: Device, found: Device): Device? {
        if (!sameHost(saved, found) || hasSecret(saved)) return null
        val current = when {
            sameStableId(saved, found) -> at(saved, found)
            // Débogage sans fil : le port change à chaque redémarrage du téléviseur.
            saved.kind == DeviceKind.FIRE_TV && saved.extras[DadbShell.EXTRA_TLS] == "true" && found.kind == DeviceKind.FIRE_TV ->
                found.extras[NsdMapping.EXTRA_ADB_TLS_PORT]?.toIntOrNull()?.let { saved.copy(port = it) }
            else -> null
        }
        return current?.takeIf { it != saved }
    }

    /** Une adresse saisie par nom, ou d'une autre famille IP (double pile), n'est pas un déplacement. */
    fun hasMoved(saved: Device, found: Device): Boolean =
        sameStableId(saved, found) && !hasSecret(saved) && !sameHost(saved, found) &&
            ipFamily(saved.host).let { it != null && it == ipFamily(found.host) }

    /** Nom et réglages de [saved], adresse de [found]. */
    fun at(saved: Device, found: Device): Device {
        val location = found.extras[UpnpRendererController.EXTRA_LOCATION]
        return saved.copy(
            host = found.host,
            port = found.port,
            extras = if (location == null) saved.extras else saved.extras + (UpnpRendererController.EXTRA_LOCATION to location),
        )
    }

    private fun sameStableId(a: Device, b: Device) = a.id == b.id && a.kind == b.kind && a.kind in STABLE_ID_KINDS

    private fun hasSecret(device: Device) = DeviceSecrets.SECRET_KEYS.any { it in device.extras }

    private fun sameHost(a: Device, b: Device): Boolean = canonicalHost(a.host).let { it != null && it == canonicalHost(b.host) }

    private fun ipFamily(host: String): Int? = when {
        ':' in host -> 6
        IPV4.matches(host) -> 4
        else -> null
    }
}
