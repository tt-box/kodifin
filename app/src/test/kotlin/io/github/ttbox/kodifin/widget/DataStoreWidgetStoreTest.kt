package io.github.ttbox.kodifin.widget

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DataStoreWidgetStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `association, contenu et oubli`() = runTest {
        val file = tmp.newFolder().resolve("widgets.preferences_pb")
        val store = DataStoreWidgetStore(DataStoreWidgetStore.createStore(backgroundScope) { file })
        assertNull(store.deviceFor(1))
        store.bind(1, "k")
        val model = WidgetUiModel(deviceId = "k", deviceName = "TV", status = WidgetStatus.READY, title = "Film", playing = true)
        store.save(1, model)
        assertEquals("k", store.deviceFor(1))
        assertEquals(model, store.model(1))
        assertEquals(model, store.models(1).first())
        // Même appareil : contenu gardé ; autre appareil : contenu effacé.
        store.bind(1, "k")
        assertEquals(model, store.model(1))
        store.bind(1, "j")
        assertNull(store.model(1))
        store.save(2, model)
        store.forget(listOf(1, 2))
        assertNull(store.deviceFor(1))
        assertNull(store.model(2))
    }
}
