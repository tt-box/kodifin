package io.github.ttbox.kodifin.remote

import io.github.ttbox.kodifin.data.DeviceSecrets
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.RemoteController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Connexions gardées [idleMs] après usage pour enchaîner les appuis sans se reconnecter. Réutilisées
 * seulement aux mêmes réglages ([sameConnection]). [release] doit pouvoir s'exécuter depuis une
 * coroutine annulée. Le minuteur ne court pas processus gelé ou appareil en veille profonde : l'échéance
 * est aussi vérifiée par [take] sur [clock] (monotone et comptant la veille : `SystemClock.elapsedRealtime`).
 */
class ControllerPool(
    private val scope: CoroutineScope,
    private val idleMs: Long,
    private val clock: () -> Long,
    private val release: suspend (Device, RemoteController) -> Unit,
) {
    private class Entry(val device: Device, val controller: RemoteController, val deadline: Long, val timer: Job)

    private val entries = HashMap<String, Entry>()
    private val lock = Mutex()

    /** `null` si absente, périmée ou d'autres réglages. */
    suspend fun take(device: Device): RemoteController? {
        val stale: Entry?
        val reused: RemoteController?
        lock.withLock {
            val entry = entries.remove(device.id) ?: return null
            entry.timer.cancel()
            if (clock() < entry.deadline && sameConnection(entry.device, device)) {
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

    /** Refermée après [idleMs] sans nouvel usage. */
    suspend fun give(device: Device, c: RemoteController) {
        // Portée terminée : le minuteur ne s'exécuterait jamais, la connexion resterait ouverte.
        if (!scope.isActive) {
            release(device, c)
            return
        }
        val replaced = lock.withLock {
            val timer = scope.launch {
                delay(idleMs)
                val expired = lock.withLock { entries[device.id]?.takeIf { it.controller === c }?.also { entries.remove(device.id) } }
                expired?.let { release(it.device, it.controller) }
            }
            entries.put(device.id, Entry(device, c, clock() + idleMs, timer))
        }
        replaced?.let {
            it.timer.cancel()
            if (it.controller !== c) release(it.device, it.controller)
        }
    }

    suspend fun clear() {
        val all = lock.withLock { entries.values.toList().also { entries.clear() } }
        all.forEach {
            it.timer.cancel()
            release(it.device, it.controller)
        }
    }

    internal companion object {
        /**
         * Secrets et jetons ignorés : leur forme diffère entre l'appareil connecté et celui relu après
         * enregistrement du jeton, sans changer la connexion authentifiée. La cible et les autres réglages comptent.
         */
        fun sameConnection(a: Device, b: Device): Boolean =
            a.copy(extras = a.extras - DeviceSecrets.SECRET_KEYS) == b.copy(extras = b.extras - DeviceSecrets.SECRET_KEYS)
    }

    internal suspend fun size(): Int = lock.withLock { entries.size }
}
