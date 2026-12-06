package io.github.ttbox.kodifin.mediaserver

import io.github.ttbox.kodifin.model.HttpStatusException
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.Setup
import kotlinx.coroutines.delay

/** Ou absent : Emby, Jellyfin ancien. */
class QuickConnectUnavailableException : RemoteException(RemoteError.SetupRequired(Setup.QUICK_CONNECT_DISABLED))

/** Ou demande oubliée par le serveur (404). */
class QuickConnectExpiredException : RemoteException(RemoteError.CodeExpired)

/**
 * Connexion Jellyfin sans mot de passe : [start] ouvre une demande dont le code est saisi sur un appareil
 * déjà connecté, [awaitApproval] sonde puis échange le secret contre un jeton. Le secret n'est pas journalisé.
 */
class QuickConnect(
    private val client: MediaServerClient,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    /** Jellyfin oublie le code après quelques minutes. */
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    /** Remplaçable dans les tests. */
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    init {
        require(pollIntervalMs > 0) { "pollIntervalMs doit être strictement positif" }
        require(timeoutMs >= pollIntervalMs) { "timeoutMs doit couvrir au moins un sondage" }
    }

    suspend fun start(): QuickConnectDto {
        val enabled = try {
            client.quickConnectEnabled()
        } catch (e: HttpStatusException) {
            // Point d'accès inconnu : serveur Emby ou Jellyfin trop ancien.
            if (e.code == 404) false else throw e
        }
        if (!enabled) throw QuickConnectUnavailableException()
        return try {
            client.quickConnectInitiate()
        } catch (e: HttpStatusException) {
            // Jellyfin répond 401/403 quand l'administrateur a désactivé la fonction entre-temps.
            if (e.code == 401 || e.code == 403) throw QuickConnectUnavailableException() else throw e
        }
    }

    suspend fun awaitApproval(request: QuickConnectDto): AuthResult {
        var waited = 0L
        while (waited < timeoutMs) {
            sleep(pollIntervalMs)
            waited += pollIntervalMs
            val state = try {
                client.quickConnectState(request.secret)
            } catch (e: HttpStatusException) {
                if (e.code == 404) throw QuickConnectExpiredException() else throw e
            }
            if (state.authenticated) return client.authenticateWithQuickConnect(request.secret)
        }
        throw QuickConnectExpiredException()
    }

    companion object {
        const val DEFAULT_POLL_INTERVAL_MS = 3_000L
        const val DEFAULT_TIMEOUT_MS = 5 * 60_000L
    }
}
