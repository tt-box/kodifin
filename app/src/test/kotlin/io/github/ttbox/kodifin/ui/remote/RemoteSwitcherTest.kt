package io.github.ttbox.kodifin.ui.remote

import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.PlaybackTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sélecteur des télécommandes enregistrées dans la barre du haut. */
class RemoteSwitcherTest {
    private val thor = Device("j", "thor", DeviceKind.JELLYFIN, "192.168.30.30")
    private val ko = Device("k", "ko", DeviceKind.KODI, "bragi.home.loc")
    private val salon = Device("c", "Salon", DeviceKind.CHROMECAST, "192.168.30.54")

    @Test
    fun `saved devices keep their order and mark the current one`() {
        val entries = RemoteSwitcher.entries(listOf(thor, ko, salon, ko), "k")
        assertEquals(listOf("thor", "ko", "Salon"), entries.map { it.device.name })
        assertEquals(listOf(false, true, false), entries.map { it.current })
        assertEquals("Jellyfin · 192.168.30.30", entries[0].detail)
        // Chromecast sans adresse enregistrée : pas de séparateur orphelin.
        assertEquals("Chromecast", RemoteSwitcher.entries(listOf(thor, salon.copy(host = "")), "j")[1].detail)
    }

    private val thorTv = Device("j2", "TV salon", DeviceKind.JELLYFIN, "192.168.30.30", extras = mapOf("sessionId" to "tv"))
    private val tv = PlaybackTarget("tv", "Jellyfin Tizen – TV")
    private val web = PlaybackTarget("web", "Jellyfin Web – Firefox")

    @Test
    fun `menu groups remotes of one server and nests its players under the current one`() {
        val items = RemoteSwitcher.menu(listOf(ko, thor, salon, thorTv), thor, "j", listOf(tv, web), "web")
        assertEquals(
            listOf(
                SwitchItem.Header(DeviceKind.JELLYFIN, "192.168.30.30"),
                "R:thor:1", "P:tv:2", "P:web:2", "R:TV salon:1",
                SwitchItem.Header(null, null), "R:ko:1", "R:Salon:1",
            ),
            items.map {
                when (it) {
                    is SwitchItem.Header -> it
                    is SwitchItem.Remote -> "R:${it.entry.device.name}:${it.depth}"
                    is SwitchItem.Player -> "P:${it.target.id}:${it.depth}"
                }
            },
        )
        assertTrue((items[3] as SwitchItem.Player).current)
        // Une seule coche : le lecteur piloté, pas la télécommande qui le contient.
        assertEquals(false, (items[1] as SwitchItem.Remote).checked)
        assertEquals(true, RemoteSwitcher.menu(listOf(ko, thor), thor, "j").filterIsInstance<SwitchItem.Remote>().first().checked)
    }

    @Test
    fun `single server remote is its own header, players alone still give a menu`() {
        val items = RemoteSwitcher.menu(listOf(thor), thor, "j", listOf(tv, web), "tv")
        assertEquals(listOf(0, 1, 1), items.map { it.depth })
        assertTrue(RemoteSwitcher.menu(listOf(thor), thor, "j", listOf(tv), "tv").isEmpty())
        // Sans serveur : les lecteurs ne sont pas sous un en-tête « Autres lecteurs ».
        assertEquals(listOf(0, 0), RemoteSwitcher.menu(listOf(ko, salon), ko, "k").map { it.depth })
    }

    @Test
    fun `no menu without another device`() {
        assertTrue(RemoteSwitcher.entries(emptyList(), "k").isEmpty())
        assertTrue(RemoteSwitcher.entries(listOf(ko), "k").isEmpty())
        // Appareil ouvert non enregistré (détecté sur le réseau) : les enregistrés restent proposés.
        assertEquals(1, RemoteSwitcher.entries(listOf(thor), "x").size)
    }
}
