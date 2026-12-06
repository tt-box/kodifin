package io.github.ttbox.kodifin.assistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Active ou désactive, côté système, les fonctions déclarées à l'assistant. */
fun interface AppFunctionsToggle {
    suspend fun setEnabled(functionIds: List<String>, enabled: Boolean)
}

/**
 * Aligne l'état des AppFunctions sur le réglage « Pilotage par l'assistant » : désactivées
 * (invisibles pour l'assistant) tant qu'il est décoché, ce qui est le cas par défaut.
 */
object AssistantGate {
    private const val SERVICE = "io.github.ttbox.kodifin.assistant.BaseKodifinAppFunctionService"

    /** Identifiants des fonctions de [BaseKodifinAppFunctionService] (« classe#méthode »). */
    val FUNCTION_IDS: List<String> = listOf(
        "listDevices", "getNowPlaying", "controlPlayback", "pressRemoteButton", "setVolume",
        "adjustVolume", "seekPlayback", "playMedia", "transferPlayback",
    ).map { "$SERVICE#$it" }

    /**
     * Suit [enabled] : chaque changement (et la valeur initiale) est appliqué. Un échec (index
     * du système pas encore prêt au premier lancement) est ignoré : la valeur suivante, ou le
     * prochain démarrage, réessaie ; l'appel reste de toute façon refusé si le réglage est décoché.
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
