package io.github.ttbox.kodifin.ui.remote

import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.text.AppException
import io.github.ttbox.kodifin.text.UiText
import io.github.ttbox.kodifin.text.toUiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.IdentityHashMap

/**
 * Contexte partagé entre [RemoteViewModel] et ses volets (file, bibliothèque, série,
 * recherche, transfert) : état de l'écran, portée, contrôleur connecté et exécution des
 * commandes avec remontée des erreurs. Chaque volet ne voit que ce contexte, pas le
 * cycle de connexion du ViewModel.
 */
internal class RemoteSession(
    private val state: MutableStateFlow<RemoteUiState>,
    private val messages: SendChannel<UiText>,
    val scope: CoroutineScope,
    val io: CoroutineDispatcher,
    /**
     * Fermeture effective d'une connexion (non bloquante), appelée par [release]. Le booléen vaut
     * `false` quand une nouvelle connexion au même appareil prend le relais, `true` sinon : seul
     * le second cas peut agir sur l'appareil (fin de session Cast selon le réglage).
     */
    private val disconnect: (RemoteController, Boolean) -> Unit = { _, _ -> },
    /** Revérifie la restriction réseau avant d'envoyer quoi que ce soit ; `false` : rien n'est envoyé. */
    private val networkAllowed: () -> Boolean = { true },
    private val current: () -> RemoteController?,
) {
    /** Usages en cours (transfert…) de chaque contrôleur, par identité. */
    private val retained = IdentityHashMap<RemoteController, Int>()

    /** Contrôleurs relâchés pendant un usage : fermés à la fin du dernier (valeur : on quitte). */
    private val pendingRelease = IdentityHashMap<RemoteController, Boolean>()
    private val lock = Any()
    val value: RemoteUiState get() = state.value

    /** Contrôleur courant, connecté ou non (`null` avant la première connexion). */
    val controller: RemoteController? get() = current()

    fun update(transform: (RemoteUiState) -> RemoteUiState) = state.update(transform)

    fun message(text: UiText) {
        messages.trySend(text)
    }

    /** Contrôleur connecté s'il implémente [T], sinon `null`. */
    inline fun <reified T : Any> connectedAs(): T? = controller?.takeIf { value.connected } as? T

    /**
     * Exécute une commande sur l'appareil connecté ; [after] n'est appelé qu'en cas de
     * succès, par exemple pour recharger un volet.
     */
    fun run(after: (() -> Unit)? = null, action: suspend (RemoteController) -> Unit) {
        val c = controller
        if (c == null || !value.connected) {
            message(UiText.Res(R.string.remote_not_connected))
            return
        }
        if (!networkAllowed()) return
        scope.launch {
            try {
                withContext(io) { action(c) }
                after?.invoke()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Contrôleur remplacé entre-temps (reconnexion) : l'échec de la commande lancée sur
                // l'ancienne connexion, fermée, ne concerne plus l'appareil piloté.
                if (current() === c) message(errorMessage(e))
            }
        }
    }

    /** Commande d'un contrôle avancé : refusée proprement si le contrôleur ne l'implémente pas. */
    inline fun <reified T : Any> runOn(
        noinline after: (() -> Unit)? = null,
        crossinline action: suspend (T) -> Unit,
    ) = run(after) { c -> action(c as? T ?: throw AppException(NOT_SUPPORTED)) }

    /** Lecture d'une donnée de l'appareil ; `null` (et message court) en cas d'échec. */
    suspend fun <R> load(block: suspend () -> R): R? = if (!networkAllowed()) null else try {
        withContext(io) { block() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        message(errorMessage(e))
        null
    }

    /**
     * Retient [c] pour une opération qui doit aller à son terme sur cet appareil (ex. arrêter la
     * lecture de la source après un transfert) même si la télécommande en pilote un autre
     * entre-temps : sa fermeture par [release] est différée jusqu'au [releaseRetained] associé.
     */
    fun retain(c: RemoteController) {
        synchronized(lock) { retained[c] = (retained[c] ?: 0) + 1 }
    }

    /** Fin d'un usage pris par [retain] : la connexion est fermée si elle a été relâchée entre-temps. */
    fun releaseRetained(c: RemoteController) {
        val quit = synchronized(lock) {
            val count = retained[c] ?: return
            if (count > 1) {
                retained[c] = count - 1
                null
            } else {
                retained.remove(c)
                pendingRelease.remove(c)
            }
        }
        if (quit != null) disconnect(c, quit)
    }

    /**
     * Ferme la connexion de [c] (le ViewModel ne la pilote plus) : tout de suite, ou à la fin du
     * dernier usage retenu par [retain]. [quit] faux : une nouvelle connexion prend le relais.
     */
    fun release(c: RemoteController, quit: Boolean = false) {
        val deferred = synchronized(lock) {
            if (retained.containsKey(c)) {
                pendingRelease[c] = quit || pendingRelease[c] == true
                true
            } else {
                false
            }
        }
        if (!deferred) disconnect(c, quit)
    }

    /** Message d'un échec : raison typée du protocole traduite, sinon un libellé générique. */
    fun errorMessage(e: Exception): UiText = e.toUiText(UiText.Res(R.string.remote_command_refused))

    companion object {
        val NOT_SUPPORTED = UiText.Res(R.string.remote_not_supported)
    }
}

/** Taille d'une page de dossier (bibliothèque et navigation depuis la recherche). */
internal const val LIBRARY_PAGE_SIZE = 100
