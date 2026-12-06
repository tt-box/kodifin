package io.github.ttbox.kodifin.widget

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class WidgetConfigActivity : ComponentActivity() {
    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val widgetId = intent?.extras?.getInt(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            ?: AppWidgetManager.INVALID_APPWIDGET_ID
        // Retour sans choix : le widget n'est pas ajouté.
        setResult(RESULT_CANCELED, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
        // Activité exportée : on ne configure qu'un widget de cette application.
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID || !ownsWidget(widgetId)) {
            finish()
            return
        }
        val themeFlow: Flow<ThemeMode?> = container.settings.theme
        setContent {
            // Comme MainActivity : rien n'est dessiné avant la lecture du thème, qui sinon basculerait visiblement.
            val themeMode = themeFlow.collectAsStateWithLifecycle(initialValue = null).value
            // null tant que le fichier des appareils n'est pas lu : « Aucun appareil » serait faux.
            val devices by container.devices.saved.collectAsStateWithLifecycle<List<Device>?>(initialValue = null)
            if (themeMode != null) KodifinTheme(themeMode = themeMode) {
                Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.widget_config_title)) }) }) { padding ->
                    val list = devices
                    LazyColumn(Modifier.fillMaxSize().padding(padding)) {
                        when {
                            list == null -> item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                            list.isEmpty() -> item { Text(stringResource(R.string.widget_config_empty), Modifier.padding(16.dp)) }
                        }
                        items(list.orEmpty(), key = { it.id }) { device ->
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

    private fun ownsWidget(widgetId: Int): Boolean =
        AppWidgetManager.getInstance(this).getAppWidgetInfo(widgetId)?.provider?.packageName == packageName

    /** Un second appui est ignoré. */
    private var choosing = false

    /**
     * Association écrite AVANT de terminer l'activité, pour que le premier rendu ne montre pas « Non
     * configuré ». La première lecture de l'état est confiée au récepteur interne ([WidgetRefreshReceiver],
     * goAsync) : l'activité terminée, le processus en cache pourrait être gelé en pleine connexion.
     */
    private fun choose(widgetId: Int, device: Device) {
        if (isFinishing || choosing) return
        choosing = true
        val container = container
        val connects = KodifinWidgetReceiver.connects(this, widgetId)
        lifecycleScope.launch {
            // Une écriture en échec ne doit pas tuer le processus : le widget s'affichera « Non configuré ».
            try {
                withTimeoutOrNull(BIND_TIMEOUT_MS) {
                    if (connects) container.widgets.bind(widgetId, device.id) else container.widgets.configure(widgetId, device.id, readState = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            if (connects) {
                sendBroadcast(WidgetRefreshReceiver.intent(this@WidgetConfigActivity, WidgetRefreshReceiver.ACTION_REFRESH, widgetId))
            }
            setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
            finish()
        }
    }

    private companion object {
        /** Écritures locales seulement. */
        const val BIND_TIMEOUT_MS = 5_000L
    }
}
