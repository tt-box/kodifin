package io.github.ttbox.kodifin.assistant

import io.github.ttbox.kodifin.connection.NetworkGuard
import io.github.ttbox.kodifin.connection.Problem
import io.github.ttbox.kodifin.connection.diagnose
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.PlaybackState
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.SupportsLibrary
import io.github.ttbox.kodifin.model.SupportsSearch
import io.github.ttbox.kodifin.model.SupportsSeekStep
import io.github.ttbox.kodifin.model.SupportsTransferOut
import io.github.ttbox.kodifin.model.TransferableMedia
import io.github.ttbox.kodifin.model.UnsupportedActionException
import io.github.ttbox.kodifin.remote.ConnectionFailedException
import io.github.ttbox.kodifin.remote.NetworkBlockedException
import io.github.ttbox.kodifin.remote.OneShotRemote
import io.github.ttbox.kodifin.ui.remote.RemoteDependencies
import io.github.ttbox.kodifin.ui.remote.TRANSFER_TARGET_KINDS
import io.github.ttbox.kodifin.ui.remote.carriesCredentials
import io.github.ttbox.kodifin.ui.remote.transferPlayback
import io.github.ttbox.kodifin.voice.normalizeVoice
import io.github.ttbox.kodifin.voice.pickPlayable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlin.math.abs

/** [kind] est traduit en exception AppFunctions par le service. */
class AssistantException(val kind: Kind, message: String) : Exception(message) {
    enum class Kind { DISABLED, INVALID_ARGUMENT, NOT_FOUND, NOT_SUPPORTED, DEVICE_ERROR }
}

/** Aucune adresse ni identifiant. */
data class AssistantDevice(val name: String, val type: String)

data class AssistantNowPlaying(
    val deviceName: String,
    val title: String?,
    val playing: Boolean,
    val positionSeconds: Long,
    val durationSeconds: Long,
    val volumePercent: Int?,
)

/**
 * Appareil désigné par son nom, connexion ouverte le temps de la commande. Les messages sont destinés
 * à l'assistant, qui les reformule : pas des textes de l'interface. [enabled] est relu à chaque appel.
 */
