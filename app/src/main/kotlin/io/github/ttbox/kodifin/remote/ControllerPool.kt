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
 * Connexions gardées ouvertes [idleMs] après usage, pour enchaîner les appuis (pavé directionnel
 * d'un widget) sans se reconnecter à chaque touche. Une connexion est rendue au pool après usage
 * et refermée par [release] si personne ne la reprend à temps. Réutilisée uniquement pour le même
 * appareil aux mêmes réglages ([sameConnection]) : une modification de sa cible ou de ses options
 * impose une nouvelle connexion, mais pas la réécriture des secrets et jetons (jeton Jellyfin/Emby
 * enregistré chiffré juste après la connexion), qui ne change pas la connexion déjà authentifiée.
 * [release] doit pouvoir s'exécuter depuis une coroutine annulée.
 *
 * Le minuteur seul ne suffit pas : il ne court pas tant que le processus est gelé (mis en cache)
 * ou l'appareil en veille profonde. L'échéance est donc aussi vérifiée par [take], sur [clock]
 * (ms, monotone et comptant la veille : `SystemClock.elapsedRealtime` en production).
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

    /** Connexion ouverte de [device] retirée du pool (usage exclusif), ou `null` (absente, périmée ou autres réglages). */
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

    /** Rend la connexion [c] de [device] ; refermée après [idleMs] sans nouvel usage. */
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

    /** Referme toutes les connexions gardées. */
    suspend fun clear() {
        val all = lock.withLock { entries.values.toList().also { entries.clear() } }
        all.forEach {
            it.timer.cancel()
            release(it.device, it.controller)
        }
    }

    internal companion object {
        /**
         * Même connexion : appareil identique en ignorant les secrets et jetons (en clair ou
         * chiffrés, voir [DeviceSecrets.SECRET_KEYS]), dont la forme diffère entre l'appareil
         * connecté et l'appareil relu après enregistrement du jeton. La cible (hôte, port, schéma)
         * et les autres réglages restent comparés.
         */
        fun sameConnection(a: Device, b: Device): Boolean =
            a.copy(extras = a.extras - DeviceSecrets.SECRET_KEYS) == b.copy(extras = b.extras - DeviceSecrets.SECRET_KEYS)
    }

    internal suspend fun size(): Int = lock.withLock { entries.size }
}
