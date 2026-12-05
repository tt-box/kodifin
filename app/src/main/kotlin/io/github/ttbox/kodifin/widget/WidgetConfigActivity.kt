package io.github.ttbox.kodifin.widget

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.container
import io.github.ttbox.kodifin.data.ThemeMode
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.ui.theme.KodifinTheme
import kotlinx.coroutines.launch

/** Choix de l'appareil piloté par un widget, à son ajout (ou en le reconfigurant). */
class WidgetConfigActivity : ComponentActivity() {
    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val widgetId = intent?.extras?.getInt(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            ?: AppWidgetManager.INVALID_APPWIDGET_ID
        // Retour sans choix : le widget n'est pas ajouté.
        setResult(RESULT_CANCELED, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }
        setContent {
            val themeMode by container.settings.theme.collectAsStateWithLifecycle(initialValue = ThemeMode.SYSTEM)
            val devices by container.devices.saved.collectAsStateWithLifecycle(initialValue = emptyList())
            KodifinTheme(themeMode = themeMode) {
                Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.widget_config_title)) }) }) { padding ->
                    LazyColumn(Modifier.fillMaxSize().padding(padding)) {
                        if (devices.isEmpty()) {
                            item { Text(stringResource(R.string.widget_config_empty), Modifier.padding(16.dp)) }
                        }
                        items(devices, key = { it.id }) { device ->
                            ListItem(
                                headlineContent = { Text(device.name) },
                                supportingContent = { Text(device.kind.label) },
                                modifier = Modifier.clickable { choose(widgetId, device) },
                            )
                        }
                    }
                }
            }
        }
    }

    private fun choose(widgetId: Int, device: Device) {
        val container = container
        lifecycleScope.launch {
            container.widgets.bind(widgetId, device.id)
            val connects = KodifinWidgetReceiver.connects(this@WidgetConfigActivity, widgetId)
            container.appScope.launch { if (connects) container.widgets.refresh(widgetId) else container.widgets.describe(widgetId) }
            setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
            finish()
        }
    }
}
