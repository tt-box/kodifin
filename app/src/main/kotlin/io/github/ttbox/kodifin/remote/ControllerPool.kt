package io.github.ttbox.kodifin.remote

import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.RemoteController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Connexions gardées ouvertes [idleMs] après usage, pour enchaîner les appuis (pavé directionnel
 * d'un widget) sans se reconnecter à chaque touche. Une connexion est rendue au pool après usage
 * et refermée par [release] si personne ne la reprend à temps. Réutilisée uniquement pour un
 * appareil identique (une modification de ses réglages impose une nouvelle connexion).
 */
class ControllerPool(
    private val scope: CoroutineScope,
    private val idleMs: Long,
    private val release: suspend (Device, RemoteController) -> Unit,
) {
    private class Entry(val device: Device, val controller: RemoteController, val timer: Job)

    private val entries = HashMap<String, Entry>()
    private val lock = Mutex()

    /** Connexion ouverte de [device] retirée du pool (usage exclusif), ou `null`. */
    suspend fun take(device: Device): RemoteController? {
        val stale: Entry?
        val reused: RemoteController?
        lock.withLock {
            val entry = entries.remove(device.id) ?: return null
            entry.timer.cancel()
            if (entry.device == device) {
                reused = entry.controller
                stale = null
            } else {
                reused = null
                stale = entry
            }
        }
        stale?.let { release(it.device, it.controller) }
        return reused
    }

    /** Rend la connexion [c] de [device] ; refermée après [idleMs] sans nouvel usage. */
    suspend fun give(device: Device, c: RemoteController) {
        val replaced = lock.withLock {
            val timer = scope.launch {
                delay(idleMs)
                val expired = lock.withLock { entries[device.id]?.takeIf { it.controller === c }?.also { entries.remove(device.id) } }
                expired?.let { release(it.device, it.controller) }
            }
            entries.put(device.id, Entry(device, c, timer))
        }
        replaced?.let {
            it.timer.cancel()
            if (it.controller !== c) release(it.device, it.controller)
        }
    }

    /** Referme toutes les connexions gardées. */
    suspend fun clear() {
        val all = lock.withLock { entries.values.toList().also { entries.clear() } }
        all.forEach {
            it.timer.cancel()
            release(it.device, it.controller)
        }
    }

    internal suspend fun size(): Int = lock.withLock { entries.size }
}
