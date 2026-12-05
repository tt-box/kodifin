package io.github.ttbox.kodifin.ui.remote

import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.PlaybackTarget

/** Ligne du sélecteur de télécommandes : appareil enregistré, détail affiché, appareil actuel. */
data class SwitchEntry(val device: Device, val detail: String, val current: Boolean)

/**
 * Ligne du menu unique « Changer d'appareil ou de lecteur » : en-tête de groupe, télécommande
 * enregistrée, ou lecteur (session) du serveur connecté. [depth] : niveau d'indentation.
 */
sealed interface SwitchItem {
    val depth: Int

    /** En-tête d'un serveur ([kind] et [host]) ou, [kind] nul, des autres lecteurs. */
    data class Header(val kind: DeviceKind?, val host: String?, override val depth: Int = 0) : SwitchItem

    /** [checked] : appareil actuel sans lecteurs listés dessous (sinon la coche va au lecteur piloté). */
    data class Remote(val entry: SwitchEntry, override val depth: Int, val checked: Boolean = entry.current) : SwitchItem

    data class Player(val target: PlaybackTarget, val current: Boolean, override val depth: Int) : SwitchItem
}

/** Passage direct d'une télécommande enregistrée à une autre (logique pure, testée sur JVM). */
object RemoteSwitcher {
    /** Serveurs multimédia dont les lecteurs (sessions) se pilotent à travers le serveur. */
    private val SERVER_KINDS = setOf(DeviceKind.JELLYFIN, DeviceKind.EMBY)

    /**
     * Appareils enregistrés dans l'ordre de l'accueil, l'actuel marqué. Les doublons d'identifiant
     * sont ignorés ; liste vide s'il n'y a pas d'autre appareil vers lequel basculer.
     */
    fun entries(saved: List<Device>, currentId: String): List<SwitchEntry> {
        val unique = saved.distinctBy { it.id }
        if (unique.none { it.id != currentId }) return emptyList()
        return unique.toEntries(currentId)
    }

    private fun List<Device>.toEntries(currentId: String) = map { device ->
        val detail = listOf(device.kind.label, device.host).filter { it.isNotBlank() }.joinToString(" · ")
        SwitchEntry(device, detail, current = device.id == currentId)
    }

    /**
     * Menu hiérarchisé : chaque serveur Jellyfin/Emby (télécommandes enregistrées regroupées par
     * hôte et port), avec sous la télécommande actuelle les lecteurs du serveur ([players], cible
     * actuelle [currentPlayerId]) ; puis les autres lecteurs (Kodi, Chromecast…). [current] :
     * appareil ouvert, ajouté s'il n'est pas enregistré. Vide s'il n'y a rien vers quoi basculer.
     */
    fun menu(
        saved: List<Device>,
        current: Device?,
        currentId: String,
        players: List<PlaybackTarget> = emptyList(),
        currentPlayerId: String? = null,
    ): List<SwitchItem> {
        val unique = (saved + listOfNotNull(current)).distinctBy { it.id }
        val playerItems = players.distinctBy { it.id }
        if (unique.none { it.id != currentId } && playerItems.size < 2) return emptyList()
        val entries = unique.toEntries(currentId)
        val (servers, others) = entries.partition { it.device.kind in SERVER_KINDS }
        val groups = servers.groupBy { Triple(it.device.kind, it.device.host.lowercase(), it.device.port) }
        return buildList {
            groups.values.forEach { group ->
                // Un seul enregistrement pour ce serveur : il sert lui-même d'en-tête.
                val depth = if (group.size > 1) 1 else 0
                if (group.size > 1) add(SwitchItem.Header(group[0].device.kind, group[0].device.host))
                group.forEach { entry ->
                    val nested = entry.current && playerItems.isNotEmpty()
                    add(SwitchItem.Remote(entry, depth, checked = entry.current && !nested))
                    if (nested) {
                        playerItems.forEach { add(SwitchItem.Player(it, it.id == currentPlayerId, depth + 1)) }
                    }
                }
            }
            if (others.isNotEmpty()) {
                val nested = groups.isNotEmpty()
                if (nested) add(SwitchItem.Header(null, null))
                others.forEach { add(SwitchItem.Remote(it, if (nested) 1 else 0)) }
            }
        }
    }
}
