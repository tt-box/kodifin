package io.github.ttbox.kodifin.assistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

fun interface AppFunctionsToggle {
    suspend fun setEnabled(functionIds: List<String>, enabled: Boolean)
}

/** Fonctions invisibles pour l'assistant tant que le réglage est décoché (défaut). */
object AssistantGate {
    private const val SERVICE = "io.github.ttbox.kodifin.assistant.BaseKodifinAppFunctionService"

    /** « classe#méthode ». */
    val FUNCTION_IDS: List<String> = listOf(
        "listDevices", "getNowPlaying", "controlPlayback", "pressRemoteButton", "setVolume",
        "adjustVolume", "seekPlayback", "playMedia", "transferPlayback",
    ).map { "$SERVICE#$it" }

    /**
     * Un échec (index système pas prêt au premier lancement) est ignoré : la valeur suivante ou le prochain
     * démarrage réessaie ; l'appel reste refusé si le réglage est décoché.
     */
    fun bind(enabled: Flow<Boolean>, toggle: AppFunctionsToggle, scope: CoroutineScope): Job = scope.launch {
        enabled.distinctUntilChanged().collect { on ->
            try {
                toggle.setEnabled(FUNCTION_IDS, on)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Ignoré : voir la KDoc de bind.
            }
        }
    }
}
