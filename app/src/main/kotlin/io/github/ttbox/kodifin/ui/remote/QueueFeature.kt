package io.github.ttbox.kodifin.ui.remote

import io.github.ttbox.kodifin.model.SupportsQueue
import io.github.ttbox.kodifin.text.AppException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class QueueFeature internal constructor(private val session: RemoteSession) {
    private var job: Job? = null

    /** Modifications envoyées dont l'issue n'est pas encore connue. */
    private var changes = 0

    /** File modifiée et pas encore relue : les index affichés désigneraient un autre élément. */
    private var stale = false

    /** Incrémenté à chaque reconnexion : la fin d'une commande de l'ancienne connexion est ignorée. */
    private var connection = 0

    fun refresh() {
        val c = session.connectedAs<SupportsQueue>() ?: return
        job?.cancel()
        session.update { it.copy(queue = it.queue.copy(loading = true)) }
        job = session.scope.launch {
            val result = session.load { c.queue() to c.queuePosition() }
            // Lecture partie avant la fin d'une modification : elle peut encore montrer l'ancienne file.
            if (result != null && changes == 0) stale = false
            session.update {
                if (result == null) {
                    it.copy(queue = it.queue.copy(loading = false))
                } else {
                    it.copy(queue = QueueState(result.first, result.second, loading = false, loaded = true))
                }
            }
        }
    }

    fun play(index: Int) = changeAt { it.playQueueItem(index) }
    fun remove(index: Int) = changeAt { it.removeQueueItem(index) }
    fun clear() = change { it.clearQueue() }

    /**
     * Ignoré tant que la file n'est pas relue. Si la relecture a échoué, l'appui la relance : le
     * blocage ne dure pas au-delà de la première lecture réussie.
     */
    private fun changeAt(action: suspend (SupportsQueue) -> Unit) {
        when {
            !stale || session.connectedAs<SupportsQueue>() == null -> change(action)
            changes == 0 && job?.isActive != true -> refresh()
        }
    }

    private fun change(action: suspend (SupportsQueue) -> Unit) {
        val sentOn = connection
        changes++
        stale = true
        session.run(
            after = null,
            // Relue aussi après un échec : un délai dépassé n'exclut pas que l'appareil ait obéi.
            ended = {
                if (sentOn == connection) {
                    changes--
                    refresh()
                }
            },
        ) { c -> action(c as? SupportsQueue ?: throw AppException(RemoteSession.NOT_SUPPORTED)) }
    }

    internal fun cancel() {
        job?.cancel()
        connection++
        changes = 0
        stale = false
    }
}
