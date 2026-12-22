package io.github.ttbox.kodifin.discovery

import io.github.ttbox.kodifin.model.Device
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress

data class NsdResolution(val serviceName: String?, val addresses: List<InetAddress>, val port: Int)

interface NsdBackend {
    /** Fermer le résultat arrête la découverte. */
    fun startDiscovery(serviceType: String, events: Events): AutoCloseable

    interface Events {
        fun found(service: Service)
        fun lost(name: String)

        fun failed(errorCode: Int)
    }

    interface Service {
        val name: String

        /** Android 14+ ; `null` : repli sur [resolve]. */
        fun watch(onUpdate: (NsdResolution) -> Unit, onLost: () -> Unit): AutoCloseable?

        /** `null` en cas d'échec. */
        suspend fun resolve(): NsdResolution?
    }
}

/** Avant Android 14, `resolveService` n'accepte qu'une résolution à la fois pour tout le processus. */
internal val nsdResolveLock = Mutex()

internal class NsdSource(
    private val backend: NsdBackend,
    private val serviceType: String,
    private val resolveLock: Mutex = nsdResolveLock,
    private val resolveTimeoutMs: Long = DEFAULT_RESOLVE_TIMEOUT_MS,
) : DiscoverySource {
    override fun devices(): Flow<List<Device>> = nsdServices(backend, serviceType, resolveLock, resolveTimeoutMs) { name, resolution ->
        NsdMapping.preferredHost(resolution.addresses)?.let { host ->
            NsdMapping.toDevice(serviceType, resolution.serviceName ?: name, host, resolution.port)
        }
    }
}

/**
 * Services annoncés et résolus, convertis par [toItem] (`null` : inexploitable). [resolveTimeoutMs] évite qu'une
 * résolution muette bloque les suivantes. Elle reste pourtant active côté système et les fait échouer aussitôt :
 * d'où les nouveaux essais, espacés, tant que le service est annoncé.
 */
internal fun <T : Any> nsdServices(
    backend: NsdBackend,
    serviceType: String,
    resolveLock: Mutex,
    resolveTimeoutMs: Long = DEFAULT_RESOLVE_TIMEOUT_MS,
    toItem: (name: String, NsdResolution) -> T?,
): Flow<List<T>> = callbackFlow {
    val tracker = NsdTracker<T>()

    fun onResolved(name: String, resolution: NsdResolution) {
        tracker.resolved(name, toItem(name, resolution))?.let { trySend(it) }
    }

    fun onLost(name: String) {
        tracker.lost(name)?.let { trySend(it) }
    }

    val events = object : NsdBackend.Events {
        override fun found(service: NsdBackend.Service) {
            val name = service.name
            if (!tracker.found(name)) return
            // Android 14+ : suivi continu (changement d'adresse) sans la limite d'une résolution à la fois.
            val watcher = runCatching {
                service.watch(onUpdate = { onResolved(name, it) }, onLost = { onLost(name) })
            }.getOrNull()
            if (watcher != null) {
                tracker.attach(name, watcher)
                return
            }
            val resolving = launch {
                var retryDelayMs = FIRST_RETRY_MS
                while (true) {
                    val resolution = attempt {
                        resolveLock.withLock { withTimeoutOrNull(resolveTimeoutMs) { service.resolve() } }
                    }
                    if (resolution != null) {
                        onResolved(name, resolution)
                        return@launch
                    }
                    delay(retryDelayMs)
                    retryDelayMs = (retryDelayMs * 2).coerceAtMost(MAX_RETRY_MS)
                }
            }
            // Service perdu ou découverte arrêtée : les essais cessent.
            tracker.attach(name) { resolving.cancel() }
        }

        override fun lost(name: String) = onLost(name)

        override fun failed(errorCode: Int) {
            close()
        }
    }

    val discovery = backend.startDiscovery(serviceType, events)
    awaitClose {
        runCatching { discovery.close() }
        tracker.closeAll()
    }
}

private const val FIRST_RETRY_MS = 2_000L
private const val MAX_RETRY_MS = 30_000L
