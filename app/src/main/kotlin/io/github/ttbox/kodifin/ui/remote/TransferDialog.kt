package io.github.ttbox.kodifin.ui.remote

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.WifiFind
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.ui.components.SwitchRow
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.PlaybackState
import io.github.ttbox.kodifin.model.formatHms
import io.github.ttbox.kodifin.ui.devices.deviceIcon
import io.github.ttbox.kodifin.ui.text.asString

private fun DeviceKind.shortLabel(): String = when (this) {
    DeviceKind.UPNP_RENDERER -> "DLNA"
    else -> label
}

/**
 * « Transférer la lecture vers… » : média en cours, destinations rangées par origine (autres
 * lecteurs du serveur, appareils enregistrés, lecteurs trouvés sur le réseau à la demande),
 * conversion par le serveur (si la source la propose) et arrêt de la lecture ici.
 */
@Composable
fun TransferDialog(
    transfer: TransferState,
    playback: PlaybackState?,
    sourceName: String,
    onDismiss: () -> Unit,
    onTransfer: (targetId: String, transcode: Boolean, stopHere: Boolean) -> Unit,
    onScan: () -> Unit,
) {
    val media = transfer.media
    val all = transfer.all
    // Destinations chargées après l'ouverture : la première est proposée tant qu'aucune n'est choisie.
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = all.firstOrNull { it.key == chosen } ?: all.firstOrNull()
    var transcode by rememberSaveable { mutableStateOf(false) }
    var stopHere by rememberSaveable { mutableStateOf(true) }
    var confirming by rememberSaveable { mutableStateOf(false) }
    val sessions = transfer.targets.filter { it.session != null }
    val saved = transfer.targets.filter { it.session == null }
    AlertDialog(
        onDismissRequest = { if (!transfer.busy) onDismiss() },
        icon = { Icon(Icons.Filled.Cast, contentDescription = null) },
        title = { Text(stringResource(R.string.remote_transfer_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                transfer.error?.let {
                    Text(
                        it.asString(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (transfer.loading || transfer.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (media != null) MediaSummary(playback, media.title, media.positionMs)
                    if (media?.carriesCredentials() == true) {
                        Text(
                            stringResource(R.string.remote_transfer_credentials_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    val pick = { t: TransferTarget -> chosen = t.key }
                    if (sessions.isNotEmpty()) {
                        SectionTitle(stringResource(R.string.remote_transfer_section_server, sourceName))
                        sessions.forEach { TargetRow(it, it.key == selected?.key, !transfer.busy) { pick(it) } }
                    }
                    if (saved.isNotEmpty()) {
                        SectionTitle(stringResource(R.string.remote_transfer_section_saved))
                        saved.forEach { TargetRow(it, it.key == selected?.key, !transfer.busy) { pick(it) } }
                    }
                    if (!transfer.loading && transfer.targets.isEmpty()) {
                        Text(stringResource(R.string.remote_transfer_no_target), style = MaterialTheme.typography.bodySmall)
                    }
                    SectionTitle(stringResource(R.string.remote_transfer_section_network))
                    transfer.discovered.forEach { TargetRow(it, it.key == selected?.key, !transfer.busy) { pick(it) } }
                    NetworkSearch(transfer, enabled = !transfer.busy && media != null, onScan = onScan)
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    if (media?.transcodedUrl != null && selected?.session == null) {
                        SwitchRow(
                            title = stringResource(R.string.remote_transfer_transcode),
                            subtitle = stringResource(R.string.remote_transfer_transcode_detail),
                            titleStyle = MaterialTheme.typography.bodyMedium,
                            checked = transcode,
                            enabled = !transfer.busy,
                            onChange = { transcode = it },
                        )
                    }
                    SwitchRow(
                        title = stringResource(R.string.remote_transfer_stop_here, sourceName),
                        titleStyle = MaterialTheme.typography.bodyMedium,
                        checked = stopHere,
                        enabled = !transfer.busy,
                        onChange = { stopHere = it },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    selected?.let {
                        if (transfer.needsCredentialsConfirmation(it.key)) confirming = true
                        else onTransfer(it.key, transcode, stopHere)
                    }
                },
                enabled = selected != null && media != null && !transfer.busy,
            ) { Text(stringResource(R.string.remote_transfer_confirm)) }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !transfer.busy) { Text(stringResource(R.string.remote_cancel)) } },
    )
    if (confirming && selected != null) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(selected.name) },
            text = { Text(stringResource(R.string.remote_transfer_credentials_warning)) },
            confirmButton = {
                TextButton(onClick = {
                    confirming = false
                    onTransfer(selected.key, transcode, stopHere)
                }) { Text(stringResource(R.string.remote_transfer_confirm)) }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.remote_cancel)) } },
        )
    }
}

@Composable
private fun MediaSummary(playback: PlaybackState?, fallbackTitle: String?, positionMs: Long) {
    val titles = playback?.let(::nowPlayingTitles)
    val title = titles?.title ?: fallbackTitle ?: stringResource(R.string.remote_transfer_current_media)
    val duration = playback?.durationMs ?: 0
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHighest, shape = MaterialTheme.shapes.large) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            titles?.subtitle?.let { Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            if (positionMs > 0) {
                if (duration > 0) {
                    LinearProgressIndicator(
                        progress = { (positionMs.toFloat() / duration).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    )
                }
                Text(
                    stringResource(R.string.remote_transfer_resume, formatHms(positionMs)),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 12.dp, bottom = 2.dp),
    )
}

@Composable
private fun TargetRow(target: TransferTarget, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val session = target.session
    val detail = when {
        // Client du serveur : client réel si la ligne porte le nom d'une télécommande, sinon l'utilisateur.
        session != null -> if (target.label != null) session.name else session.detail
        target.bubble -> stringResource(R.string.remote_transfer_bubble, target.device.kind.shortLabel())
        else -> listOf(target.device.kind.shortLabel(), target.device.host).filter { it.isNotBlank() }.joinToString(" · ")
    }
    Surface(
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
    ) {
        Row(Modifier.heightIn(min = 56.dp).padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (session != null) Icons.Filled.Tv else deviceIcon(target.device.kind), contentDescription = null)
            Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
                Text(target.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                detail?.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
            }
            RadioButton(selected = selected, onClick = null, enabled = enabled)
        }
    }
}

@Composable
private fun NetworkSearch(transfer: TransferState, enabled: Boolean, onScan: () -> Unit) {
    when {
        transfer.scanning -> Row(Modifier.padding(vertical = 8.dp, horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(16.dp))
            Text(stringResource(R.string.remote_transfer_scanning), style = MaterialTheme.typography.bodyMedium)
        }
        else -> Column {
            if (transfer.scanned && transfer.discovered.isEmpty()) {
                Text(
                    stringResource(R.string.remote_transfer_scan_none),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }
            OutlinedButton(onClick = onScan, enabled = enabled, modifier = Modifier.padding(top = 4.dp)) {
                Icon(if (transfer.scanned) Icons.Filled.Refresh else Icons.Filled.WifiFind, contentDescription = null)
                Text(
                    stringResource(if (transfer.scanned) R.string.remote_transfer_scan_again else R.string.remote_transfer_scan),
                    Modifier.padding(start = 8.dp),
                )
            }
        }
    }
}

