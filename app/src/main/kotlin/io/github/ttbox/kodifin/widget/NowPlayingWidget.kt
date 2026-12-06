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
import androidx.glance.action.Action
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
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.container

/**
 * Widget « Lecture en cours » : titre en cours et commandes de lecture d'un appareil choisi.
 * Contenu lu dans le [WidgetStore] (mis à jour par [WidgetCommands]), jamais d'interrogation
 * périodique : l'état est relu à l'ajout, à chaque appui et sur « Actualiser ».
 */
class NowPlayingWidget : GlanceAppWidget() {
    /** Taille réelle : les boutons sont dimensionnés sur la place disponible ([WidgetSizing]). */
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
    private fun Content(model: WidgetUiModel) {
        val context = LocalContext.current
        val size = LocalSize.current
        val large = size.height >= LARGE.height
        val wide = size.width >= WIDE.width
        val open = openRemote(context, model)
        val touch = if (large) WidgetSizing.nowPlayingLarge(size.width) else WidgetSizing.nowPlayingCompact(size.height)
        val paddingV = if (large) 8.dp else WidgetSizing.nowPlayingPaddingV(size.height)
        Column(
            GlanceModifier.fillMaxSize().appWidgetBackground().cornerRadius(16.dp)
                .background(GlanceTheme.colors.widgetBackground).padding(horizontal = WidgetSizing.NOW_PLAYING_PADDING_H, vertical = paddingV),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(GlanceModifier.defaultWeight().clickable(open)) {
                    if (large) {
                        Text(model.deviceName, style = small(), maxLines = 1)
                    }
                    Text(headline(context, model), style = TextStyle(color = GlanceTheme.colors.onSurface, fontSize = 15.sp, fontWeight = FontWeight.Medium), maxLines = if (large) 2 else 1)
                    val sub = secondLine(context, model, large)
                    if (sub != null) Text(sub, style = small(), maxLines = 1)
                }
                if (!large) {
                    Spacer(GlanceModifier.width(4.dp))
                    Controls(model, wide, touch)
                }
            }
            if (large) {
                Spacer(GlanceModifier.size(6.dp))
                Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalAlignment = Alignment.CenterHorizontally) {
                    if (model.controllable && model.canVolume) {
                        IconButton(R.drawable.ic_widget_volume_down, R.string.widget_volume_down, actionRunCallback<VolumeDownAction>(), touch)
                    }
                    Controls(model, wide = true, touch)
                    if (model.controllable && model.canVolume) {
                        IconButton(R.drawable.ic_widget_volume_up, R.string.widget_volume_up, actionRunCallback<VolumeUpAction>(), touch)
                    }
                }
            }
        }
    }

    /**
     * Précédent / lecture-pause / suivant, ou « Actualiser » quand l'appareil n'est pas joint ou
     * que l'état affiché est périmé (lecture/pause pourrait montrer la mauvaise icône).
     */
    @Composable
    private fun Controls(model: WidgetUiModel, wide: Boolean, touch: Dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (!model.controllable || !model.canPlayPause || model.isStale(System.currentTimeMillis())) {
                if (model.status != WidgetStatus.NOT_CONFIGURED && model.status != WidgetStatus.DEVICE_MISSING) {
                    IconButton(R.drawable.ic_widget_refresh, R.string.widget_refresh, actionRunCallback<RefreshAction>(), touch)
                }
                return@Row
            }
            if (wide && model.canSkip) IconButton(R.drawable.ic_widget_previous, R.string.widget_previous, actionRunCallback<PreviousAction>(), touch)
            IconButton(
                if (model.playing) R.drawable.ic_widget_pause else R.drawable.ic_widget_play,
                if (model.playing) R.string.widget_pause else R.string.widget_play,
                actionRunCallback<PlayPauseAction>(),
                touch,
            )
            if (wide && model.canSkip) IconButton(R.drawable.ic_widget_next, R.string.widget_next, actionRunCallback<NextAction>(), touch)
        }
    }

    @Composable
    private fun IconButton(icon: Int, label: Int, action: Action, touch: Dp) =
        WidgetIconButton(icon, label, action, touch, WidgetSizing.icon(touch))

    @Composable
    private fun small() = widgetSmallText()

    companion object {
        /** Seuils de disposition (taille réelle) ; en deçà : titre et lecture/pause. 4 × 1 : précédent et suivant en plus. */
        val WIDE = DpSize(250.dp, 40.dp)

        /** 4 × 2 : appareil, titre sur deux lignes, sous-titre, commandes et volume. */
        val LARGE = DpSize(250.dp, 110.dp)

        fun headline(context: Context, m: WidgetUiModel): String = when (m.status) {
            WidgetStatus.NOT_CONFIGURED -> context.getString(R.string.widget_not_configured)
            WidgetStatus.DEVICE_MISSING -> context.getString(R.string.widget_device_missing)
            else -> m.title ?: m.deviceName
        }

        /** Sous-titre, ou état (attente, injoignable…) ; le nom de l'appareil quand rien ne joue. */
        fun secondLine(context: Context, m: WidgetUiModel, large: Boolean): String? = when (m.status) {
            WidgetStatus.LOADING -> context.getString(R.string.widget_loading)
            WidgetStatus.OFFLINE -> context.getString(R.string.widget_offline)
            WidgetStatus.NETWORK_BLOCKED -> context.getString(R.string.widget_network_blocked)
            WidgetStatus.ERROR -> context.getString(R.string.widget_error)
            WidgetStatus.READY -> when {
                m.title == null -> context.getString(R.string.widget_nothing_playing)
                m.subtitle != null -> m.subtitle
                !large -> m.deviceName
                else -> null
            }
            else -> null
        }
    }
}
