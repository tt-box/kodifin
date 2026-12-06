package io.github.ttbox.kodifin.widget

import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * MainActivity (exportée) ne lit jamais l'appareil dans l'intent, seulement un jeton aléatoire à usage
 * unique émis par le relais non exporté : une autre application ne peut pas faire ouvrir une télécommande.
 */
class WidgetLaunchTokens(
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = TTL_MS,
    private val newToken: () -> String = ::randomToken,
) {
    private class Pending(val deviceId: String, val issuedAt: Long)

    private val pending = ConcurrentHashMap<String, Pending>()

    fun issue(deviceId: String): String {
        val now = clock()
        pending.entries.removeIf { now - it.value.issuedAt > ttlMs }
        val token = newToken()
        pending[token] = Pending(deviceId, now)
        return token
    }

    /** Consommé ; `null` s'il n'a pas été émis ici, a déjà servi ou a expiré. */
    fun consume(token: String?): String? {
        if (token.isNullOrBlank()) return null
        val entry = pending.remove(token) ?: return null
        return entry.deviceId.takeIf { clock() - entry.issuedAt in 0..ttlMs }
    }

    companion object {
        /** Le temps de lancer MainActivity. */
        const val TTL_MS = 60_000L

        private val random = SecureRandom()

        private fun randomToken(): String {
            val bytes = ByteArray(16).also(random::nextBytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
