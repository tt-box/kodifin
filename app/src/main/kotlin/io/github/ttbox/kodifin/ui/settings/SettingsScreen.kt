package io.github.ttbox.kodifin.ui.settings

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.ImportExport
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Link
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.ui.components.SwitchRow
import io.github.ttbox.kodifin.cast.CastMaxBitrate
import io.github.ttbox.kodifin.cast.SubtitleBackground
import io.github.ttbox.kodifin.cast.SubtitleColor
import io.github.ttbox.kodifin.cast.SubtitleSize
import io.github.ttbox.kodifin.data.AppSettings
import io.github.ttbox.kodifin.data.SettingsStore
import io.github.ttbox.kodifin.data.StartScreen
import io.github.ttbox.kodifin.data.ThemeMode
import io.github.ttbox.kodifin.text.UiText
import io.github.ttbox.kodifin.ui.text.asString

/** Largeur maximale du contenu : sur tablette, la colonne reste lisible et centrée. */
private val MAX_CONTENT_WIDTH = 640.dp

@Composable
fun SettingsScreen(store: SettingsStore, links: SettingsLinks, onBack: () -> Unit) {
    val vm: SettingsViewModel = viewModel(factory = viewModelFactory { initializer { SettingsViewModel(store) } })
    val settings by vm.settings.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    SettingsContent(
        settings = settings,
        error = error,
        actions = SettingsActions(
            keepScreenOn = vm::setKeepScreenOn,
            startScreen = vm::setStartScreen,
            theme = vm::setTheme,
            maxBitrate = vm::setMaxBitrate,
            subtitleSize = vm::setSubtitleSize,
            subtitleColor = vm::setSubtitleColor,
            subtitleBackground = vm::setSubtitleBackground,
            castAutoDisconnect = vm::setCastAutoDisconnect,
            voiceEnabled = vm::setVoiceEnabled,
            voiceAllowCloud = vm::setVoiceAllowCloud,
            assistant = vm::setAssistant,
        ),
        // AppFunctions : API du système à partir d'Android 16.
        assistantSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA,
        links = links,
        onBack = onBack,
    )
}

/** Autres écrans de l'application. */
class SettingsLinks(
    val transfer: () -> Unit,
    val plex: () -> Unit,
    val bluetooth: () -> Unit,
    val about: () -> Unit,
)

class SettingsActions(
    val startScreen: (StartScreen) -> Unit,
    val keepScreenOn: (Boolean) -> Unit,
    val theme: (ThemeMode) -> Unit,
    val maxBitrate: (CastMaxBitrate) -> Unit,
    val subtitleSize: (SubtitleSize) -> Unit,
    val subtitleColor: (SubtitleColor) -> Unit,
    val subtitleBackground: (SubtitleBackground) -> Unit,
    val castAutoDisconnect: (Boolean) -> Unit,
    val voiceEnabled: (Boolean) -> Unit = {},
    val voiceAllowCloud: (Boolean) -> Unit = {},
    val assistant: (Boolean) -> Unit = {},
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SettingsContent(
    settings: AppSettings?,
    error: UiText?,
    actions: SettingsActions,
    links: SettingsLinks,
    onBack: () -> Unit,
    assistantSupported: Boolean = true,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.settings_back)) }
                },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            if (settings == null) {
                LoadingIndicator(Modifier.padding(32.dp))
                return@Box
            }
            Column(
                Modifier
                    .widthIn(max = MAX_CONTENT_WIDTH)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                error?.let { Text(it.asString(), color = MaterialTheme.colorScheme.error) }

                SectionTitle(stringResource(R.string.settings_section_start))
                ChoiceGroup(
                    title = stringResource(R.string.settings_start_title),
                    note = stringResource(R.string.settings_start_note),
                    values = StartScreen.entries,
                    selected = settings.startScreen,
                    label = { it.labelRes },
                    onSelect = actions.startScreen,
                )

                HorizontalDivider()
                SectionTitle(stringResource(R.string.settings_section_appearance))
                ThemeChoice(selected = settings.theme, onSelect = actions.theme)

                HorizontalDivider()
                SectionTitle(stringResource(R.string.settings_section_remote))
                SwitchRow(
                    title = stringResource(R.string.settings_keep_screen_on_title),
                    subtitle = stringResource(R.string.settings_keep_screen_on_subtitle),
                    checked = settings.keepScreenOn,
                    onChange = actions.keepScreenOn,
                )

                HorizontalDivider()
                SectionTitle(stringResource(R.string.settings_section_voice))
                SwitchRow(
                    title = stringResource(R.string.settings_voice_title),
                    subtitle = stringResource(R.string.settings_voice_subtitle),
                    checked = settings.voice.enabled,
                    onChange = actions.voiceEnabled,
                )
                // Repli en ligne : sans objet tant que la commande vocale est désactivée.
                SwitchRow(
                    title = stringResource(R.string.settings_voice_cloud_title),
                    subtitle = stringResource(R.string.settings_voice_cloud_subtitle),
                    checked = settings.voice.allowCloud,
                    onChange = actions.voiceAllowCloud,
                    enabled = settings.voice.enabled,
                )

                HorizontalDivider()
                SectionTitle(stringResource(R.string.settings_section_assistant))
                SwitchRow(
                    title = stringResource(R.string.settings_assistant_title),
                    subtitle = stringResource(
                        if (assistantSupported) R.string.settings_assistant_subtitle else R.string.settings_assistant_unsupported,
                    ),
                    checked = settings.assistant,
                    onChange = actions.assistant,
                    enabled = assistantSupported || settings.assistant,
                )

                HorizontalDivider()
                SectionTitle("Chromecast")
                ChoiceGroup(
                    title = stringResource(R.string.settings_max_bitrate_title),
                    note = stringResource(R.string.settings_max_bitrate_note),
                    values = CastMaxBitrate.entries,
                    selected = settings.cast.maxBitrate,
                    label = { it.labelRes },
                    onSelect = actions.maxBitrate,
                )
                ChoiceGroup(
                    title = stringResource(R.string.settings_subtitle_size_title),
                    values = SubtitleSize.entries,
                    selected = settings.cast.subtitles.size,
                    label = { it.labelRes },
                    onSelect = actions.subtitleSize,
                )
                ChoiceGroup(
                    title = stringResource(R.string.settings_subtitle_color_title),
                    values = SubtitleColor.entries,
                    selected = settings.cast.subtitles.textColor,
                    label = { it.labelRes },
                    swatch = { Color(it.argb) },
                    onSelect = actions.subtitleColor,
                )
                ChoiceGroup(
                    title = stringResource(R.string.settings_subtitle_background_title),
                    values = SubtitleBackground.entries,
                    selected = settings.cast.subtitles.background,
                    label = { it.labelRes },
                    swatch = { Color(it.argb) },
                    onSelect = actions.subtitleBackground,
                )
                SwitchRow(
                    title = stringResource(R.string.settings_auto_disconnect_title),
                    subtitle = stringResource(R.string.settings_auto_disconnect_subtitle),
                    checked = settings.cast.autoDisconnect,
                    onChange = actions.castAutoDisconnect,
                )

                HorizontalDivider()
                SectionTitle(stringResource(R.string.settings_section_application))
                LinkRow(Icons.Filled.ImportExport, stringResource(R.string.devices_action_import_export), links.transfer)
                LinkRow(Icons.Filled.Link, stringResource(R.string.devices_action_link_plex), links.plex)
                LinkRow(Icons.Filled.Bluetooth, stringResource(R.string.devices_action_bluetooth_keyboard), links.bluetooth)
                LinkRow(Icons.Filled.Info, stringResource(R.string.about_title), links.about)
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun LinkRow(icon: ImageVector, label: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ThemeChoice(selected: ThemeMode, onSelect: (ThemeMode) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.settings_theme_title), style = MaterialTheme.typography.bodyLarge)
        Text(
            stringResource(R.string.settings_theme_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            ThemeMode.entries.forEachIndexed { index, mode ->
                SegmentedButton(
                    selected = mode == selected,
                    onClick = { onSelect(mode) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = ThemeMode.entries.size),
                ) {
                    Text(stringResource(mode.labelRes))
                }
            }
        }
    }
}

