package io.github.ttbox.kodifin.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.glance.GlanceId
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.action.ActionCallback
import io.github.ttbox.kodifin.container
import io.github.ttbox.kodifin.model.RemoteKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Récepteur commun. Aucun travail lancé hors du cycle de vie du récepteur : le contenu est
 * établi au choix de l'appareil ([WidgetConfigActivity]), les renommages et suppressions
 * d'appareils sont suivis par [WidgetCommands.followDevices] et l'oubli d'un widget retiré se
 * fait dans [GlanceAppWidget.onDelete] (exécuté par Glance tant que le récepteur est actif).
 */
abstract class KodifinWidgetReceiver : GlanceAppWidgetReceiver() {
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

class NowPlayingWidgetReceiver : KodifinWidgetReceiver() {
    override val glanceAppWidget = NowPlayingWidget()
}

class DeviceShortcutWidgetReceiver : KodifinWidgetReceiver() {
    override val glanceAppWidget = DeviceShortcutWidget()
}

class DpadWidgetReceiver : KodifinWidgetReceiver() {
    override val glanceAppWidget = DpadWidget()
}

/**
 * Widget retiré de l'écran d'accueil : association et contenu oubliés. Appelé depuis
 * [GlanceAppWidget.onDelete], donc pendant que Glance garde le récepteur actif ; borné.
 */
internal suspend fun forgetWidget(context: Context, id: GlanceId) {
    val widgetId = GlanceAppWidgetManager(context).getAppWidgetId(id)
    withTimeoutOrNull(WidgetCommands.ACTION_BUDGET_MS) { context.container.widgets.forget(listOf(widgetId)) }
}

/** Redessine le widget Glance d'identifiant Android donné, quel que soit son type. */
class GlanceWidgetUpdater(private val context: Context) : WidgetUpdater {
    override suspend fun update(widgetId: Int) {
        val widget = KodifinWidgetReceiver.widgetFor(context, widgetId) ?: return
        val id = runCatching { GlanceAppWidgetManager(context).getGlanceIdBy(widgetId) }.getOrNull() ?: return
        widget.update(context, id)
    }

    /**
     * Alarme inexacte, sans réveil (RTC) : un widget n'est vu qu'écran allumé ; aucune
     * autorisation d'alarme exacte requise. Une alarme par widget (code de requête), remplacée.
     */
    override fun scheduleRender(widgetId: Int, atMillis: Long) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val intent = WidgetRefreshReceiver.intent(context, WidgetRefreshReceiver.ACTION_RENDER, widgetId)
        val pending = PendingIntent.getBroadcast(
            context,
            widgetId,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        alarms.set(AlarmManager.RTC, atMillis, pending)
    }
}

/**
 * Récepteur interne (non exporté) des widgets : nouveau rendu programmé ([ACTION_RENDER], état
 * devenu périmé) et première lecture de l'état après le choix de l'appareil ([ACTION_REFRESH]).
 * Le travail se fait sous [goAsync] : le système garde le processus actif jusqu'à sa fin (borné
 * par [WidgetCommands.ACTION_BUDGET_MS], bien en deçà de la limite d'un récepteur en arrière-plan),
 * contrairement à un travail lancé dans la portée de l'application après la fin de l'activité.
 */
class WidgetRefreshReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val widgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return
        val action = intent.action
        if (action != ACTION_RENDER && action != ACTION_REFRESH) return
        val app = context.applicationContext
        val result = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            try {
                withTimeoutOrNull(WidgetCommands.ACTION_BUDGET_MS) {
                    if (action == ACTION_REFRESH) app.container.widgets.refresh(widgetId) else GlanceWidgetUpdater(app).update(widgetId)
                }
            } finally {
                result.finish()
            }
        }
    }

    companion object {
        const val ACTION_RENDER = "io.github.ttbox.kodifin.widget.RENDER"
        const val ACTION_REFRESH = "io.github.ttbox.kodifin.widget.REFRESH"

        fun intent(context: Context, action: String, widgetId: Int): Intent =
            Intent(context, WidgetRefreshReceiver::class.java)
                .setAction(action)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
    }
}

/**
 * Appui sur une commande : exécutée DANS [onAction], que Glance garde actif (récepteur en cours
 * ou tâche de fond) jusqu'à son retour, et bornée par [WidgetCommands.ACTION_BUDGET_MS] ; le
 * widget est redessiné à la fin. Rien n'est lancé dans la portée de l'application : un processus
 * mis en cache pourrait être gelé ou tué en pleine commande.
 */
abstract class WidgetActionCallback : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val widgetId = GlanceAppWidgetManager(context).getAppWidgetId(glanceId)
        val widgets = context.container.widgets
        withTimeoutOrNull(WidgetCommands.ACTION_BUDGET_MS) { run(widgets, widgetId, parameters) }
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
