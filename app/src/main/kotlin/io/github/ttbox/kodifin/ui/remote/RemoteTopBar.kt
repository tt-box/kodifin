package io.github.ttbox.kodifin.ui.remote

import io.github.ttbox.kodifin.ui.devices.deviceIcon
import androidx.compose.material.icons.automirrored.filled.StopScreenShare
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Message
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.ttbox.kodifin.connection.DeviceOptions
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.PowerAction
import io.github.ttbox.kodifin.model.UiCommand
import androidx.compose.ui.res.stringResource
import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.ui.text.asString
import io.github.ttbox.kodifin.text.text

/** Entrées de l'application, sous les appareils, dans le menu de la télécommande. */
class AppMenuActions(
    val devices: () -> Unit,
    val add: () -> Unit,
    val settings: () -> Unit,
    val about: () -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RemoteTopBar(
    state: RemoteUiState,
    menu: AppMenuActions,
    onWake: () -> Unit,
    onPower: (PowerAction) -> Unit,
    onRetry: () -> Unit,
    onCancelConnect: () -> Unit,
    onOpenTargets: () -> Unit,
    onSelectTarget: (String) -> Unit,
    onMore: () -> Unit,
    /** Appareils et lecteurs du menu ([RemoteSwitcher.menu]) ; vide : aucun autre. */
    switchMenu: List<SwitchItem> = emptyList(),
    onSwitch: (String) -> Unit = {},
    /** Bouton micro affiché (commande vocale activée dans les réglages). */
    voiceEnabled: Boolean = false,
    onVoice: () -> Unit = {},
    /** Raccourci « Transférer la lecture vers… » (même boîte que dans le menu Plus). */
    onTransfer: () -> Unit = {},
    /** Écran étroit ([compactTopBar]) : transfert et micro passent dans la feuille « ⋮ ». */
    compact: Boolean = false,
) {
    val status = when {
        state.connecting && state.connectAttempts > 1 ->
            stringResource(R.string.remote_connect_attempt, state.connectAttempt.coerceAtLeast(1), state.connectAttempts)
        state.connecting -> stringResource(R.string.remote_status_connecting)
        !state.connected -> stringResource(R.string.remote_status_disconnected)
        else -> state.targets.current?.let { stringResource(R.string.remote_status_target, it.name) }
    }
    TopAppBar(
        title = {
            RemoteTitle(state.device?.name ?: stringResource(R.string.remote_title_default), status)
        },
        navigationIcon = {
            MainMenu(
                switchMenu,
                menu,
                onOpen = { if (state.features.targets && state.connected) onOpenTargets() },
                onSwitch = onSwitch,
                onSelectTarget = onSelectTarget,
            )
        },
        actions = {
            val canWake = DeviceOptions.wakeTarget(state.device) != null
            if (canWake || state.features.powerActions.isNotEmpty()) {
                PowerMenu(canWake, state.features.powerActions, onWake, onPower)
            }
            if (state.connecting) {
                val cancel = stringResource(R.string.remote_connect_cancel)
                WithTooltip(cancel) {
                    IconButton(onClick = onCancelConnect) { Icon(Icons.Filled.Close, contentDescription = cancel) }
                }
            }
            if (!state.connected && !state.connecting) {
                val reconnect = stringResource(R.string.remote_reconnect)
                WithTooltip(reconnect) {
                    IconButton(onClick = onRetry) { Icon(Icons.Filled.Refresh, contentDescription = reconnect) }
                }
            }
            if (!compact && state.showsTransferShortcut()) {
                val transfer = stringResource(R.string.remote_transfer_title)
                WithTooltip(transfer) {
                    IconButton(onClick = onTransfer) { Icon(Icons.Filled.Cast, contentDescription = transfer) }
                }
            }
            if (!compact && voiceEnabled && state.connected) {
                val listening = state.voice.listening
                val label = stringResource(if (listening) R.string.voice_mic_stop else R.string.voice_mic)
                WithTooltip(label) {
                    IconButton(onClick = onVoice) {
                        Icon(if (listening) Icons.Filled.MicOff else Icons.Filled.Mic, contentDescription = label)
                    }
                }
            }
            val more = stringResource(R.string.remote_more_actions)
            WithTooltip(more) {
                IconButton(onClick = onMore) { Icon(Icons.Filled.MoreVert, contentDescription = more) }
            }
        },
        expandedHeight = topBarHeight(),
    )
}

/** Nom et statut entiers en grande police ; hauteur Material sinon. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun topBarHeight(): Dp {
    val type = MaterialTheme.typography
    val text = with(LocalDensity.current) { type.titleLarge.lineHeight.toDp() + type.labelMedium.lineHeight.toDp() }
    return (text + 8.dp).coerceAtLeast(TopAppBarDefaults.TopAppBarExpandedHeight)
}

/**
 * Sous cette largeur d'écran (dp), les icônes d'action (alimentation, transfert, micro, ⋮) ne
 * laissent presque plus de place au nom de l'appareil.
 */
private const val COMPACT_TOP_BAR_WIDTH_DP = 400

internal fun compactTopBar(screenWidthDp: Int): Boolean = screenWidthDp < COMPACT_TOP_BAR_WIDTH_DP

@Composable
private fun RemoteTitle(name: String, status: String?) {
    Column {
        Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
        status?.let {
            Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * Menu unique, à gauche : serveurs Jellyfin/Emby avec, sous la télécommande actuelle, les lecteurs
 * (sessions) du serveur, puis les autres lecteurs, et enfin les entrées de l'application.
 * Les sessions sont relues à chaque ouverture ([onOpen]).
 */
@Composable
private fun MainMenu(
    items: List<SwitchItem>,
    app: AppMenuActions,
    onOpen: () -> Unit,
    onSwitch: (String) -> Unit,
    onSelectTarget: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val label = stringResource(R.string.remote_menu)
    Box {
        WithTooltip(label) {
            IconButton(onClick = { open = true; onOpen() }) { Icon(Icons.Filled.Menu, contentDescription = label) }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            items.forEach { item ->
                val indent = PaddingValues(start = 12.dp + 20.dp * item.depth, end = 12.dp)
                when (item) {
                    is SwitchItem.Header -> Text(
                        if (item.kind == null) {
                            stringResource(R.string.remote_switch_others)
                        } else {
                            listOf(item.kind.label, item.host.orEmpty()).filter { it.isNotBlank() }.joinToString(" · ")
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 16.dp + 20.dp * item.depth, end = 16.dp, top = 8.dp, bottom = 4.dp).semantics { heading() },
                    )
                    is SwitchItem.Remote -> DropdownMenuItem(
                        modifier = Modifier.widthIn(min = MENU_MIN_WIDTH),
                        text = { SwitchText(item.entry.device.name, item.entry.detail) },
                        leadingIcon = { Icon(deviceIcon(item.entry.device.kind), contentDescription = null) },
                        trailingIcon = if (item.checked) {
                            { Icon(Icons.Filled.Check, contentDescription = stringResource(R.string.remote_switch_current)) }
                        } else {
                            null
                        },
                        contentPadding = indent,
                        onClick = { open = false; if (!item.entry.current) onSwitch(item.entry.device.id) },
                    )
                    is SwitchItem.Player -> DropdownMenuItem(
                        modifier = Modifier.widthIn(min = MENU_MIN_WIDTH),
                        text = { SwitchText(item.target.name, item.target.detail) },
                        leadingIcon = { Icon(Icons.Filled.Tv, contentDescription = null) },
                        trailingIcon = if (item.current) {
                            { Icon(Icons.Filled.Check, contentDescription = stringResource(R.string.remote_target_current)) }
                        } else {
                            null
                        },
                        contentPadding = indent,
                        onClick = { open = false; if (!item.current) onSelectTarget(item.target.id) },
                    )
                }
            }
            if (items.isNotEmpty()) HorizontalDivider(Modifier.padding(vertical = 4.dp))
            AppMenuItem(Icons.Filled.Add, stringResource(R.string.remote_menu_add)) { open = false; app.add() }
            AppMenuItem(Icons.Filled.Devices, stringResource(R.string.remote_menu_devices)) { open = false; app.devices() }
            AppMenuItem(Icons.Filled.Settings, stringResource(R.string.settings_title)) { open = false; app.settings() }
            AppMenuItem(Icons.Filled.Info, stringResource(R.string.about_title)) { open = false; app.about() }
        }
    }
}

@Composable
private fun AppMenuItem(icon: ImageVector, label: String, onClick: () -> Unit) {
    DropdownMenuItem(text = { Text(label) }, leadingIcon = { Icon(icon, contentDescription = null) }, onClick = onClick)
}

/** Largeur minimale du menu : noms de session et adresses lisibles (le menu M3 plafonne à 280 dp). */
private val MENU_MIN_WIDTH = 360.dp

@Composable
private fun SwitchText(name: String, detail: String?) {
    Column {
        Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
        detail?.takeIf { it.isNotBlank() }?.let {
            Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
    }
}

/** Menu « Alimentation » : réveil Wake-on-LAN puis actions annoncées par l'appareil (confirmées). */
@Composable
private fun PowerMenu(canWake: Boolean, actions: Set<PowerAction>, onWake: () -> Unit, onPower: (PowerAction) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        val powerLabel = stringResource(R.string.remote_power)
        WithTooltip(powerLabel) {
            IconButton(onClick = { open = true }) { Icon(Icons.Filled.PowerSettingsNew, contentDescription = powerLabel) }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (canWake) {
                DropdownMenuItem(text = { Text(stringResource(R.string.remote_power_wake)) }, onClick = { open = false; onWake() })
            }
            PowerAction.entries.filter { it in actions }.forEach { action ->
                DropdownMenuItem(text = { Text(action.text.asString()) }, onClick = { open = false; onPower(action) })
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MoreSheet(
    state: RemoteUiState,
    onDismiss: () -> Unit,
    onDialog: (RemoteDialog) -> Unit,
    onCommand: (UiCommand) -> Unit,
    fullscreen: Boolean?,
    onFullscreen: (Boolean) -> Unit,
    onScan: () -> Unit,
    onEdit: () -> Unit,
    onSendFile: () -> Unit,
    onTransfer: () -> Unit,
    onStopSharing: () -> Unit,
    /** Commande vocale proposée ici quand la barre du haut n'a pas la place du micro ; `null` : absente. */
    onVoice: (() -> Unit)? = null,
) {
    // Contenu figé à l'ouverture : l'état (position, commandes de la session) change chaque
    // seconde ; sans cela la hauteur de la feuille varie et elle saute de haut en bas.
    val frozen = remember { state }
    @Suppress("NAME_SHADOWING") val state = frozen
    // Ouverte en entier d'emblée : pas d'état « à moitié déplié » qui se recale à chaque mesure.
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 16.dp)) {
            if (Capability.TEXT_INPUT in state.capabilities) {
                SheetItem(Icons.Filled.Keyboard, stringResource(R.string.remote_more_type_text)) { onDialog(RemoteDialog.Text) }
            }
            if (Capability.PLAY_URL in state.capabilities) {
                SheetItem(Icons.Filled.Link, stringResource(R.string.remote_play_url)) { onDialog(RemoteDialog.Url) }
                SheetItem(Icons.Filled.FileUpload, stringResource(R.string.remote_more_send_file), onSendFile)
            }
            if (state.sharing) {
                SheetItem(Icons.AutoMirrored.Filled.StopScreenShare, stringResource(R.string.remote_more_stop_sharing), onStopSharing)
            }
            if (state.features.transferOut) {
                SheetItem(Icons.Filled.Devices, stringResource(R.string.remote_more_transfer), onTransfer)
            }
            if (onVoice != null) {
                val listening = state.voice.listening
                SheetItem(
                    if (listening) Icons.Filled.MicOff else Icons.Filled.Mic,
                    stringResource(if (listening) R.string.voice_mic_stop else R.string.voice_mic),
                    onVoice,
                )
            }
            if (state.features.notify) {
                SheetItem(Icons.AutoMirrored.Filled.Message, stringResource(R.string.remote_notify_title)) { onDialog(RemoteDialog.Notify) }
            }
            if (state.features.libraryMaintenance) {
                SheetItem(Icons.Filled.Sync, stringResource(R.string.remote_more_scan_library), onScan)
            }
            if (state.features.cleanLibrary) {
                SheetItem(Icons.Filled.CleaningServices, stringResource(R.string.remote_more_clean_library)) { onDialog(RemoteDialog.CleanLibrary) }
            }
            if (state.features.uiCommands.isNotEmpty()) {
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text(
                    stringResource(R.string.remote_device_commands),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
                )
                UiCommandChips(
                    state.features.uiCommands, onCommand, Modifier.padding(horizontal = 16.dp),
                    fullscreen = fullscreen,
                    onFullscreen = onFullscreen.takeIf { state.features.fullscreen },
                )
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
            }
            SheetItem(Icons.Filled.Edit, stringResource(R.string.remote_more_edit), onEdit)
        }
    }
}

@Composable
private fun SheetItem(icon: ImageVector, label: String, onClick: () -> Unit) {
    Surface(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        ListItem(headlineContent = { Text(label) }, leadingContent = { Icon(icon, contentDescription = null) })
    }
}

/** Reste affichée jusqu'à la tentative suivante (un message éphémère serait manqué). */
@Composable
internal fun ConnectionErrorCard(title: String, advice: String?, onRetry: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(16.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error)
            Text(advice ?: stringResource(R.string.remote_connection_error_hint), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = onRetry, modifier = Modifier.align(Alignment.End)) { Text(stringResource(R.string.remote_retry)) }
        }
    }
}

@Composable
internal fun NetworkBlockedCard(reason: String) {
    Card(Modifier.fillMaxWidth().padding(16.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(reason, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error)
            Text(
                stringResource(R.string.remote_network_blocked_hint),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
