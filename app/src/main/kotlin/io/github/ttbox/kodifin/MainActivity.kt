package io.github.ttbox.kodifin

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.ttbox.kodifin.data.ThemeMode
import io.github.ttbox.kodifin.ui.KodifinNavHost
import io.github.ttbox.kodifin.ui.theme.KodifinTheme

class MainActivity : ComponentActivity() {

    /** Lien reçu via « Partager » : proposé à l'envoi sur l'appareil choisi. */
    private val sharedUrl = mutableStateOf<String?>(null)

    /** Appareil à ouvrir directement (appui sur un widget). */
    private val openDevice = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Après une rotation ou une mort de processus, l'intent d'origine est toujours là :
        // le relire reproposerait un lien déjà envoyé. On restaure l'état sauvegardé à la place.
        sharedUrl.value = if (savedInstanceState == null) {
            extractUrl(intent)
        } else {
            savedInstanceState.getString(KEY_SHARED_URL)
        }
        if (savedInstanceState == null) openDevice.value = extractDevice(intent)
        setContent {
            val themeMode by container.settings.theme.collectAsStateWithLifecycle(initialValue = ThemeMode.SYSTEM)
            KodifinTheme(themeMode = themeMode) {
                KodifinNavHost(
                    sharedUrl = sharedUrl.value,
                    onSharedUrlConsumed = { sharedUrl.value = null },
                    openDeviceId = openDevice.value,
                    onOpenDeviceConsumed = { openDevice.value = null },
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_SHARED_URL, sharedUrl.value)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        extractUrl(intent)?.let { sharedUrl.value = it }
        extractDevice(intent)?.let { openDevice.value = it }
    }

    private fun extractUrl(intent: Intent?): String? = SharedLink.extract(
        action = intent?.action,
        text = intent?.getCharSequenceExtra(Intent.EXTRA_TEXT),
        launchedFromHistory = intent != null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0,
    )

    private fun extractDevice(intent: Intent?): String? =
        intent?.takeIf { it.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0 }
            ?.getStringExtra(EXTRA_DEVICE_ID)?.takeIf { it.isNotBlank() }

    companion object {
        private const val KEY_SHARED_URL = "shared_url"

        /** Identifiant de l'appareil dont la télécommande s'ouvre au lancement. */
        const val EXTRA_DEVICE_ID = "io.github.ttbox.kodifin.extra.DEVICE_ID"

        /** Ouvre la télécommande de [deviceId] (widgets). */
        fun remoteIntent(context: Context, deviceId: String): Intent =
            Intent(context, MainActivity::class.java)
                .setAction(ACTION_OPEN_REMOTE)
                // Une donnée distincte par appareil : un PendingIntent par widget, pas de mélange.
                .setData(Uri.fromParts("kodifin", "remote", deviceId))
                .putExtra(EXTRA_DEVICE_ID, deviceId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        private const val ACTION_OPEN_REMOTE = "io.github.ttbox.kodifin.action.OPEN_REMOTE"
    }
}
