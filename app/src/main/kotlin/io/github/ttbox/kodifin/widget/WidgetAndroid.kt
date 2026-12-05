package io.github.ttbox.kodifin.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import androidx.glance.GlanceId
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.action.ActionCallback
import io.github.ttbox.kodifin.container
import io.github.ttbox.kodifin.model.RemoteKey
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Récepteur commun : contenu établi à l'ajout ([connects] : état relu sur l'appareil, sinon nom
 * et réveil seulement), widgets retirés oubliés.
 */
abstract class KodifinWidgetReceiver(private val connects: Boolean) : GlanceAppWidgetReceiver() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        super.onUpdate(context, appWidgetManager, appWidgetIds)
        val container = context.container
        container.appScope.launch {
            appWidgetIds.forEach { if (connects) container.widgets.refresh(it) else container.widgets.describe(it) }
        }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        val container = context.container
        container.appScope.launch { container.widgets.forget(appWidgetIds.toList()) }
    }

    companion object {
        /** Vrai si le widget [widgetId] affiche l'état de lecture (connexion à l'ajout). */
        fun connects(context: Context, widgetId: Int): Boolean =
            AppWidgetManager.getInstance(context).getAppWidgetInfo(widgetId)?.provider?.className == NowPlayingWidgetReceiver::class.java.name

        /** Widget Glance correspondant au fournisseur du widget Android [widgetId]. */
        fun widgetFor(context: Context, widgetId: Int): GlanceAppWidget? =
            when (AppWidgetManager.getInstance(context).getAppWidgetInfo(widgetId)?.provider?.className) {
                NowPlayingWidgetReceiver::class.java.name -> NowPlayingWidget()
                DeviceShortcutWidgetReceiver::class.java.name -> DeviceShortcutWidget()
                DpadWidgetReceiver::class.java.name -> DpadWidget()
                else -> null
            }
    }
}

class NowPlayingWidgetReceiver : KodifinWidgetReceiver(connects = true) {
    override val glanceAppWidget = NowPlayingWidget()
}

class DeviceShortcutWidgetReceiver : KodifinWidgetReceiver(connects = false) {
    override val glanceAppWidget = DeviceShortcutWidget()
}

class DpadWidgetReceiver : KodifinWidgetReceiver(connects = false) {
    override val glanceAppWidget = DpadWidget()
}

/** Redessine le widget Glance d'identifiant Android donné, quel que soit son type. */
class GlanceWidgetUpdater(private val context: Context) : WidgetUpdater {
    override suspend fun update(widgetId: Int) {
        val widget = KodifinWidgetReceiver.widgetFor(context, widgetId) ?: return
        val id = runCatching { GlanceAppWidgetManager(context).getGlanceIdBy(widgetId) }.getOrNull() ?: return
        widget.update(context, id)
    }
}

/**
 * Appui sur une commande : exécutée dans la portée de l'application (la connexion peut dépasser
 * le délai accordé à un récepteur), le widget est redessiné à la fin.
 */
abstract class WidgetActionCallback : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val widgetId = GlanceAppWidgetManager(context).getAppWidgetId(glanceId)
        val widgets = context.container.widgets
        context.container.appScope.launch { run(widgets, widgetId, parameters) }
    }

    protected abstract suspend fun run(widgets: WidgetCommands, widgetId: Int, parameters: ActionParameters)
}

/** Commande de lecture du widget « Lecture en cours ». */
abstract class PlaybackActionCallback(private val action: WidgetAction) : WidgetActionCallback() {
    override suspend fun run(widgets: WidgetCommands, widgetId: Int, parameters: ActionParameters) = widgets.act(widgetId, action)
}

class PlayPauseAction : PlaybackActionCallback(WidgetAction.PLAY_PAUSE)
class NextAction : PlaybackActionCallback(WidgetAction.NEXT)
class PreviousAction : PlaybackActionCallback(WidgetAction.PREVIOUS)
class VolumeUpAction : PlaybackActionCallback(WidgetAction.VOLUME_UP)
class VolumeDownAction : PlaybackActionCallback(WidgetAction.VOLUME_DOWN)
class RefreshAction : PlaybackActionCallback(WidgetAction.REFRESH)

/** Touche du pavé directionnel ([DpadWidget.KEY]). */
class KeyAction : WidgetActionCallback() {
    override suspend fun run(widgets: WidgetCommands, widgetId: Int, parameters: ActionParameters) {
        val key = parameters[DpadWidget.KEY]?.let { name -> RemoteKey.entries.firstOrNull { it.name == name } } ?: return
        widgets.key(widgetId, key)
    }
}

/** Réveil depuis le raccourci ; « Réveil envoyé » s'efface après quelques secondes. */
class WakeAction : WidgetActionCallback() {
    override suspend fun run(widgets: WidgetCommands, widgetId: Int, parameters: ActionParameters) {
        widgets.wake(widgetId)
        delay(WAKE_NOTICE_MS)
        widgets.describe(widgetId)
    }

    private companion object {
        const val WAKE_NOTICE_MS = 4_000L
    }
}
