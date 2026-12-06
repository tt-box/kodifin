package io.github.ttbox.kodifin.widget

import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.connection.DeviceOptions
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetUiModelTest {
    private val kodi = Device("k", "TV du salon", DeviceKind.KODI, "10.0.0.2")

    @Test
    fun `libelle de chaque etat`() {
        assertEquals(R.string.widget_not_configured, WidgetStatus.NOT_CONFIGURED.labelRes())
        assertEquals(R.string.widget_device_missing, WidgetStatus.DEVICE_MISSING.labelRes())
        assertEquals(R.string.widget_offline, WidgetStatus.OFFLINE.labelRes())
        assertEquals(R.string.widget_network_blocked, WidgetStatus.NETWORK_BLOCKED.labelRes())
        assertEquals(R.string.widget_error, WidgetStatus.ERROR.labelRes())
        assertEquals(R.string.widget_wake_sent, WidgetStatus.WAKE_SENT.labelRes())
        assertNull(WidgetStatus.LOADING.labelRes())
        assertNull(WidgetStatus.READY.labelRes())
    }

    @Test
    fun `etat perime`() {
        val ready = WidgetUiModel(deviceId = "k", status = WidgetStatus.READY, updatedAt = 10_000)
        assertFalse(ready.isStale(10_000 + WidgetUiModel.STALE_AFTER_MS))
        assertTrue(ready.isStale(10_001 + WidgetUiModel.STALE_AFTER_MS))
        // Horloge revenue en arrière : pas périmé.
        assertFalse(ready.isStale(0))
        // Jamais lu : à actualiser.
        assertTrue(ready.copy(updatedAt = null).isStale(10_000))
        // Non pilotable (injoignable…) : « Actualiser » est déjà proposé.
        assertFalse(ready.copy(status = WidgetStatus.OFFLINE).isStale(Long.MAX_VALUE))
        assertTrue(ready.copy(status = WidgetStatus.ERROR).isStale(Long.MAX_VALUE))
    }

    @Test
    fun `contenu apres modification des appareils`() {
        val previous = WidgetUiModel(deviceId = "k", deviceName = "TV du salon", status = WidgetStatus.OFFLINE, title = "Film", updatedAt = 5)
        val renamed = kodi.copy(name = "Salon", extras = mapOf(DeviceOptions.WOL_MAC to "AA:BB:CC:DD:EE:FF"))
        assertEquals(
            previous.copy(deviceName = "Salon", canWake = true),
            WidgetCommands.synced(previous, "k", renamed),
        )
        // États transitoires ou devenus faux : « prêt ».
        listOf(WidgetStatus.LOADING, WidgetStatus.WAKE_SENT, WidgetStatus.DEVICE_MISSING, WidgetStatus.NOT_CONFIGURED).forEach {
            assertEquals(WidgetStatus.READY, WidgetCommands.synced(previous.copy(status = it), "k", kodi).status)
        }
        val missing = WidgetCommands.synced(previous, "k", null)
        assertEquals(WidgetStatus.DEVICE_MISSING, missing.status)
        assertEquals("k", missing.deviceId)
        assertNull(missing.title)
        // Aucun contenu ou contenu d'un autre appareil : description neuve.
        assertEquals(WidgetUiModel.placeholder(kodi, WidgetStatus.READY), WidgetCommands.synced(null, "k", kodi))
        assertEquals(
            WidgetUiModel.placeholder(kodi, WidgetStatus.READY),
            WidgetCommands.synced(previous.copy(deviceId = "autre"), "k", kodi),
        )
    }
}
