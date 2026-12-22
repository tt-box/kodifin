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
import io.github.ttbox.kodifin.remote.LaunchDevice
import io.github.ttbox.kodifin.widget.GlanceWidgetUpdater
import io.github.ttbox.kodifin.widget.WidgetCommands
import io.github.ttbox.kodifin.widget.WidgetLaunchTokens
import io.github.ttbox.kodifin.widget.WidgetStore
import kotlinx.coroutines.flow.first
import io.github.ttbox.kodifin.voice.SpeechRecognizerPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient

/** Pas de framework DI, pas de SDK d'analyse ni de rapport de plantage. Rien ne quitte le réseau local sauf plex.tv (liaison de compte). */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    /** Redirections suivies uniquement vers le même hôte : jetons et mots de passe ne fuient pas. */
    val http: OkHttpClient = kodifinHttpClient()

    /** Survit aux écrans (fermeture des connexions quand un ViewModel est détruit). */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val secrets: SecretStore = KeystoreSecretStore()

    /** Nom de fichier « kodifin » à conserver : les appareils enregistrés y sont stockés. */
    val devices = DeviceRepository(
        DeviceRepository.createStore { appContext.preferencesDataStoreFile("kodifin") },
        secrets,
    )
    val settings = SettingsRepository(
        SettingsRepository.createStore { appContext.preferencesDataStoreFile(SettingsRepository.FILE_NAME) },
    )
    val discovery = androidDiscoveryManager(appContext, http)
    val controllers = ControllerFactory(http, devices, secrets, AndroidPlatformControllers(appContext, settings, http))

    val localShare: LocalShare by lazy { AndroidLocalShare(appContext) }

    val speech: SpeechRecognizerPort by lazy { AndroidSpeechRecognizer(appContext) }

    val widgetStore: WidgetStore = DataStoreWidgetStore(
        DataStoreWidgetStore.createStore { appContext.preferencesDataStoreFile(DataStoreWidgetStore.FILE_NAME) },
    )

    /** Instance partagée par widgets et assistant ; chacun garde son [OneShotRemote] (maintien ou non des connexions). */
    private val backgroundRemoteDeps by lazy { remoteDependencies(AndroidNetworkInfo(appContext)) }

    val widgets: WidgetCommands by lazy {
        WidgetCommands(
            widgetStore,
            backgroundRemoteDeps,
            OneShotRemote(backgroundRemoteDeps, keepAliveScope = appScope),
            GlanceWidgetUpdater(appContext),
        )
    }

    val launchDevice: LaunchDevice by lazy {
        LaunchDevice(settings, backgroundRemoteDeps, plexLinked = { devices.plexLinked.first() })
    }

    /** MainActivity n'accepte rien d'autre. */
    val widgetLaunches = WidgetLaunchTokens()

    val assistant: AssistantCommands by lazy {
        AssistantCommands(enabled = { settings.settings.first().assistant }, deps = backgroundRemoteDeps)
    }

    init {
        // Répercute renommage, suppression et réveil sur les widgets, sans connexion.
        widgets.followDevices(devices.savedOrUnreadable, appScope)
    }
}

class KodifinApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        PanePreferences.bind(container.settings, container.appScope)
        AssistantGate.bind(container.settings.assistant, AndroidAppFunctionsToggle(this), container.appScope)
    }
}

val Context.container: AppContainer get() = (applicationContext as KodifinApp).container
