package io.github.ttbox.kodifin.ui.adb

import android.content.Context
import android.net.nsd.NsdManager
import io.github.ttbox.kodifin.discovery.AndroidNsdBackend
import io.github.ttbox.kodifin.discovery.NsdBackend
import io.github.ttbox.kodifin.discovery.NsdMapping
import io.github.ttbox.kodifin.discovery.nsdResolveLock
import io.github.ttbox.kodifin.discovery.nsdServices
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart

class AdbServiceDiscovery(context: Context) {
    private val nsd: NsdManager? = context.applicationContext.getSystemService(NsdManager::class.java)

    fun services(): Flow<List<AdbService>> = nsd?.let { adbServices(AndroidNsdBackend(it)) } ?: flowOf(emptyList())
}

/**
 * Découverte mDNS locale de `_adb-tls-pairing._tcp` (visible tant que « Associer avec un code »
 * est ouvert) et `_adb-tls-connect._tcp` ; s'arrête quand le collecteur s'en va.
 */
internal fun adbServices(backend: NsdBackend): Flow<List<AdbService>> {
    val byType = listOf(AdbServiceTypes.PAIRING, AdbServiceTypes.CONNECT).map { type ->
        nsdServices(backend, type, nsdResolveLock) { name, resolution ->
            NsdMapping.preferredHost(resolution.addresses)?.let { AdbService(type, name, it, resolution.port) }
        }
            // Un type sans service, ou dont la découverte échoue, ne retient pas l'autre.
            .catch { emit(emptyList()) }
            .onStart { emit(emptyList()) }
    }
    return combine(byType) { lists -> lists.toList().flatten() }
}
