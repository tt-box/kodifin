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
        store.bind(2, "j")
        store.bind(3, "k")
        assertEquals(mapOf(1 to "j", 2 to "j", 3 to "k"), store.bindings())
        assertEquals(listOf(1, 2), store.widgetsOf("j"))
        assertEquals(emptyList<Int>(), store.widgetsOf("absent"))
        store.save(2, model)
        store.forget(listOf(1, 2))
        assertEquals(mapOf(3 to "k"), store.bindings())
        assertNull(store.deviceFor(1))
        assertNull(store.model(2))
    }
}
