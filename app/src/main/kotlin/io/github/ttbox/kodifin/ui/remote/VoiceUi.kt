package io.github.ttbox.kodifin.ui.remote

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.voice.VoiceEngine

/** Bandeau d'écoute : transcription partielle, moteur utilisé (local / en ligne) et arrêt. */
@Composable
fun VoiceListeningBar(voice: VoiceState, onStop: () -> Unit, modifier: Modifier = Modifier) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(Icons.Filled.Mic, contentDescription = null)
            Text(
                voice.partial?.takeIf { it.isNotBlank() } ?: stringResource(R.string.voice_listening),
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            )
            voice.engine?.let { engine ->
                val cloud = engine == VoiceEngine.CLOUD
                AssistChip(
                    onClick = {},
                    label = { Text(stringResource(if (cloud) R.string.voice_engine_cloud else R.string.voice_engine_on_device)) },
                    leadingIcon = { Icon(if (cloud) Icons.Filled.Cloud else Icons.Filled.PhoneAndroid, contentDescription = null) },
                )
            }
            IconButton(onClick = onStop) {
                Icon(Icons.Filled.Stop, contentDescription = stringResource(R.string.voice_mic_stop))
            }
        }
    }
}

/** Explication affichée avant la demande système d'accès au micro. */
@Composable
fun VoicePermissionDialog(allowCloud: Boolean, onContinue: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.Mic, contentDescription = null) },
        title = { Text(stringResource(R.string.voice_permission_title)) },
        text = { Text(stringResource(if (allowCloud) R.string.voice_permission_text_cloud else R.string.voice_permission_text)) },
        confirmButton = { TextButton(onClick = onContinue) { Text(stringResource(R.string.voice_permission_continue)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.voice_permission_cancel)) } },
    )
}
