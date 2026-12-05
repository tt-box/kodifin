package io.github.ttbox.kodifin.widget

import android.content.Context
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.text.Text
import androidx.glance.text.TextAlign
import androidx.glance.text.TextStyle
import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.container

/**
 * Widget « Raccourci appareil » (1 × 1) : ouvre la télécommande de l'appareil ; bouton de réveil
 * (Wake-on-LAN) quand il est configuré. Aucune connexion à l'affichage.
 */
class DeviceShortcutWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Single

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val widgetId = GlanceAppWidgetManager(context).getAppWidgetId(id)
        val models = context.container.widgetStore.models(widgetId)
        provideContent {
            val model by models.collectAsState(initial = null)
            val m = model ?: WidgetUiModel()
            val ctx = LocalContext.current
            GlanceTheme {
                Box(
                    GlanceModifier.fillMaxSize().appWidgetBackground().cornerRadius(16.dp)
                        .background(GlanceTheme.colors.widgetBackground).clickable(openRemote(ctx, m)),
                ) {
                    Column(
                        GlanceModifier.fillMaxSize().padding(6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Image(
                            ImageProvider(R.drawable.ic_widget_tv),
                            contentDescription = null,
                            colorFilter = ColorFilter.tint(GlanceTheme.colors.primary),
                            modifier = GlanceModifier.size(24.dp),
                        )
                        Text(
                            statusText(ctx, m) ?: m.deviceName,
                            style = TextStyle(color = GlanceTheme.colors.onSurface, fontSize = 11.sp, textAlign = TextAlign.Center),
                            maxLines = 2,
                        )
                    }
                    if (m.canWake) {
                        Box(GlanceModifier.fillMaxSize(), contentAlignment = Alignment.TopEnd) {
                            WidgetIconButton(R.drawable.ic_widget_power, R.string.widget_wake, actionRunCallback<WakeAction>(), touch = 28.dp, iconSize = 16.dp)
                        }
                    }
                }
            }
        }
    }
}
