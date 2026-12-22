package io.github.ttbox.kodifin.ui.config.accounts

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.mediaserver.QuickConnect
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.ui.text.asString
import kotlinx.coroutines.Dispatchers
import okhttp3.OkHttpClient

/**
 * Code à saisir dans Jellyfin sur un appareil déjà connecté (Paramètres › Quick Connect).
 * Le sondage s'arrête si le panneau quitte l'écran, sauf rotation ; le jeton n'est jamais affiché.
 */
@Composable
fun QuickConnectPanel(
    baseUrl: String,
    http: OkHttpClient,
    deviceId: String,
    onAuthenticated: (token: String, userId: String, userName: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm: QuickConnectViewModel = viewModel { QuickConnectViewModel() }
    val state by vm.state.collectAsStateWithLifecycle()
    val login by vm.login.collectAsStateWithLifecycle()
    val callback by rememberUpdatedState(onAuthenticated)
    val activity = LocalActivity.current

    LaunchedEffect(baseUrl) { vm.onTarget(baseUrl) }
    DisposableEffect(vm) { onDispose { if (activity?.isChangingConfigurations != true) vm.cancel() } }
    LaunchedEffect(login) {
        login?.let {
            vm.consumeLogin()
            callback(it.token, it.userId, it.userName)
        }
    }
    val start = {
        vm.start(baseUrl) { onState ->
            val client = mediaServerClient(DeviceKind.JELLYFIN, baseUrl, http, deviceId)
            runQuickConnect(client, QuickConnect(client), Dispatchers.IO, onState)
        }
    }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (val s = state) {
            QuickConnectState.Idle -> OutlinedButton(onClick = start) { Text(stringResource(R.string.config_quick_connect_sign_in)) }
            QuickConnectState.Starting -> CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            is QuickConnectState.WaitingForApproval -> {
                Text(
                    stringResource(R.string.config_quick_connect_instructions),
                    style = MaterialTheme.typography.bodyMedium,
                )
                val codeDescription = stringResource(R.string.config_quick_connect_code_description, s.code.toList().joinToString(" "))
                Text(
                    s.code,
                    style = MaterialTheme.typography.displaySmall,
                    modifier = Modifier.semantics { contentDescription = codeDescription },
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.config_quick_connect_waiting), style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = vm::cancel) { Text(stringResource(R.string.config_cancel)) }
                }
            }
            is QuickConnectState.Authenticated ->
                Text(stringResource(R.string.config_quick_connect_signed_in, s.userName), style = MaterialTheme.typography.bodyMedium)
            is QuickConnectState.Failed -> {
                Text(s.message.asString(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = start) { Text(stringResource(R.string.config_quick_connect_retry)) }
            }
        }
    }
}
