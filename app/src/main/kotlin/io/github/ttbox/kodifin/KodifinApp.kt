package io.github.ttbox.kodifin

import io.github.ttbox.kodifin.data.LocalShare
import io.github.ttbox.kodifin.data.AndroidLocalShare
import android.app.Application
import android.content.Context
import androidx.datastore.preferences.preferencesDataStoreFile
import io.github.ttbox.kodifin.connection.AndroidNetworkInfo
import io.github.ttbox.kodifin.controller.AndroidPlatformControllers
import io.github.ttbox.kodifin.controller.ControllerFactory
import io.github.ttbox.kodifin.data.DeviceRepository
import io.github.ttbox.kodifin.data.KeystoreSecretStore
import io.github.ttbox.kodifin.data.SettingsRepository
import io.github.ttbox.kodifin.data.SecretStore
import io.github.ttbox.kodifin.discovery.androidDiscoveryManager
import io.github.ttbox.kodifin.model.kodifinHttpClient
import io.github.ttbox.kodifin.ui.remote.PanePreferences
import io.github.ttbox.kodifin.assistant.AndroidAppFunctionsToggle
import io.github.ttbox.kodifin.assistant.AssistantCommands
import io.github.ttbox.kodifin.assistant.AssistantGate
import io.github.ttbox.kodifin.ui.remote.remoteDependencies
import io.github.ttbox.kodifin.voice.AndroidSpeechRecognizer
import io.github.ttbox.kodifin.remote.OneShotRemote
import io.github.ttbox.kodifin.widget.DataStoreWidgetStore
import io.github.ttbox.kodifin.widget.GlanceWidgetUpdater
import io.github.ttbox.kodifin.widget.WidgetCommands
import io.github.ttbox.kodifin.widget.WidgetStore
import kotlinx.coroutines.flow.first
import io.github.ttbox.kodifin.voice.SpeechRecognizerPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient

/**
 * Conteneur d'injection manuel : pas de framework DI, pas de SDK d'analyse,
 * pas de rapport de plantage. Rien ne quitte le réseau local sauf plex.tv
 * (liaison de compte, à la demande de l'utilisateur).
 */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    /** Redirections suivies uniquement vers le même hôte : jetons et mots de passe ne fuient pas. */
    val http: OkHttpClient = kodifinHttpClient()

    /**
     * Portée liée au processus, pour les travaux qui doivent survivre à un écran
     * (fermeture des connexions quand un ViewModel est détruit).
     */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Chiffrement des mots de passe conservés (Kodi), clé non exportable de l'Android Keystore. */
    private val secrets: SecretStore = KeystoreSecretStore()

    /** Même fichier que l'ancien délégué `preferencesDataStore("kodifin")` : aucune donnée perdue. */
    val devices = DeviceRepository(
        DeviceRepository.createStore { appContext.preferencesDataStoreFile("kodifin") },
        secrets,
    )
    /** Réglages globaux (écran allumé, Chromecast), fichier distinct des appareils. */
    val settings = SettingsRepository(
        SettingsRepository.createStore { appContext.preferencesDataStoreFile(SettingsRepository.FILE_NAME) },
    )
    val discovery = androidDiscoveryManager(appContext, http)
    val controllers = ControllerFactory(http, devices, secrets, AndroidPlatformControllers(appContext, settings, http))

    /** Partage de fichiers du téléphone vers les lecteurs du réseau local (serveur HTTP local). */
    val localShare: LocalShare by lazy { AndroidLocalShare(appContext) }

    /** Reconnaissance vocale : locale, ou service système si l'utilisateur l'a autorisé. */
    val speech: SpeechRecognizerPort by lazy { AndroidSpeechRecognizer(appContext) }

    /** Contenu des widgets d'écran d'accueil (appareil associé, dernier état affiché). */
    val widgetStore: WidgetStore = DataStoreWidgetStore(
        DataStoreWidgetStore.createStore { appContext.preferencesDataStoreFile(DataStoreWidgetStore.FILE_NAME) },
    )

    /** Commandes des widgets : connexion gardée quelques secondes entre deux appuis, restriction réseau appliquée. */
    val widgets: WidgetCommands by lazy {
        val deps = remoteDependencies(AndroidNetworkInfo(appContext))
        WidgetCommands(widgetStore, deps, OneShotRemote(deps, keepAliveScope = appScope), GlanceWidgetUpdater(appContext))
    }

    /** Commandes appelables par l'assistant du système (AppFunctions), si l'utilisateur l'autorise. */
    val assistant: AssistantCommands by lazy {
        AssistantCommands(enabled = { settings.settings.first().assistant }, deps = remoteDependencies(AndroidNetworkInfo(appContext)))
    }
}

class KodifinApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        // Disposition tablette (volet masqué, détails à droite) conservée d'un lancement à l'autre.
        PanePreferences.bind(container.settings, container.appScope)
        // Fonctions de l'assistant (AppFunctions) visibles seulement si l'utilisateur l'a autorisé.
        AssistantGate.bind(container.settings.assistant, AndroidAppFunctionsToggle(this), container.appScope)
    }
}

val Context.container: AppContainer get() = (applicationContext as KodifinApp).container
