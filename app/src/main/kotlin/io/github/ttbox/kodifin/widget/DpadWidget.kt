package io.github.ttbox.kodifin.widget

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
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
import androidx.glance.layout.RowScope
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.padding
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.container
import io.github.ttbox.kodifin.model.RemoteKey

/**
 * Widget « Pavé directionnel » : flèches, validation, ouverture de la télécommande et état
 * (2 × 2), plus nom de l'appareil, retour, accueil et volume (3 × 3). La connexion reste ouverte
 * quelques secondes entre deux appuis.
 */
class DpadWidget : GlanceAppWidget() {
    /** Taille réelle : les touches sont dimensionnées sur la place disponible ([WidgetSizing]). */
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
        val ctx = LocalContext.current
        val size = LocalSize.current
        val large = size.height >= LARGE.height && size.width >= LARGE.width
        val status = statusText(ctx, m)
        val header = when {
            large -> WidgetSizing.DPAD_HEADER
            status != null -> WidgetSizing.STATUS_LINE
            else -> 0.dp
        }
        val touch = WidgetSizing.dpadKey(size.width, size.height, header)
        Column(
            GlanceModifier.fillMaxSize().appWidgetBackground().cornerRadius(16.dp)
                .background(GlanceTheme.colors.widgetBackground).padding(WidgetSizing.DPAD_PADDING),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (large) {
                Column(GlanceModifier.fillMaxWidth().clickable(openRemote(ctx, m)), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(m.deviceName, style = TextStyle(color = GlanceTheme.colors.onSurface, fontSize = 13.sp, fontWeight = FontWeight.Medium), maxLines = 1)
                    status?.let { Text(it, style = widgetSmallText(), maxLines = 1) }
                }
            } else if (status != null) {
                // Petit format : l'état (injoignable, réseau non autorisé…) reste signalé ; un appui
                // ouvre la télécommande.
                Text(status, style = widgetSmallText(), maxLines = 1, modifier = GlanceModifier.clickable(openRemote(ctx, m)))
            }
            val volume = large && m.canVolume
            Row(GlanceModifier.fillMaxWidth().defaultWeight(), verticalAlignment = Alignment.CenterVertically) {
                Cell {
                    if (large) {
                        KeyButton(RemoteKey.BACK, R.drawable.ic_widget_back, R.string.widget_back, touch)
                    } else {
                        // Petit format : accès à la télécommande complète (nom, état, autres touches).
                        WidgetIconButton(R.drawable.ic_widget_tv, R.string.widget_open_remote, openRemote(ctx, m), touch, WidgetSizing.icon(touch))
                    }
                }
                Cell { KeyButton(RemoteKey.UP, R.drawable.ic_widget_up, R.string.widget_up, touch) }
                Cell { if (large) KeyButton(RemoteKey.HOME, R.drawable.ic_widget_home, R.string.widget_home, touch) }
            }
            Row(GlanceModifier.fillMaxWidth().defaultWeight(), verticalAlignment = Alignment.CenterVertically) {
                Cell { KeyButton(RemoteKey.LEFT, R.drawable.ic_widget_left, R.string.widget_left, touch) }
                Cell { KeyButton(RemoteKey.SELECT, R.drawable.ic_widget_ok, R.string.widget_ok, touch) }
                Cell { KeyButton(RemoteKey.RIGHT, R.drawable.ic_widget_right, R.string.widget_right, touch) }
            }
            Row(GlanceModifier.fillMaxWidth().defaultWeight(), verticalAlignment = Alignment.CenterVertically) {
                Cell { if (volume) KeyButton(RemoteKey.VOLUME_DOWN, R.drawable.ic_widget_volume_down, R.string.widget_volume_down, touch) }
                Cell { KeyButton(RemoteKey.DOWN, R.drawable.ic_widget_down, R.string.widget_down, touch) }
                Cell { if (volume) KeyButton(RemoteKey.VOLUME_UP, R.drawable.ic_widget_volume_up, R.string.widget_volume_up, touch) }
            }
        }
    }

    @Composable
    private fun RowScope.Cell(content: @Composable () -> Unit) {
        Box(GlanceModifier.defaultWeight().fillMaxSize(), contentAlignment = Alignment.Center) { content() }
    }

    @Composable
    private fun KeyButton(key: RemoteKey, icon: Int, label: Int, touch: Dp) =
        WidgetIconButton(icon, label, actionRunCallback<KeyAction>(actionParametersOf(KEY to key.name)), touch, WidgetSizing.icon(touch))

    companion object {
        /** Seuil de disposition (taille réelle) ; en deçà : flèches et validation. 3 × 3 : nom de l'appareil, retour, accueil et volume en plus. */
        val LARGE = DpSize(180.dp, 180.dp)

        /** Paramètre d'action : nom de la [RemoteKey] envoyée. */
        val KEY = ActionParameters.Key<String>("key")
    }
}