@Composable
private fun <T> ChoiceGroup(
    title: String,
    values: List<T>,
    selected: T,
    label: (T) -> Int,
    onSelect: (T) -> Unit,
    note: String? = null,
    swatch: ((T) -> Color)? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        note?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            values.forEach { value ->
                FilterChip(
                    selected = value == selected,
                    onClick = { onSelect(value) },
                    label = { Text(stringResource(label(value))) },
                    leadingIcon = swatch?.let { color ->
                        {
                            Box(
                                Modifier
                                    .size(16.dp)
                                    .background(color(value), CircleShape)
                                    .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape),
                            )
                        }
                    },
                )
            }
        }
    }
}

/*
 * Libellés traduisibles des énumérations de feature/cast (le module garde son `label` français
 * pour ses journaux) ; le `when` exhaustif impose un libellé à toute nouvelle valeur.
 */

@get:StringRes
private val CastMaxBitrate.labelRes: Int
    get() = when (this) {
        CastMaxBitrate.AUTO -> R.string.settings_bitrate_auto
        CastMaxBitrate.P1080 -> R.string.settings_bitrate_1080p
        CastMaxBitrate.P720 -> R.string.settings_bitrate_720p
        CastMaxBitrate.P480 -> R.string.settings_bitrate_480p
    }

@get:StringRes
private val SubtitleSize.labelRes: Int
    get() = when (this) {
        SubtitleSize.SMALL -> R.string.settings_subtitle_size_small
        SubtitleSize.NORMAL -> R.string.settings_subtitle_size_normal
        SubtitleSize.LARGE -> R.string.settings_subtitle_size_large
        SubtitleSize.HUGE -> R.string.settings_subtitle_size_huge
    }

@get:StringRes
private val SubtitleColor.labelRes: Int
    get() = when (this) {
        SubtitleColor.WHITE -> R.string.settings_subtitle_color_white
        SubtitleColor.YELLOW -> R.string.settings_subtitle_color_yellow
        SubtitleColor.CYAN -> R.string.settings_subtitle_color_cyan
        SubtitleColor.GREEN -> R.string.settings_subtitle_color_green
    }

@get:StringRes
private val SubtitleBackground.labelRes: Int
    get() = when (this) {
        SubtitleBackground.NONE -> R.string.settings_subtitle_background_none
        SubtitleBackground.TRANSLUCENT -> R.string.settings_subtitle_background_translucent
        SubtitleBackground.OPAQUE -> R.string.settings_subtitle_background_opaque
    }

@get:StringRes
private val StartScreen.labelRes: Int
    get() = when (this) {
        StartScreen.PLAYING -> R.string.settings_start_playing
        StartScreen.LAST -> R.string.settings_start_last
        StartScreen.DEVICES -> R.string.settings_start_devices
    }

@get:StringRes
private val ThemeMode.labelRes: Int
    get() = when (this) {
        ThemeMode.SYSTEM -> R.string.settings_theme_system
        ThemeMode.LIGHT -> R.string.settings_theme_light
        ThemeMode.DARK -> R.string.settings_theme_dark
    }

