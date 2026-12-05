package io.github.ttbox.kodifin.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.ttbox.kodifin.cast.CastSettings
import io.github.ttbox.kodifin.cast.CastSubtitleStyle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.File
import java.io.IOException

/** Thème de l'application : réglage système suivi, ou choix explicite clair / sombre. */
enum class ThemeMode { SYSTEM, LIGHT, DARK }

/**
 * Commande vocale : bouton micro ([enabled]) et repli sur le service de reconnaissance du
 * système, souvent en ligne ([allowCloud]), quand la reconnaissance locale est indisponible.
 * Désactivés par défaut : rien n'est écouté ni envoyé sans action explicite.
 */
data class VoiceSettings(val enabled: Boolean = false, val allowCloud: Boolean = false)

/** Réglages globaux de l'application. */
data class AppSettings(
    /** Garder l'écran allumé tant que la télécommande est affichée. */
    val keepScreenOn: Boolean = false,
    val cast: CastSettings = CastSettings(),
    /** Télécommande sur tablette : volet de droite masqué. */
    val paneHidden: Boolean = false,
    /** Tablette en paysage : détails de lecture (pistes, sous-titres…) dans le volet de droite. */
    val detailsInPane: Boolean = false,
    /** Apparence de l'application. */
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val voice: VoiceSettings = VoiceSettings(),
    /**
     * Pilotage par l'assistant du système (Gemini, via AppFunctions) : désactivé par défaut,
     * les fonctions ne sont ni visibles ni appelables tant que l'utilisateur ne l'active pas.
     */
    val assistant: Boolean = false,
)

/** Accès aux réglages, remplaçable par un faux dans les tests du ViewModel. */
interface SettingsStore {
    val settings: Flow<AppSettings>

    /** Applique [transform] aux réglages courants de façon atomique. */
    suspend fun update(transform: (AppSettings) -> AppSettings)
}

/**
 * Réglages globaux dans un fichier DataStore distinct (`kodifin_settings`) de celui des
 * appareils. Les énumérations sont stockées par nom : une valeur inconnue (version plus
 * récente, fichier altéré) retombe sur la valeur par défaut.
 */
class SettingsRepository(private val store: DataStore<Preferences>) : SettingsStore {

    private val data: Flow<Preferences> = store.data.catch { e ->
        if (e is IOException) emit(emptyPreferences()) else throw e
    }

    override val settings: Flow<AppSettings> = data.map(::read).distinctUntilChanged()

    /** Flux à passer à la télécommande (`RemoteScreen(keepScreenOn = …)`). */
    val keepScreenOn: Flow<Boolean> = settings.map { it.keepScreenOn }.distinctUntilChanged()

    /** Réglages Chromecast, à fournir au `CastController`. */
    val cast: Flow<CastSettings> = settings.map { it.cast }.distinctUntilChanged()

    /** Thème choisi, appliqué par `KodifinTheme` dès le lancement. */
    val theme: Flow<ThemeMode> = settings.map { it.theme }.distinctUntilChanged()

    /** Commande vocale, à passer à la télécommande. */
    val voice: Flow<VoiceSettings> = settings.map { it.voice }.distinctUntilChanged()

    /** Pilotage par l'assistant, suivi par `AssistantGate`. */
    val assistant: Flow<Boolean> = settings.map { it.assistant }.distinctUntilChanged()

    override suspend fun update(transform: (AppSettings) -> AppSettings) {
        store.edit { prefs -> write(prefs, transform(read(prefs))) }
    }

