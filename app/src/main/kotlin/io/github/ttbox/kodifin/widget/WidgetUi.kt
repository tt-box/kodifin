package io.github.ttbox.kodifin.widget

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.action.Action
import androidx.glance.action.clickable
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.size
import androidx.glance.text.TextStyle
import io.github.ttbox.kodifin.MainActivity

/** Bouton icône d'un widget (zone tactile de [touch], 48 dp minimum recommandés ; icône teintée selon le thème). */
@Composable
internal fun WidgetIconButton(icon: Int, label: Int, action: Action, touch: Dp = 48.dp, iconSize: Dp = 26.dp) {
    Box(GlanceModifier.size(touch).cornerRadius(touch / 2).clickable(action), contentAlignment = Alignment.Center) {
        Image(
            ImageProvider(icon),
            contentDescription = LocalContext.current.getString(label),
            colorFilter = ColorFilter.tint(GlanceTheme.colors.onSurface),
            modifier = GlanceModifier.size(iconSize),
        )
    }
}

@Composable
internal fun widgetSmallText() = TextStyle(color = GlanceTheme.colors.onSurfaceVariant, fontSize = 12.sp)

/**
 * Ouvre la télécommande de l'appareil du widget (par l'activité relais non exportée
 * [WidgetLaunchActivity]), ou l'application s'il n'en a pas.
 */
internal fun openRemote(context: Context, model: WidgetUiModel): Action =
    model.deviceId?.let { actionStartActivity(WidgetLaunchActivity.intent(context, it)) }
        ?: actionStartActivity(Intent(context, MainActivity::class.java))

/** État à signaler sous le nom de l'appareil (widgets sans lecture en cours), ou `null`. */
internal fun statusText(context: Context, m: WidgetUiModel): String? = m.status.labelRes()?.let(context::getString)
