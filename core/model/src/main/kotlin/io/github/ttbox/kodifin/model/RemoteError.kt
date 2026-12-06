package io.github.ttbox.kodifin.model

/**
 * Les protocoles ne rédigent pas de phrases : ils choisissent une raison et ses paramètres,
 * l'application la traduit (`when` exhaustif). Le `message` des exceptions ne sert qu'aux journaux.
 */
sealed interface RemoteError {
    data class Unreachable(val host: String? = null) : RemoteError

    /** Échange coupé en cours : réponse interrompue, WebSocket ou session fermée. */
    data class Interrupted(val host: String? = null) : RemoteError

    data object Timeout : RemoteError

    data class ResponseTooLarge(val host: String, val maxBytes: Long) : RemoteError

    data class InvalidAddress(val address: String? = null) : RemoteError

    data class TlsFailed(val host: String? = null) : RemoteError

    /** Redirection vers un autre hôte refusée (les jetons ne doivent pas fuiter). */
    data object RedirectRefused : RemoteError

    data class Http(val code: Int) : RemoteError

    /** [service] : nom du produit attendu (« Kodi », « plex.tv »…), sans traduction. */
    data class UnexpectedResponse(val service: String? = null) : RemoteError

    /**
     * [detail] : texte de l'appareil, affiché tel quel. [code] : code d'erreur du protocole
     * (JSON-RPC, UPnP, ADB, Cast).
     */
    data class DeviceRefused(val detail: String? = null, val code: String? = null) : RemoteError

    data object CredentialsRejected : RemoteError

    /** Jeton absent, expiré ou utilisateur disparu : il faut se reconnecter. */
    data object SessionExpired : RemoteError

    data object PasswordRequired : RemoteError

    data object PasswordRejected : RemoteError

    /** Code saisi (PIN, code d'appairage) refusé. */
    data object CodeRejected : RemoteError

    data object CodeExpired : RemoteError

    data object AdminRequired : RemoteError

    /** Secret illisible (clé du Keystore perdue ou invalidée, données abîmées) : il a été effacé. */
    data object StoredSecretUnreadable : RemoteError

    /** Keystore momentanément indisponible : le secret est CONSERVÉ, réessayer suffit en général. */
    data object SecretStoreUnavailable : RemoteError

    data object NothingPlaying : RemoteError

    /** Aucun client (lecteur) contrôlable sur le serveur, ou client disparu. */
    data object NoControllableClient : RemoteError

    /** Élément (file d'attente, épisode, session) introuvable. */
    data object ItemNotFound : RemoteError

    data object SessionEnded : RemoteError

    data class SetupRequired(val setup: Setup) : RemoteError
}

enum class Setup {
    /** Roku : Paramètres › Système › Paramètres système avancés › Contrôle par applications mobiles › Accès réseau. */
    ROKU_NETWORK_ACCESS,

    /** Fire TV / Android TV : débogage réseau activé et clé de l'application acceptée sur le téléviseur. */
    ADB_DEBUGGING,

    /** Android TV : fenêtre « Associer l'appareil avec un code » ouverte pendant l'appairage. */
    ADB_PAIRING_WINDOW,

    /** AirPlay : récepteur injoignable, ou compatible AirPlay 2 seulement. */
    AIRPLAY_1_REQUIRED,

    /** Jellyfin / Emby : vérifier le port et le chemin de base (ex. /jellyfin). */
    MEDIA_SERVER_BASE_PATH,

    QUICK_CONNECT_DISABLED,

    /** Chromecast : services Google Play absents ou Google Cast indisponible. */
    GOOGLE_CAST,
}

/** L'application en tire le libellé (« Volume absolu non pris en charge par Roku »). */
sealed interface UnsupportedAction {
    data object PlayUrl : UnsupportedAction
    data object Volume : UnsupportedAction
    data object Seek : UnsupportedAction
    data object TextInput : UnsupportedAction
    data object Search : UnsupportedAction
    data class Key(val key: RemoteKey) : UnsupportedAction
    data class Command(val command: UiCommand) : UnsupportedAction
    data class Power(val action: PowerAction) : UnsupportedAction

    /** Méthode du serveur absente de sa version (JSON-RPC Kodi…). */
    data class ServerMethod(val method: String) : UnsupportedAction

    data class MediaType(val type: String) : UnsupportedAction

    data class Characters(val characters: String) : UnsupportedAction

    data object Browse : UnsupportedAction

    data object Play : UnsupportedAction

    data object Enqueue : UnsupportedAction

    /** Impossible pour un client distant. */
    data object EditQueue : UnsupportedAction

    /** Nettoyage de la bibliothèque (Jellyfin/Emby : fait lors de l'analyse). */
    data object CleanLibrary : UnsupportedAction

    data object NoSubtitles : UnsupportedAction

    data object NoAudioTracks : UnsupportedAction

    data object NoChapters : UnsupportedAction

    data object PlayMode : UnsupportedAction
}
