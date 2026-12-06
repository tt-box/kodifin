package io.github.ttbox.kodifin

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.ttbox.kodifin.data.ThemeMode
import io.github.ttbox.kodifin.ui.KodifinNavHost
import io.github.ttbox.kodifin.ui.theme.KodifinTheme
import io.github.ttbox.kodifin.widget.WidgetLaunchActivity
import io.github.ttbox.kodifin.widget.WidgetLaunchTokens
import kotlinx.coroutines.flow.Flow

class MainActivity : ComponentActivity() {

    /** Lien reçu via « Partager » : proposé à l'envoi sur l'appareil choisi. */
    private val sharedUrl = mutableStateOf<String?>(null)

    /** Appareil à ouvrir directement (appui sur un widget, via le relais [WidgetLaunchActivity]). */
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
        val themeFlow: Flow<ThemeMode?> = container.settings.theme
        setContent {
            // Rien n'est dessiné avant la lecture du réglage : un thème initial arbitraire
            // basculerait visiblement quand le thème forcé arrive.
            val themeMode = themeFlow.collectAsStateWithLifecycle(initialValue = null).value
            if (themeMode != null) KodifinTheme(themeMode = themeMode) {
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

    /**
     * Appareil demandé par un widget. MainActivity est exportée : l'identifiant n'est jamais lu
     * dans l'intent, seulement un jeton à usage unique émis par le relais non exporté
     * [WidgetLaunchActivity] dans ce processus (une autre application ne peut pas en fabriquer).
     */
    private fun extractDevice(intent: Intent?): String? =
        intent?.takeIf { it.action == ACTION_OPEN_REMOTE && it.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0 }
            ?.getStringExtra(EXTRA_LAUNCH_TOKEN)
            ?.let(container.widgetLaunches::consume)

    companion object {
        private const val KEY_SHARED_URL = "shared_url"

        /** Jeton interne ([WidgetLaunchTokens]) désignant l'appareil dont la télécommande s'ouvre. */
        private const val EXTRA_LAUNCH_TOKEN = "io.github.ttbox.kodifin.extra.LAUNCH_TOKEN"

        /** Ouvre la télécommande désignée par [token] (réservé au relais des widgets). */
        internal fun openRemoteIntent(context: Context, token: String): Intent =
            Intent(context, MainActivity::class.java)
                .setAction(ACTION_OPEN_REMOTE)
                .putExtra(EXTRA_LAUNCH_TOKEN, token)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        private const val ACTION_OPEN_REMOTE = "io.github.ttbox.kodifin.action.OPEN_REMOTE"
    }
}
