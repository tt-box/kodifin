package io.github.ttbox.kodifin.bluetooth

/**
 * Seul le proxy de la DERNIÈRE demande active est accepté : après un `stop()` puis `start()` rapides,
 * le proxy tardif de la première demande est refusé (l'appelant le rend) au lieu d'enregistrer le clavier deux fois.
 */
internal class HidProxyRequests {
    private var generation = 0
    private var active = false

    /** `null` si une demande est déjà active. */
    @Synchronized
    fun begin(): Int? {
        if (active) return null
        active = true
        return ++generation
    }

    @Synchronized
    fun failed(id: Int) {
        if (id == generation) active = false
    }

    /** Toute demande en attente sera refusée à son arrivée. */
    @Synchronized
    fun cancel() {
        active = false
    }

    /** Sinon il doit être rendu. */
    @Synchronized
    fun accept(id: Int): Boolean = active && id == generation

    /** Les événements d'un ancien proxy sont ignorés. */
    @Synchronized
    fun isCurrent(id: Int): Boolean = id == generation
}
