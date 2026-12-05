package io.github.ttbox.kodifin.widget

import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * Canal interne entre l'activité relais des widgets ([WidgetLaunchActivity], non exportée) et
 * MainActivity (exportée) : l'appareil à ouvrir n'est jamais lu dans l'intent reçu, seulement un
 * jeton aléatoire à usage unique émis par le relais dans ce processus. Une autre application ne
 * peut donc pas faire ouvrir une télécommande (connexion, réveil automatique) sans geste de
 * l'utilisateur sur un widget.
 */
class WidgetLaunchTokens(
    /** Horloge (ms) : un jeton expire après [ttlMs]. */
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = TTL_MS,
    private val newToken: () -> String = ::randomToken,
) {
    private class Pending(val deviceId: String, val issuedAt: Long)

    private val pending = ConcurrentHashMap<String, Pending>()

    /** Émet un jeton à usage unique pour ouvrir la télécommande de [deviceId]. */
    fun issue(deviceId: String): String {
        val now = clock()
        pending.entries.removeIf { now - it.value.issuedAt > ttlMs }
        val token = newToken()
        pending[token] = Pending(deviceId, now)
        return token
    }

    /** Appareil associé à [token] s'il a été émis ici, n'a pas servi et n'a pas expiré ; consommé. */
    fun consume(token: String?): String? {
        if (token.isNullOrBlank()) return null
        val entry = pending.remove(token) ?: return null
        return entry.deviceId.takeIf { clock() - entry.issuedAt in 0..ttlMs }
    }

    companion object {
        /** Durée de validité d'un jeton : le temps de lancer MainActivity. */
        const val TTL_MS = 60_000L

        private val random = SecureRandom()

        private fun randomToken(): String {
            val bytes = ByteArray(16).also(random::nextBytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
