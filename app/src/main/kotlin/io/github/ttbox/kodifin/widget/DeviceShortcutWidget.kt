package io.github.ttbox.kodifin.widget

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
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
import androidx.glance.layout.Row
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.Text
import androidx.glance.text.TextAlign
import androidx.glance.text.TextStyle
import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.container

/** Réveil placé par [WidgetSizing.shortcutWake]. Aucune connexion à l'affichage. */
class DeviceShortcutWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Exact

    override suspend fun onDelete(context: Context, glanceId: GlanceId) = forgetWidget(context, glanceId)

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val widgetId = GlanceAppWidgetManager(context).getAppWidgetId(id)
        val models = context.container.widgetStore.models(widgetId)
        provideContent {
            val model by models.collectAsState(initial = null)
            GlanceTheme { Content(model ?: WidgetUiModel()) }
        }
    }

    @Composable
    private fun Content(m: WidgetUiModel) {
        val size = LocalSize.current
        Box(GlanceModifier.fillMaxSize().appWidgetBackground().cornerRadius(16.dp).background(GlanceTheme.colors.widgetBackground)) {
            when (WidgetSizing.shortcutWake(size.width, size.height, m.canWake)) {
                WakePlacement.NONE -> Open(m, GlanceModifier.fillMaxSize(), icon = true)
                WakePlacement.SIDE -> Row(GlanceModifier.fillMaxSize()) {
                    Open(m, GlanceModifier.defaultWeight().fillMaxHeight(), icon = size.height >= ICON_MIN_HEIGHT)
                    Wake(GlanceModifier.width(TOUCH).fillMaxHeight())
                }
                WakePlacement.BOTTOM -> Column(GlanceModifier.fillMaxSize()) {
                    Open(m, GlanceModifier.defaultWeight().fillMaxWidth(), icon = size.height >= ICON_MIN_HEIGHT + TOUCH)
                    Wake(GlanceModifier.height(TOUCH).fillMaxWidth())
                }
                // Dessinée après la zone d'ouverture : la pastille reçoit l'appui sur sa surface.
                WakePlacement.CORNER -> Box(GlanceModifier.fillMaxSize(), contentAlignment = Alignment.TopEnd) {
                    Open(m, GlanceModifier.fillMaxSize(), icon = size.height >= ICON_MIN_HEIGHT)
                    val pill = WidgetSizing.shortcutCornerWake(size.width, size.height)
                    Wake(GlanceModifier.size(pill).cornerRadius(pill / 2).background(GlanceTheme.colors.secondaryContainer), iconSize = WidgetSizing.icon(pill))
                }
            }
        }
    }

    @Composable
    private fun Open(m: WidgetUiModel, modifier: GlanceModifier, icon: Boolean) {
        val ctx = LocalContext.current
        Column(
            modifier.clickable(openRemote(ctx, m)).padding(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon) {
                Image(
                    ImageProvider(R.drawable.ic_widget_tv),
                    contentDescription = null,
                    colorFilter = ColorFilter.tint(GlanceTheme.colors.primary),
                    modifier = GlanceModifier.size(24.dp),
                )
            }
            Text(
                statusText(ctx, m) ?: m.deviceName,
                style = TextStyle(color = GlanceTheme.colors.onSurface, fontSize = 11.sp, textAlign = TextAlign.Center),
                maxLines = 2,
            )
        }
    }

    @Composable
    private fun Wake(modifier: GlanceModifier, iconSize: Dp = 20.dp) {
        Box(modifier.clickable(actionRunCallback<WakeAction>()), contentAlignment = Alignment.Center) {
            Image(
                ImageProvider(R.drawable.ic_widget_power),
                contentDescription = LocalContext.current.getString(R.string.widget_wake),
                colorFilter = ColorFilter.tint(GlanceTheme.colors.onSurface),
                modifier = GlanceModifier.size(iconSize),
            )
        }
    }

    private companion object {
        val TOUCH = 48.dp

        val ICON_MIN_HEIGHT = 64.dp
    }
}
