package io.github.ttbox.kodifin.widget

import android.content.Context
import androidx.compose.runtime.Composable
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

/**
 * Widget « Raccourci appareil » (1 × 1) : ouvre la télécommande de l'appareil ; bouton de réveil
 * (Wake-on-LAN) quand il est configuré, dans une zone distincte de 48 dp (à droite si la largeur
 * le permet, sinon en bas) qui ne chevauche pas celle d'ouverture. Aucune connexion à l'affichage.
 */
class DeviceShortcutWidget : GlanceAppWidget() {
    /** Taille réelle : la disposition dépend de la place disponible. */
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
            when {
                !m.canWake -> Open(m, GlanceModifier.fillMaxSize(), icon = true)
                size.width >= SIDE_BY_SIDE_WIDTH -> Row(GlanceModifier.fillMaxSize()) {
                    Open(m, GlanceModifier.defaultWeight().fillMaxHeight(), icon = size.height >= ICON_MIN_HEIGHT)
                    Wake(GlanceModifier.width(TOUCH).fillMaxHeight())
                }
                else -> Column(GlanceModifier.fillMaxSize()) {
                    Open(m, GlanceModifier.defaultWeight().fillMaxWidth(), icon = size.height >= ICON_MIN_HEIGHT + TOUCH)
                    Wake(GlanceModifier.height(TOUCH).fillMaxWidth())
                }
            }
        }
    }

    /** Zone d'ouverture de la télécommande : icône (si la place le permet) et nom ou état. */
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

    /** Zone de réveil, séparée de la zone d'ouverture. */
    @Composable
    private fun Wake(modifier: GlanceModifier) {
        Box(modifier.clickable(actionRunCallback<WakeAction>()), contentAlignment = Alignment.Center) {
            Image(
                ImageProvider(R.drawable.ic_widget_power),
                contentDescription = LocalContext.current.getString(R.string.widget_wake),
                colorFilter = ColorFilter.tint(GlanceTheme.colors.onSurface),
                modifier = GlanceModifier.size(20.dp),
            )
        }
    }

    private companion object {
        /** Zone tactile minimale recommandée. */
        val TOUCH = 48.dp

        /** Largeur à partir de laquelle le réveil se place à droite plutôt qu'en bas. */
        val SIDE_BY_SIDE_WIDTH = 100.dp

        /** Hauteur de la zone d'ouverture en dessous de laquelle l'icône est masquée. */
        val ICON_MIN_HEIGHT = 64.dp
    }
}
