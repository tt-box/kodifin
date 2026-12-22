package io.github.ttbox.kodifin.ui.components

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalResources
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.ttbox.kodifin.text.UiText
import io.github.ttbox.kodifin.text.resolve
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Messages lus seulement écran visible : ceux émis en arrière-plan restent dans le canal
 * et s'affichent au retour, au lieu d'être consommés sans être vus.
 */
@Composable
internal fun MessagesEffect(messages: Flow<UiText>, snackbar: SnackbarHostState) {
    val resources = LocalResources.current
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(messages, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            showDistinct(messages) { snackbar.showSnackbar(it.resolve(resources)) }
        }
    }
}

/**
 * Affiche les messages l'un après l'autre ; celui qui répète le message encore à l'écran est ignoré
 * (dix appuis sans connexion occuperaient l'écran pendant quarante secondes).
 */
internal suspend fun showDistinct(messages: Flow<UiText>, show: suspend (UiText) -> Unit) = coroutineScope {
    var shown: UiText? = null
    var display: Job? = null
    messages.collect { message ->
        if (message == shown && display?.isActive == true) return@collect
        display?.join()
        shown = message
        display = launch { show(message) }
    }
}