class AssistantCommands(
    private val enabled: suspend () -> Boolean,
    private val deps: RemoteDependencies,
    io: CoroutineDispatcher = Dispatchers.IO,
    stateTimeoutMs: Long = OneShotRemote.STATE_TIMEOUT_MS,
) {
    private val remote = OneShotRemote(deps, io, stateTimeoutMs)

    suspend fun devices(): List<AssistantDevice> {
        ensureEnabled()
        return allDevices().map { AssistantDevice(it.name, it.kind.label) }
    }

    suspend fun nowPlaying(deviceName: String?): AssistantNowPlaying = withDevice(deviceName) { device, c ->
        val state = playbackState(c)
            ?: if (Capability.NOW_PLAYING in c.capabilities) unreadableState(device) else unsupported(device, "la lecture de son état")
        AssistantNowPlaying(
            deviceName = device.name,
            title = safeTitle(state.title),
            playing = state.isPlaying,
            positionSeconds = state.positionMs / 1000,
            durationSeconds = state.durationMs / 1000,
            volumePercent = state.volumePercent,
        )
    }

    /** [action] : PAUSE, RESUME, STOP, NEXT ou PREVIOUS. */
    suspend fun playback(action: String, deviceName: String?): String {
        val kind = PlaybackAction.entries.firstOrNull { it.name.equals(action.trim(), ignoreCase = true) }
            ?: invalid("Action inconnue : « $action ». Valeurs possibles : ${PlaybackAction.entries.joinToString()}.")
        return withDevice(deviceName) { device, c ->
            when (kind) {
                PlaybackAction.PAUSE, PlaybackAction.RESUME -> {
                    val wantPlaying = kind == PlaybackAction.RESUME
                    requireKey(device, c, RemoteKey.PLAY_PAUSE, "la pause et la reprise")
                    val state = playbackState(c)
                    when {
                        // Une bascule à l'aveugle pourrait faire l'inverse de la demande.
                        state == null && Capability.NOW_PLAYING in c.capabilities -> unreadableState(device)
                        state?.isPlaying == wantPlaying ->
                            if (wantPlaying) "La lecture est déjà en cours sur ${device.name}." else "La lecture est déjà en pause sur ${device.name}."
                        else -> {
                            c.send(RemoteKey.PLAY_PAUSE)
                            when {
                                // Roku, Fire TV, Plex : la bascule est la seule commande possible.
                                state == null -> "Touche lecture/pause envoyée à ${device.name}, qui ne publie pas son état."
                                wantPlaying -> "Lecture reprise sur ${device.name}."
                                else -> "Lecture mise en pause sur ${device.name}."
                            }
                        }
                    }
                }
                PlaybackAction.STOP -> keyThen(device, c, RemoteKey.STOP, "Lecture arrêtée")
                PlaybackAction.NEXT -> keyThen(device, c, RemoteKey.NEXT, "Élément suivant")
                PlaybackAction.PREVIOUS -> keyThen(device, c, RemoteKey.PREVIOUS, "Élément précédent")
            }
        }
    }

    /** [times] : 0 vaut 1. */
    suspend fun navigate(button: String, times: Int, deviceName: String?): String {
        val key = NAVIGATION_KEYS.firstOrNull { it.name.equals(button.trim(), ignoreCase = true) }
            ?: invalid("Touche inconnue : « $button ». Valeurs possibles : ${NAVIGATION_KEYS.joinToString()}.")
        val count = times.coerceIn(1, MAX_REPEAT)
        return withDevice(deviceName) { device, c ->
            requireKey(device, c, key, "la touche $key")
            repeat(count) { c.send(key) }
            val repeated = if (count > 1) " ($count fois)" else ""
            "Touche $key envoyée à ${device.name}$repeated."
        }
    }

    suspend fun setVolume(levelPercent: Int, deviceName: String?): String {
        if (levelPercent !in 0..100) invalid("Le volume doit être compris entre 0 et 100 (reçu : $levelPercent).")
        return withDevice(deviceName) { device, c ->
            if (Capability.VOLUME !in c.capabilities) unsupported(device, "le réglage du volume")
            c.setVolume(levelPercent)
            "Volume de ${device.name} réglé à $levelPercent %."
        }
    }

    /** MUTE bascule ; [steps] : 0 vaut 1. */
    suspend fun adjustVolume(direction: String, steps: Int, deviceName: String?): String {
        val dir = direction.trim().uppercase()
        if (dir !in VOLUME_DIRECTIONS) invalid("Direction inconnue : « $direction ». Valeurs possibles : ${VOLUME_DIRECTIONS.joinToString()}.")
        val count = steps.coerceIn(1, MAX_REPEAT)
        return withDevice(deviceName) { device, c ->
            if (dir == "MUTE") {
                requireKey(device, c, RemoteKey.MUTE, "la coupure du son")
                c.send(RemoteKey.MUTE)
                return@withDevice "Son de ${device.name} coupé ou rétabli."
            }
            val up = dir == "UP"
            val key = if (up) RemoteKey.VOLUME_UP else RemoteKey.VOLUME_DOWN
            if (key in c.supportedKeys) {
                repeat(count) { c.send(key) }
                return@withDevice if (up) "Volume de ${device.name} monté." else "Volume de ${device.name} baissé."
            }
            // Pas de touche volume (UPnP…) : pas de 5 % à partir du volume connu.
            val current = playbackState(c)?.volumePercent
            if (Capability.VOLUME !in c.capabilities || current == null) unsupported(device, "le réglage du volume")
            val target = (current + VOLUME_STEP * count * (if (up) 1 else -1)).coerceIn(0, 100)
            c.setVolume(target)
            "Volume de ${device.name} réglé à $target %."
        }
    }

    /** Négatif : en arrière. */
    suspend fun seek(offsetSeconds: Int, deviceName: String?): String {
        if (offsetSeconds == 0) invalid("Le décalage ne peut pas être nul.")
        val deltaMs = offsetSeconds * 1000L
        val forward = offsetSeconds > 0
        return withDevice(deviceName) { device, c ->
            val done = (if (forward) "Avance" else "Recul") + " de ${abs(offsetSeconds)} s sur ${device.name}."
            val state = if (c is SupportsSeekStep) null else playbackState(c)
            when {
                c is SupportsSeekStep -> {
                    c.seekBy(deltaMs)
                    done
                }
                Capability.SEEK in c.capabilities && state != null && state.durationMs > 0 -> {
                    c.seekTo((state.positionMs + deltaMs).coerceIn(0, state.durationMs))
                    done
                }
                else -> {
                    val key = if (forward) RemoteKey.FAST_FORWARD else RemoteKey.REWIND
                    requireKey(device, c, key, "le déplacement dans le média")
                    c.send(key)
                    (if (forward) "Avance rapide" else "Retour rapide") + " sur ${device.name} (saut précis non pris en charge)."
                }
            }
        }
    }

    /** Lance seulement s'il n'y a pas d'ambiguïté. */
    suspend fun playMedia(title: String, deviceName: String?): String {
        if (title.isBlank()) invalid("Le titre ne peut pas être vide.")
        return withDevice(deviceName) { device, c ->
            if (c !is SupportsSearch || c !is SupportsLibrary) unsupported(device, "la recherche et la lecture d'un titre")
            val results = c.search(title.trim(), emptySet(), SEARCH_LIMIT)
            val pick = pickPlayable(title, results)
            when {
                pick != null -> {
                    c.play(pick.id)
                    "Lecture de « ${pick.title} » sur ${device.name}."
                }
                results.isEmpty() -> throw AssistantException(AssistantException.Kind.NOT_FOUND, "Aucun résultat pour « $title » sur ${device.name}.")
                else -> invalid(
                    "Plusieurs résultats pour « $title » sur ${device.name} : " +
                        results.take(CANDIDATES).joinToString { e -> "« ${e.title} »" + e.year?.let { " ($it)" }.orEmpty() } +
                        ". Précisez le titre ou, pour des titres identiques, choisissez dans l'application Kodifin.",
                )
            }
        }
    }

    /** Source omise : le seul autre appareil enregistré. */
    suspend fun transferPlayback(targetDeviceName: String, sourceDeviceName: String?): String {
        ensureEnabled()
        if (targetDeviceName.isBlank()) invalid("L'appareil de destination est obligatoire.")
        val all = allDevices()
        val target = resolve(all, targetDeviceName)
        if (target.kind !in TRANSFER_TARGET_KINDS) {
            throw AssistantException(
                AssistantException.Kind.NOT_SUPPORTED,
                "${target.name} (${target.kind.label}) ne peut pas recevoir une lecture transférée.",
            )
        }
        val others = all.filter { it.id != target.id }
        val sourceName = sourceDeviceName?.takeIf { it.isNotBlank() } ?: others.singleOrNull()?.name
            ?: invalid("Précisez l'appareil source parmi : ${others.joinToString { it.name }}.")
        if (resolve(all, sourceName).id == target.id) invalid("La source et la destination sont le même appareil.")
        return withDevice(sourceName) { source, c ->
            if (c !is SupportsTransferOut) unsupported(source, "le transfert de lecture")
            val media = c.currentMedia()
                ?: throw AssistantException(AssistantException.Kind.NOT_FOUND, "Rien de transférable en lecture sur ${source.name}.")
            // L'adresse du média donnerait au lecteur cible un mot de passe ou un jeton : l'application
            // l'affiche avant l'envoi, l'assistant ne peut pas recueillir cet accord.
            if (media.carriesCredentials()) {
                throw AssistantException(
                    AssistantException.Kind.NOT_SUPPORTED,
                    "Ce média ne peut être transféré que depuis l'application Kodifin, qui demande d'abord votre accord.",
                )
            }
            sendTo(target, source, media)
            val what = safeTitle(media.title)?.let { " de « $it »" }.orEmpty()
            val done = "Lecture$what transférée de ${source.name} vers ${target.name}."
            if (stopSource(c)) done else "$done Elle n'a pas pu être arrêtée sur ${source.name}, où elle continue peut-être."
        }
    }

    /** Échec attribué à [target] : [withDevice] l'imputerait à la source, seule connexion qu'il connaît. */
    private suspend fun sendTo(target: Device, source: Device, media: TransferableMedia) {
        try {
            remote.useUnconnected(target) { _, t -> transferPlayback(media, t, transcode = false) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: NetworkBlockedException) {
            throw e
        } catch (_: UnsupportedActionException) {
            throw AssistantException(
                AssistantException.Kind.NOT_SUPPORTED,
                "${target.name} ne sait pas lire ce média. La lecture n'a pas été arrêtée sur ${source.name}.",
            )
        } catch (e: Exception) {
            throw AssistantException(
                AssistantException.Kind.DEVICE_ERROR,
                "Transfert vers ${target.name} impossible (${reasonOf(e)}). La lecture n'a pas été arrêtée sur ${source.name}.",
            )
        }
    }

    private suspend fun stopSource(c: RemoteController): Boolean {
        if (RemoteKey.STOP !in c.supportedKeys) return false
        return try {
            c.send(RemoteKey.STOP)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun ensureEnabled() {
        if (!enabled()) {
            throw AssistantException(
                AssistantException.Kind.DISABLED,
                "Le pilotage par l'assistant est désactivé dans les réglages de Kodifin.",
            )
        }
    }

    private suspend fun <T> withDevice(deviceName: String?, block: suspend (Device, RemoteController) -> T): T {
        ensureEnabled()
        val all = allDevices()
        val device = resolve(all, deviceName)
        return try {
            // L'appareil relu par [remote] porte son nom enregistré, qui peut contenir l'adresse.
            remote.use(device) { stored, c -> block(stored.copy(name = device.name), c) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: AssistantException) {
            throw e
        } catch (e: NetworkBlockedException) {
            throw AssistantException(AssistantException.Kind.DEVICE_ERROR, networkBlockedMessage(e, (all.firstOrNull { it.id == e.device.id } ?: device).name))
        } catch (e: ConnectionFailedException) {
            throw AssistantException(AssistantException.Kind.DEVICE_ERROR, "Connexion à ${device.name} impossible (${reasonOf(e.cause ?: e)}).")
        } catch (_: UnsupportedActionException) {
            throw AssistantException(AssistantException.Kind.NOT_SUPPORTED, "${device.name} ne prend pas en charge cette commande.")
        } catch (e: Exception) {
            throw AssistantException(AssistantException.Kind.DEVICE_ERROR, "${device.name} a refusé la commande (${reasonOf(e)}).")
        }
    }

    private suspend fun allDevices(): List<Device> = withAssistantNames(deps.allDevices())

    private suspend fun playbackState(c: RemoteController): PlaybackState? = remote.playbackState(c)

    private suspend fun keyThen(device: Device, c: RemoteController, key: RemoteKey, done: String): String {
        requireKey(device, c, key, "la touche $key")
        c.send(key)
        return "$done sur ${device.name}."
    }

    private fun requireKey(device: Device, c: RemoteController, key: RemoteKey, what: String) {
        if (key !in c.supportedKeys) unsupported(device, what)
    }

    private fun unsupported(device: Device, what: String): Nothing =
        throw AssistantException(AssistantException.Kind.NOT_SUPPORTED, "${device.name} (${device.kind.label}) ne prend pas en charge $what.")

    private fun unreadableState(device: Device): Nothing =
        throw AssistantException(AssistantException.Kind.DEVICE_ERROR, "L'état de lecture de ${device.name} n'a pas pu être lu.")

    private enum class PlaybackAction { PAUSE, RESUME, STOP, NEXT, PREVIOUS }

    internal companion object {
        val NAVIGATION_KEYS = listOf(
            RemoteKey.UP, RemoteKey.DOWN, RemoteKey.LEFT, RemoteKey.RIGHT, RemoteKey.SELECT,
            RemoteKey.BACK, RemoteKey.HOME, RemoteKey.MENU, RemoteKey.INFO,
        )
        val VOLUME_DIRECTIONS = listOf("UP", "DOWN", "MUTE")
        const val MAX_REPEAT = 10
        const val VOLUME_STEP = 5
        const val SEARCH_LIMIT = 10
        const val CANDIDATES = 5

        /**
         * Nom exact (sans casse ni accents), puis nom qui contient la demande (ou l'inverse), puis nature
         * (« Kodi », « Chromecast »), à condition d'être unique. Nom omis : le seul appareil enregistré.
         */
        fun resolve(devices: List<Device>, name: String?): Device {
            if (devices.isEmpty()) throw AssistantException(AssistantException.Kind.NOT_FOUND, "Aucun appareil n'est enregistré dans Kodifin.")
            val names = devices.joinToString { it.name }
            val q = normalizeVoice(name.orEmpty())
            if (q.isEmpty()) {
                return devices.singleOrNull() ?: invalid("Plusieurs appareils sont enregistrés : précisez deviceName parmi : $names.")
            }
            val norm = devices.associateWith { normalizeVoice(it.name) }
            val steps = listOf<(Device) -> Boolean>(
                { norm.getValue(it) == q },
                { norm.getValue(it).contains(q) || (norm.getValue(it).isNotEmpty() && q.contains(norm.getValue(it))) },
                { normalizeVoice(it.kind.label).contains(q) || q.contains(normalizeVoice(it.kind.label)) },
            )
            for (step in steps) {
                val matches = devices.filter(step)
                if (matches.size == 1) return matches.single()
                if (matches.size > 1) invalid("« $name » désigne plusieurs appareils : ${matches.joinToString { it.name }}. Précisez.")
            }
            throw AssistantException(AssistantException.Kind.NOT_FOUND, "Aucun appareil nommé « $name ». Appareils enregistrés : $names.")
        }

        /** [name] : nom donné à l'assistant, celui de l'exception pouvant contenir l'adresse. */
        fun networkBlockedMessage(e: NetworkBlockedException, name: String): String = when (e.check.message) {
            NetworkGuard.NETWORK_UNVERIFIED_NEEDS_LOCATION ->
                "Le réseau Wi-Fi actuel ne peut pas être vérifié pour $name : autorisez la localisation pour Kodifin " +
                    "(et activez-la) afin d'appliquer sa restriction de réseau."
            NetworkGuard.NETWORK_UNVERIFIED ->
                "Le réseau Wi-Fi actuel ne peut pas être vérifié pour $name, dont la connexion est limitée à certains réseaux."
            NetworkGuard.WIFI_REQUIRED -> "$name n'est pilotable qu'en Wi-Fi."
            else ->
                "$name n'est pilotable que depuis les réseaux Wi-Fi autorisés dans ses réglages ; le réseau actuel n'en fait pas partie."
        }

        /**
         * Libellé générique SANS PARAMÈTRE, jamais le `message` d'une exception (adresse IP, nom d'hôte,
         * empreinte, texte du serveur) : rien ne doit permettre de localiser l'appareil ni le réseau.
         */
        fun reasonOf(error: Throwable): String {
            val reason = generateSequence(error) { e -> e.cause?.takeIf { it !== e } }.take(MAX_CAUSES)
                .firstNotNullOfOrNull { (it as? RemoteException)?.reason }
            stateReason(reason)?.let { return it }
            return when (diagnose(error).problem) {
                Problem.UNKNOWN_HOST -> "adresse de l'appareil introuvable"
                Problem.REFUSED -> "connexion refusée par l'appareil"
                Problem.TIMEOUT -> "l'appareil n'a pas répondu à temps"
                Problem.CREDENTIALS -> "identifiants refusés, à vérifier dans les réglages de l'appareil dans Kodifin"
                Problem.CERTIFICATE -> "certificat de l'appareil non reconnu, à vérifier dans les réglages de l'appareil dans Kodifin"
                Problem.CERTIFICATE_CHANGED -> "le certificat de l'appareil a changé, à vérifier dans les réglages de l'appareil dans Kodifin"
                Problem.TLS -> "échec de la connexion sécurisée"
                Problem.REDIRECT -> "redirection vers un autre serveur refusée"
                Problem.UNEXPECTED_RESPONSE -> "réponse inattendue de l'appareil"
                Problem.UNREACHABLE -> "appareil injoignable"
                Problem.HTTP -> "erreur renvoyée par le serveur"
                Problem.OTHER -> otherReason(reason)
            }
        }

        private fun stateReason(reason: RemoteError?): String? = when (reason) {
            RemoteError.NothingPlaying -> "rien n'est en cours de lecture"
            RemoteError.NoControllableClient -> "aucun lecteur contrôlable"
            RemoteError.ItemNotFound -> "élément introuvable"
            RemoteError.SessionEnded -> "session terminée par l'appareil"
            RemoteError.AdminRequired -> "action réservée à un administrateur du serveur"
            RemoteError.PasswordRequired -> "mot de passe requis, à saisir dans les réglages de l'appareil dans Kodifin"
            else -> null
        }

        private fun otherReason(reason: RemoteError?): String = when (reason) {
            is RemoteError.Unreachable -> "appareil injoignable"
            is RemoteError.Interrupted -> "échange interrompu"
            RemoteError.Timeout -> "l'appareil n'a pas répondu à temps"
            is RemoteError.ResponseTooLarge -> "réponse trop volumineuse"
            is RemoteError.InvalidAddress -> "adresse de l'appareil invalide"
            is RemoteError.TlsFailed -> "échec de la connexion sécurisée"
            RemoteError.RedirectRefused -> "redirection vers un autre serveur refusée"
            is RemoteError.Http -> "erreur renvoyée par le serveur"
            is RemoteError.UnexpectedResponse -> "réponse inattendue de l'appareil"
            is RemoteError.DeviceRefused -> "requête refusée par l'appareil"
            RemoteError.CredentialsRejected, RemoteError.SessionExpired, RemoteError.PasswordRejected ->
                "identifiants refusés, à vérifier dans les réglages de l'appareil dans Kodifin"
            RemoteError.CodeRejected, RemoteError.CodeExpired -> "code refusé ou expiré"
            RemoteError.StoredSecretUnreadable, RemoteError.SecretStoreUnavailable ->
                "identifiants enregistrés illisibles, à ressaisir dans Kodifin"
            is RemoteError.SetupRequired -> "réglage nécessaire sur l'appareil, voir Kodifin"
            else -> "erreur de communication avec l'appareil"
        }

        private const val MAX_CAUSES = 20

        private fun invalid(message: String): Nothing = throw AssistantException(AssistantException.Kind.INVALID_ARGUMENT, message)
    }
}
