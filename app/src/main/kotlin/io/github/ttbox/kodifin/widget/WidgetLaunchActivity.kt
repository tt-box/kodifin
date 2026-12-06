package io.github.ttbox.kodifin.widget

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import io.github.ttbox.kodifin.MainActivity
import io.github.ttbox.kodifin.container

/**
 * Relais non exporté (lancé uniquement par les PendingIntent des widgets de l'application) :
 * transmet l'appareil à ouvrir à [MainActivity] par un jeton interne ([WidgetLaunchTokens]),
 * puis se termine sans rien afficher.
 */
class WidgetLaunchActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val deviceId = intent?.getStringExtra(EXTRA_DEVICE_ID)?.takeIf { it.isNotBlank() }
        val target = if (deviceId != null && savedInstanceState == null) {
            MainActivity.openRemoteIntent(this, container.widgetLaunches.issue(deviceId))
        } else {
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(target)
        finish()
    }

    companion object {
        private const val EXTRA_DEVICE_ID = "io.github.ttbox.kodifin.extra.WIDGET_DEVICE_ID"

        /** Ouvre la télécommande de [deviceId] (PendingIntent d'un widget). */
        fun intent(context: Context, deviceId: String): Intent =
            Intent(context, WidgetLaunchActivity::class.java)
                // Une donnée distincte par appareil : un PendingIntent par widget, pas de mélange.
                .setData(Uri.fromParts("kodifin", "remote", deviceId))
                .putExtra(EXTRA_DEVICE_ID, deviceId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
    }
}
