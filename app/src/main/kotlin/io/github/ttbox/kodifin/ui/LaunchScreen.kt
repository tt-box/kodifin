package io.github.ttbox.kodifin.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import io.github.ttbox.kodifin.R

/** Le temps de trouver l'appareil en cours de lecture. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun LaunchScreen() {
    val label = stringResource(R.string.launch_searching)
    Surface(Modifier.fillMaxSize()) {
        Box(contentAlignment = Alignment.Center) {
            LoadingIndicator(Modifier.semantics { contentDescription = label })
        }
    }
}
