package io.github.ttbox.kodifin.controller

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import io.github.ttbox.kodifin.kodi.KodiEventServer
import io.github.ttbox.kodifin.airplay.AirPlayController
import io.github.ttbox.kodifin.data.Decryption
import io.github.ttbox.kodifin.data.DeviceRepository
import io.github.ttbox.kodifin.data.DeviceSecrets
import io.github.ttbox.kodifin.data.SecretStore
import io.github.ttbox.kodifin.connection.DeviceOptions
import io.github.ttbox.kodifin.connection.forDevice
import io.github.ttbox.kodifin.kodi.KodiClient
import io.github.ttbox.kodifin.kodi.KodiController
import io.github.ttbox.kodifin.kodi.KodiHttpTransport
import io.github.ttbox.kodifin.kodi.KodiImageFetcher
import io.github.ttbox.kodifin.kodi.KodiWebSocketTransport
import io.github.ttbox.kodifin.mediaserver.MediaServerController
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.plex.PlexController
import io.github.ttbox.kodifin.roku.RokuController
import io.github.ttbox.kodifin.upnp.UpnpRendererController
import okhttp3.OkHttpClient
import kotlin.coroutines.cancellation.CancellationException

/** Isolés pour tester le reste en JVM. */
interface PlatformControllers {
    fun fireTv(device: Device): RemoteController
    fun cast(device: Device): RemoteController
}

class ControllerFactory(
    private val http: OkHttpClient,
    private val repository: DeviceRepository,
    private val secrets: SecretStore,
    private val platform: PlatformControllers,
) {
    /** [password] : saisi mais pas encore enregistré (« Tester la connexion »), utilisé en mémoire uniquement. */
    suspend fun create(device: Device, password: String? = null): RemoteController {
        val withInput = if (password != null) withPassword(device, password) else device
        // Client propre à l'appareil (délai, certificat non vérifié épinglé si demandé pour CET appareil) :
        // le client global n'est jamais modifié.
        val http = httpFor(withInput)
        // Secrets déchiffrés ici seulement ; les extras renvoyés à enregistrer sont rechiffrés par le dépôt.
        val revealed = DeviceSecrets.reveal(withInput, secrets)
        if (revealed.unavailable.isNotEmpty()) {
            // Keystore momentanément indisponible : ne rien effacer (le secret est peut-être intact).
            throw RemoteException(RemoteError.SecretStoreUnavailable)
        }
        if (revealed.unreadable.isNotEmpty()) {
            // Secret illisible (clé du Keystore perdue…) : pas de connexion sans lui ; il est purgé pour que
            // la fiche n'annonce plus de mot de passe enregistré, et l'utilisateur est invité à le ressaisir.
            try {
                repository.dropUnreadableSecrets(withInput.id, revealed.unreadable)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Écriture impossible : nouvel essai à la prochaine connexion.
            }
            throw RemoteException(RemoteError.StoredSecretUnreadable)
        }
        val effective = revealed.device
        return when (effective.kind) {
            DeviceKind.KODI -> kodi(effective, http)
            DeviceKind.JELLYFIN, DeviceKind.EMBY ->
                MediaServerController.create(effective, http, repository.installationId())
            else -> createOther(effective, http)
        }
    }

    /** Exposé pour les tests. */
    fun httpFor(device: Device): OkHttpClient = http.forDevice(device)

    private fun kodi(device: Device, http: OkHttpClient): RemoteController {
        val user = device.extras[KodiController.EXTRA_USERNAME]
        val pass = device.extras[KodiController.EXTRA_PASSWORD]
        val wsUrl = DeviceOptions.kodiWebSocketUrl(device)
        val transport = wsUrl?.let { KodiWebSocketTransport(http, it) }
            ?: KodiHttpTransport(http, DeviceOptions.httpBaseUrl(device), user, pass)
        // WebSocket : images via le serveur web HTTP du même appareil (en HTTP, le transport les fournit).
        val images = if (wsUrl != null) KodiImageFetcher(http, DeviceOptions.httpBaseUrl(device), user, pass)::fetch else null
        return KodiController(
            device, KodiClient(transport),
            eventServer = KodiEventServer.fromDevice(device),
            imageFetcher = images,
            webBaseUrl = kodiWebBase(DeviceOptions.httpBaseUrl(device), user, pass),
        )
    }

    /**
     * Identifiants dans l'adresse car le lecteur cible ne connaît pas l'authentification de Kodi.
     * ATTENTION, choix assumé : lors d'un transfert depuis un Kodi protégé, l'URL envoyée au lecteur cible
     * contient le mot de passe Kodi EN CLAIR, que ce lecteur peut conserver ou afficher. C'est le seul moyen
     * pour un lecteur tiers de lire le fichier ; il ne quitte pas le réseau local, mais mieux vaut un compte
     * Kodi dédié au serveur web.
     */
    internal fun kodiWebBase(base: String, user: String?, pass: String?): String? {
        val url = base.toHttpUrlOrNull() ?: return null
        if (user.isNullOrEmpty()) return url.toString()
        return url.newBuilder().username(user).password(pass.orEmpty()).build().toString()
    }

    private suspend fun createOther(device: Device, http: OkHttpClient): RemoteController = when (device.kind) {
        DeviceKind.KODI, DeviceKind.JELLYFIN, DeviceKind.EMBY -> error("traité par create()")
        DeviceKind.PLEX ->
            PlexController(withPlexToken(device, plexAccountToken()), http, androidPlexIdentity(repository.installationId()))
        DeviceKind.UPNP_RENDERER -> UpnpRendererController(device, http)
        DeviceKind.ROKU -> RokuController(device, http)
        DeviceKind.AIRPLAY -> AirPlayController(device, http)
        DeviceKind.FIRE_TV -> platform.fireTv(device)
        DeviceKind.CHROMECAST -> platform.cast(device)
    }

    /** `null` : aucun ou illisible. Keystore momentanément indisponible : échec (à réessayer) plutôt que partir sans jeton. */
    private suspend fun plexAccountToken(): String? {
        val sealed = repository.sealedPlexToken() ?: return null
        return when (val result = secrets.open(sealed)) {
            is Decryption.Plain -> result.value
            Decryption.Lost -> null
            Decryption.Unavailable -> throw RemoteException(RemoteError.SecretStoreUnavailable)
        }
    }

    companion object {
        fun needsSetup(device: Device): Boolean = when (device.kind) {
            DeviceKind.JELLYFIN, DeviceKind.EMBY ->
                !DeviceSecrets.hasToken(device) && device.extras[MediaServerController.EXTRA_USERNAME] == null
            else -> false
        }

        fun withPassword(device: Device, password: String): Device =
            device.copy(extras = device.extras - DeviceSecrets.ENCRYPTED_PASSWORD + (DeviceSecrets.PASSWORD to password))

        /**
         * Le jeton de l'appareil prime ; à défaut, celui du compte lié ([stored]).
         *
         * Limite : le jeton du compte est joint à tout serveur Plex du réseau local sans jeton
         * propre, faute de savoir s'il appartient au compte. Le vérifier demanderait la liste des
         * ressources plex.tv (`/api/v2/resources`, identifiants `clientIdentifier`) et l'identifiant
         * du serveur (`machineIdentifier`), que l'application ne récupère pas. Un appareil se faisant
         * passer pour un serveur Plex sur le LAN pourrait donc obtenir ce jeton.
         */
        fun withPlexToken(device: Device, stored: String?): Device {
            if (device.extras[PlexController.EXTRA_TOKEN] != null || stored == null) return device
            return device.copy(extras = device.extras + (PlexController.EXTRA_TOKEN to stored))
        }
    }
}
