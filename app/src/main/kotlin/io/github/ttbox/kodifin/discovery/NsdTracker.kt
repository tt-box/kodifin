package io.github.ttbox.kodifin.discovery

/**
 * Les rappels NSD arrivent sur des threads du système : chaque transition est atomique. Une résolution
 * tardive ne ressuscite pas un service disparu ; un observateur rattaché à un service perdu ou après
 * [closeAll] est fermé immédiatement.
 */
internal class NsdTracker<T : Any> {
    private val present = HashSet<String>()
    private val items = LinkedHashMap<String, T>()
    private val watchers = HashMap<String, AutoCloseable>()
    private var closed = false

    @get:Synchronized
    val snapshot: List<T> get() = items.values.toList()

    /** `true` si le service est nouveau (à résoudre). */
    @Synchronized
    fun found(name: String): Boolean = !closed && present.add(name)

    /** [item] `null` retire le service. `null` si le service n'est plus annoncé. */
    @Synchronized
    fun resolved(name: String, item: T?): List<T>? {
        if (name !in present) return null
        if (item != null) items[name] = item else items.remove(name)
        return snapshot
    }

    /** `null` si le service était inconnu. */
    fun lost(name: String): List<T>? {
        val watcher: AutoCloseable?
        val result = synchronized(this) {
            val known = present.remove(name)
            val hadItem = items.remove(name) != null
            watcher = watchers.remove(name)
            if (known || hadItem) snapshot else null
        }
        watcher?.closeQuietly()
        return result
    }

    /** `false` (et observateur fermé) s'il n'est plus annoncé. */
    fun attach(name: String, watcher: AutoCloseable): Boolean {
        // Fermeture hors verrou : un observateur peut rappeler le traqueur en se fermant.
        val (accepted, toClose) = synchronized(this) {
            if (closed || name !in present) false to watcher else true to watchers.put(name, watcher)
        }
        toClose?.closeQuietly()
        return accepted
    }

    /** Ignore les rappels ultérieurs. */
    fun closeAll() {
        val toClose = synchronized(this) {
            closed = true
            present.clear()
            watchers.values.toList().also { watchers.clear() }
        }
        toClose.forEach { it.closeQuietly() }
    }

    private fun AutoCloseable.closeQuietly() {
        runCatching { close() }
    }
}
