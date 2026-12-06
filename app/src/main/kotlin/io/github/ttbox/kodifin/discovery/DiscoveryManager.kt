package io.github.ttbox.kodifin.discovery

import io.github.ttbox.kodifin.model.Device
import kotlinx.coroutines.flow.Flow

/** Logique testée sans Android dans [mergeSources], [periodic] et [NsdSource] ; sources réelles créées par [androidDiscoveryManager]. */
class DiscoveryManager internal constructor(
    private val sources: List<DiscoverySource>,
    private val multicastLock: () -> MulticastLockPort?,
) {
    fun scan(): Flow<List<Device>> = mergeSources(sources, multicastLock)
}
