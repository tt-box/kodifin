package io.github.ttbox.kodifin.ui.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import io.github.ttbox.kodifin.discovery.DEFAULT_RESOLVE_TIMEOUT_MS
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Découverte mDNS locale de `_adb-tls-pairing._tcp` (visible tant que « Associer avec un code »
 * est ouvert) et `_adb-tls-connect._tcp` ; s'arrête quand le collecteur s'en va.
 */
class AdbServiceDiscovery(context: Context) {
    private val nsd = context.applicationContext.getSystemService(NsdManager::class.java)

    // Avant Android 14, NsdManager ne résout qu'un service à la fois.
    private val resolving = Mutex()

    fun services(): Flow<List<AdbService>> = callbackFlow {
        val registry = AdbServiceRegistry()
        val listeners = listOf(AdbServiceTypes.PAIRING, AdbServiceTypes.CONNECT).map { type ->
            object : NsdManager.DiscoveryListener {
                override fun onServiceFound(info: NsdServiceInfo) {
                    launch {
                        val key = "$type/${info.serviceName}"
                        val token = registry.found(key)
                        val resolved = resolve(info) ?: return@launch
                        @Suppress("DEPRECATION")
                        val host = resolved.host?.hostAddress ?: return@launch
                        registry.resolved(key, token, AdbService(type, info.serviceName, host, resolved.port))?.let { trySend(it) }
                    }
                }

                override fun onServiceLost(info: NsdServiceInfo) {
                    launch {
                        registry.lost("$type/${info.serviceName}")?.let { trySend(it) }
                    }
                }

                override fun onDiscoveryStarted(serviceType: String) = Unit
                override fun onDiscoveryStopped(serviceType: String) = Unit
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            }.also { nsd?.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, it) }
        }
        trySend(emptyList())
        awaitClose {
            listeners.forEach { runCatching { nsd?.stopServiceDiscovery(it) } }
        }
    }

    /**
     * Résolution d'un service, bornée à [DEFAULT_RESOLVE_TIMEOUT_MS] : sans délai, une résolution sans
     * réponse garderait le verrou indéfiniment et bloquerait toutes les suivantes. À l'expiration,
     * la résolution système est arrêtée (Android 14+) pour ne pas laisser de requête active.
     */
    @Suppress("DEPRECATION")
    private suspend fun resolve(info: NsdServiceInfo): NsdServiceInfo? {
        val manager = nsd ?: return null
        return resolving.withLock {
            withTimeoutOrNull(DEFAULT_RESOLVE_TIMEOUT_MS) {
                suspendCancellableCoroutine { cont ->
                    val listener = object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                            if (cont.isActive) cont.resume(null)
                        }

                        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                            if (cont.isActive) cont.resume(serviceInfo)
                        }

                        override fun onResolutionStopped(serviceInfo: NsdServiceInfo) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                    manager.resolveService(info, listener)
                    cont.invokeOnCancellation {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            // Lève si la résolution vient de se terminer : sans conséquence.
                            runCatching { manager.stopServiceResolution(listener) }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Services présents, à manipuler depuis un seul fil. Une résolution dure jusqu'à plusieurs secondes :
 * son résultat n'est retenu que si le service n'a été ni perdu ni réannoncé entre-temps, sinon un
 * service disparu serait réinséré.
 */
internal class AdbServiceRegistry {
    private val announced = HashMap<String, Int>()
    private val services = LinkedHashMap<String, AdbService>()
    private var lastToken = 0

    /** Jeton à rendre à [resolved]. */
    fun found(key: String): Int {
        val token = ++lastToken
        announced[key] = token
        return token
    }

    /** Nouvelle liste, ou `null` si le résultat est périmé. */
    fun resolved(key: String, token: Int, service: AdbService): List<AdbService>? {
        if (announced[key] != token) return null
        services[key] = service
        return services.values.toList()
    }

    /** Nouvelle liste, ou `null` si rien n'a changé. */
    fun lost(key: String): List<AdbService>? {
        announced.remove(key)
        return if (services.remove(key) != null) services.values.toList() else null
    }
}
