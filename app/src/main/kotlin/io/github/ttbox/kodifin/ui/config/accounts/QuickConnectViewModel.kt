package io.github.ttbox.kodifin.ui.config.accounts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Porte la demande Quick Connect pour qu'elle survive à la rotation : le code affiché reste valable
 * pendant que l'utilisateur le saisit ailleurs. Secret et jeton restent en mémoire, jamais dans l'état sauvegardé.
 */
internal class QuickConnectViewModel : ViewModel() {
    private val _state = MutableStateFlow<QuickConnectState>(QuickConnectState.Idle)
    val state: StateFlow<QuickConnectState> = _state.asStateFlow()

    private val _login = MutableStateFlow<QuickConnectLogin?>(null)

    /** Identité obtenue, à enregistrer puis à retirer par [consumeLogin]. */
    val login: StateFlow<QuickConnectLogin?> = _login.asStateFlow()

    private var job: Job? = null
    private var target: String? = null

    fun start(baseUrl: String, request: suspend (onState: (QuickConnectState) -> Unit) -> QuickConnectLogin?) {
        job?.cancel()
        target = baseUrl
        job = viewModelScope.launch { _login.value = request { _state.value = it } }
    }

    /** Adresse modifiée dans le formulaire : la demande ouverte sur un autre serveur est abandonnée. */
    fun onTarget(baseUrl: String) {
        if (target != null && target != baseUrl) cancel()
    }

    fun consumeLogin() {
        _login.value = null
    }

    fun cancel() {
        job?.cancel()
        job = null
        target = null
        _login.value = null
        _state.value = QuickConnectState.Idle
    }
}
