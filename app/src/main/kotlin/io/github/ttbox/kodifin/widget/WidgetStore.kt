package io.github.ttbox.kodifin.widget

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.ttbox.kodifin.data.DeviceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import java.io.File

/** Association widget → appareil et dernier contenu affiché, par identifiant de widget Android. */
interface WidgetStore {
    suspend fun deviceFor(widgetId: Int): String?

    /** Toutes les associations widget → appareil. */
    suspend fun bindings(): Map<Int, String>

    /** Widgets associés à l'appareil [deviceId] (recherche inverse). */
    suspend fun widgetsOf(deviceId: String): List<Int> = bindings().filterValues { it == deviceId }.keys.sorted()
    suspend fun bind(widgetId: Int, deviceId: String)
    suspend fun forget(widgetIds: Collection<Int>)
    suspend fun model(widgetId: Int): WidgetUiModel?
    suspend fun save(widgetId: Int, model: WidgetUiModel)
    fun models(widgetId: Int): Flow<WidgetUiModel?>
}

/** [WidgetStore] en Preferences DataStore (fichier distinct des appareils et des réglages). */
class DataStoreWidgetStore(private val store: DataStore<Preferences>) : WidgetStore {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun deviceFor(widgetId: Int): String? = store.data.first()[deviceKey(widgetId)]

    override suspend fun bindings(): Map<Int, String> =
        store.data.first().asMap().mapNotNull { (key, value) ->
            val id = key.name.removePrefix(DEVICE_PREFIX).takeIf { key.name.startsWith(DEVICE_PREFIX) }?.toIntOrNull()
            if (id != null && value is String) id to value else null
        }.toMap()

    override suspend fun bind(widgetId: Int, deviceId: String) {
        store.edit {
            if (it[deviceKey(widgetId)] != deviceId) it.remove(modelKey(widgetId))
            it[deviceKey(widgetId)] = deviceId
        }
    }

    override suspend fun forget(widgetIds: Collection<Int>) {
        store.edit { prefs ->
            widgetIds.forEach {
                prefs.remove(deviceKey(it))
                prefs.remove(modelKey(it))
            }
        }
    }

    override suspend fun model(widgetId: Int): WidgetUiModel? = decode(store.data.first()[modelKey(widgetId)])

    override suspend fun save(widgetId: Int, model: WidgetUiModel) {
        store.edit { it[modelKey(widgetId)] = json.encodeToString(WidgetUiModel.serializer(), model) }
    }

    override fun models(widgetId: Int): Flow<WidgetUiModel?> = store.data.map { decode(it[modelKey(widgetId)]) }

    private fun decode(raw: String?): WidgetUiModel? =
        raw?.let { runCatching { json.decodeFromString(WidgetUiModel.serializer(), it) }.getOrNull() }

    companion object {
        const val FILE_NAME = "kodifin_widgets"

        private const val DEVICE_PREFIX = "device_"

        private fun deviceKey(id: Int) = stringPreferencesKey("$DEVICE_PREFIX$id")
        private fun modelKey(id: Int) = stringPreferencesKey("model_$id")

        fun createStore(
            scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
            produceFile: () -> File,
        ): DataStore<Preferences> = PreferenceDataStoreFactory.create(
            corruptionHandler = DeviceRepository.corruptionHandler(),
            scope = scope,
            produceFile = produceFile,
        )
    }
}