    companion object {
        internal val KEEP_SCREEN_ON = booleanPreferencesKey("keep_screen_on")
        internal val CAST_MAX_BITRATE = stringPreferencesKey("cast_max_bitrate")
        internal val CAST_SUBTITLE_SIZE = stringPreferencesKey("cast_subtitle_size")
        internal val CAST_SUBTITLE_COLOR = stringPreferencesKey("cast_subtitle_color")
        internal val CAST_SUBTITLE_BACKGROUND = stringPreferencesKey("cast_subtitle_background")
        internal val CAST_AUTO_DISCONNECT = booleanPreferencesKey("cast_auto_disconnect")
        internal val PANE_HIDDEN = booleanPreferencesKey("pane_hidden")
        internal val DETAILS_IN_PANE = booleanPreferencesKey("details_in_pane")
        internal val THEME_MODE = stringPreferencesKey("theme_mode")
        internal val VOICE_ENABLED = booleanPreferencesKey("voice_enabled")
        internal val VOICE_ALLOW_CLOUD = booleanPreferencesKey("voice_allow_cloud")
        internal val ASSISTANT_ENABLED = booleanPreferencesKey("assistant_enabled")

        /** Nom du fichier (`preferencesDataStoreFile(FILE_NAME)`). */
        const val FILE_NAME = "kodifin_settings"

        private inline fun <reified E : Enum<E>> Preferences.enumOr(key: Preferences.Key<String>, default: E): E =
            this[key]?.let { name -> enumValues<E>().firstOrNull { it.name == name } } ?: default

        internal fun read(prefs: Preferences): AppSettings {
            val defaults = AppSettings()
            return AppSettings(
                keepScreenOn = prefs[KEEP_SCREEN_ON] ?: defaults.keepScreenOn,
                cast = CastSettings(
                    maxBitrate = prefs.enumOr(CAST_MAX_BITRATE, defaults.cast.maxBitrate),
                    subtitles = CastSubtitleStyle(
                        size = prefs.enumOr(CAST_SUBTITLE_SIZE, defaults.cast.subtitles.size),
                        textColor = prefs.enumOr(CAST_SUBTITLE_COLOR, defaults.cast.subtitles.textColor),
                        background = prefs.enumOr(CAST_SUBTITLE_BACKGROUND, defaults.cast.subtitles.background),
                    ),
                    autoDisconnect = prefs[CAST_AUTO_DISCONNECT] ?: defaults.cast.autoDisconnect,
                ),
                paneHidden = prefs[PANE_HIDDEN] ?: defaults.paneHidden,
                detailsInPane = prefs[DETAILS_IN_PANE] ?: defaults.detailsInPane,
                theme = prefs.enumOr(THEME_MODE, defaults.theme),
                voice = VoiceSettings(
                    enabled = prefs[VOICE_ENABLED] ?: defaults.voice.enabled,
                    allowCloud = prefs[VOICE_ALLOW_CLOUD] ?: defaults.voice.allowCloud,
                ),
                assistant = prefs[ASSISTANT_ENABLED] ?: defaults.assistant,
            )
        }

        private fun write(prefs: MutablePreferences, s: AppSettings) {
            prefs[KEEP_SCREEN_ON] = s.keepScreenOn
            prefs[CAST_MAX_BITRATE] = s.cast.maxBitrate.name
            prefs[CAST_SUBTITLE_SIZE] = s.cast.subtitles.size.name
            prefs[CAST_SUBTITLE_COLOR] = s.cast.subtitles.textColor.name
            prefs[CAST_SUBTITLE_BACKGROUND] = s.cast.subtitles.background.name
            prefs[CAST_AUTO_DISCONNECT] = s.cast.autoDisconnect
            prefs[PANE_HIDDEN] = s.paneHidden
            prefs[DETAILS_IN_PANE] = s.detailsInPane
            prefs[THEME_MODE] = s.theme.name
            prefs[VOICE_ENABLED] = s.voice.enabled
            prefs[VOICE_ALLOW_CLOUD] = s.voice.allowCloud
            prefs[ASSISTANT_ENABLED] = s.assistant
        }

        /** Magasin DataStore des réglages (un seul par processus), fichier corrompu remplacé. */
        fun createStore(
            scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
            produceFile: () -> File,
        ): DataStore<Preferences> = PreferenceDataStoreFactory.create(
            corruptionHandler = DeviceRepository.corruptionHandler(),
            scope = scope,
            produceFile = produceFile,
        )
    }
}
