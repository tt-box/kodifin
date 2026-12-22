package io.github.ttbox.kodifin.ui.remote

import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.PlaybackTarget
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.TransferableMedia
import io.github.ttbox.kodifin.mediaserver.MediaServerController
import io.github.ttbox.kodifin.text.UiText
import io.github.ttbox.kodifin.upnp.UpnpRendererController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Destination d'un transfert : appareil enregistré qui lit une adresse ([bubble] : renderer
 * BubbleUPnP Server, conversion à la volée), ou autre client du serveur source ([session], ex.
 * Jellyfin sur la TV), [device] étant alors ce serveur ; [label] : nom de la télécommande
 * enregistrée qui pilote déjà cette session.
 */
data class TransferTarget(
    val device: Device,
    val bubble: Boolean = false,
    val session: PlaybackTarget? = null,
    val label: String? = null,
) {
    /** Clé unique dans la liste (une session et un appareil ne se confondent pas). */
    val key: String get() = session?.let { SESSION_KEY_PREFIX + it.id } ?: device.id
    val name: String get() = label ?: session?.name ?: device.name

    companion object {
        const val SESSION_KEY_PREFIX = "session:"
    }
}

data class TransferState(
    val open: Boolean = false,
    val loading: Boolean = false,
    val media: TransferableMedia? = null,
    val targets: List<TransferTarget> = emptyList(),
    val busy: Boolean = false,
    /** Dernier transfert en échec, affiché dans la boîte (elle couvre les messages éphémères). */
    val error: UiText? = null,
    /** Lecteurs trouvés par « Rechercher sur le réseau » (non enregistrés). */
    val discovered: List<TransferTarget> = emptyList(),
    val scanning: Boolean = false,
    /** Une recherche a déjà eu lieu (« aucun lecteur trouvé » plutôt que le bouton seul). */
    val scanned: Boolean = false,
    /** Transfert fait, lecture arrêtée ici : télécommande de cet appareil à ouvrir. */
    val followDeviceId: String? = null,
) {
    /** Toutes les destinations proposées : sessions du serveur, appareils enregistrés, puis trouvés. */
    val all: List<TransferTarget> get() = targets + discovered
}

/** Natures d'appareils qui savent lire une adresse (`playUrl`). */
val TRANSFER_TARGET_KINDS = setOf(
    DeviceKind.KODI, DeviceKind.CHROMECAST, DeviceKind.UPNP_RENDERER,
    DeviceKind.AIRPLAY, DeviceKind.FIRE_TV, DeviceKind.ROKU,
)

fun transferTargets(devices: List<Device>, currentId: String): List<TransferTarget> = devices
    .filter { it.id != currentId && it.kind in TRANSFER_TARGET_KINDS }
    .map { TransferTarget(it, UpnpRendererController.isBubbleUpnpServer(it)) }
    .sortedWith(compareByDescending<TransferTarget> { it.bubble }.thenBy { it.device.name.lowercase() })

/**
 * Autres clients du serveur source (sessions Jellyfin/Emby pilotables, hors [currentTargetId]
 * qui lit le média) : ils reprennent l'élément par son identifiant. Une session déjà imposée à
 * une télécommande enregistrée du même serveur prend le nom de cette télécommande.
 */
fun sessionTargets(source: Device, sessions: List<PlaybackTarget>, currentTargetId: String?, saved: List<Device>): List<TransferTarget> {
    val names = saved
        .filter { it.id != source.id && it.kind == source.kind && sameServer(it, source) }
        .mapNotNull { d -> d.extras[MediaServerController.EXTRA_SESSION_ID]?.let { it to d.name } }
        .toMap()
    return sessions
        .filter { it.id != currentTargetId }
        .distinctBy { it.id }
        .map { TransferTarget(source, session = it, label = names[it.id]) }
        .sortedBy { it.name.lowercase() }
}

/**
 * Lecteurs trouvés sur le réseau, en plus des destinations déjà listées ([listed]) : ceux qui
 * lisent une adresse, hors source ([source], [currentId]) et hors appareils déjà proposés (même
 * identifiant, ou même nature et même hôte).
 */
fun discoveredTargets(found: List<Device>, listed: List<TransferTarget>, currentId: String, source: Device?): List<TransferTarget> {
    val known = listed.map { it.device } + listOfNotNull(source)
    return found
        .filter { d ->
            d.kind in TRANSFER_TARGET_KINDS && d.id != currentId &&
                known.none { it.id == d.id || (it.kind == d.kind && d.host.isNotBlank() && it.host.equals(d.host, ignoreCase = true)) }
        }
        .distinctBy { it.id }
        .map { TransferTarget(it, UpnpRendererController.isBubbleUpnpServer(it)) }
        .sortedWith(compareByDescending<TransferTarget> { it.bubble }.thenBy { it.device.name.lowercase() })
}

fun sameServer(a: Device, b: Device): Boolean = a.host.equals(b.host, ignoreCase = true) && a.port == b.port

/**
 * L'adresse transmise au lecteur cible contient un secret qu'il pourra conserver : identifiants
 * (`utilisateur:motdepasse@`, Kodi protégé ou partage réseau lu par Kodi) ou jeton d'accès en
 * paramètre (Jellyfin/Emby, Plex).
 * Le dialogue de transfert le signale avant l'envoi ; l'assistant refuse le transfert.
 */
fun TransferableMedia.carriesCredentials(): Boolean = listOfNotNull(url, transcodedUrl).any(::addressCarriesSecret)

/** Paramètres de requête porteurs d'un jeton, comparés sans tenir compte de la casse. */
private val SECRET_QUERY_PARAMS = setOf("apikey", "api_key", "x-plex-token")

/** Repli pour une adresse que [java.net.URI] refuse (espace non encodé…). */
private val SECRET_PATTERN = Regex("""^[a-z][a-z0-9+.-]*://[^/?#]*@|[?&](apikey|api_key|x-plex-token)=""", RegexOption.IGNORE_CASE)

/** Kodi sert un fichier de partage réseau sous `/vfs/<adresse encodée>`, identifiants du partage compris. */
private val NESTED_CREDENTIALS = Regex("""[a-z][a-z0-9+.-]*://[^/?#]*@""", RegexOption.IGNORE_CASE)

/** Une archive sur un partage réseau (`zip://smb%3a…`) est encodée une fois de plus par niveau. */
private const val MAX_NESTING = 4

private fun nestedCredentials(address: String): Boolean {
    val afterHost = address.substringAfter("://", "").substringAfter('/', "")
    return generateSequence(afterHost) { text ->
        runCatching { java.net.URLDecoder.decode(text, "UTF-8") }.getOrNull()?.takeIf { it != text }
    }.take(MAX_NESTING).any(NESTED_CREDENTIALS::containsMatchIn)
}

internal fun addressCarriesSecret(address: String): Boolean {
    if (nestedCredentials(address)) return true
    val uri = runCatching { java.net.URI(address) }.getOrNull() ?: return SECRET_PATTERN.containsMatchIn(address)
    if (!uri.rawUserInfo.isNullOrEmpty()) return true
    return uri.rawQuery.orEmpty().split('&').any { param ->
        val name = param.substringBefore('=')
        val decoded = runCatching { java.net.URLDecoder.decode(name, "UTF-8") }.getOrDefault(name)
        decoded.lowercase() in SECRET_QUERY_PARAMS
    }
}

/**
 * Lecteur trouvé sur le réseau (non enregistré, donc jamais choisi par l'utilisateur auparavant)
 * et média porteur d'un secret : le transfert demande une confirmation explicite.
 */
fun TransferState.needsCredentialsConfirmation(targetKey: String?): Boolean =
    media?.carriesCredentials() == true && discovered.any { it.key == targetKey }

/**
 * Raccourci de transfert dans la barre du haut : appareil connecté qui sait céder sa lecture
 * ([RemoteFeatures.transferOut]) et média en cours (titre ou durée connus).
 */
fun RemoteUiState.showsTransferShortcut(): Boolean {
    val p = playback ?: return false
    return connected && features.transferOut && (p.durationMs > 0 || !p.title.isNullOrBlank())
}

/** En deçà, la reprise se fait au début (inutile d'attendre le démarrage pour sauter). */
const val MIN_RESUME_MS = 5_000L

/**
 * Lance [media] sur [target] puis, si le lecteur sait sauter, reprend à la même position une fois
 * la lecture démarrée (durée connue, au plus [settleTimeoutMs]). [transcode] : variante convertie
 * par le serveur, qui démarre déjà à la bonne position.
 *
 * Une reprise de position impossible n'est pas un échec : la lecture a démarré, et l'appelant doit
 * encore arrêter la source.
 */
suspend fun transferPlayback(
    media: TransferableMedia,
    target: RemoteController,
    transcode: Boolean,
    settleTimeoutMs: Long = 20_000,
) {
    target.connect()
    val converted = transcode && media.transcodedUrl != null
    target.playUrl(if (converted) media.transcodedUrl!! else media.url, media.title)
    if (converted || media.positionMs < MIN_RESUME_MS || Capability.SEEK !in target.capabilities) return
    try {
        withTimeoutOrNull(settleTimeoutMs) { target.playbackState().first { it.durationMs > 0 } } ?: return
        target.seekTo(media.positionMs)
    } catch (_: CancellationException) {
        // Délai interne au contrôleur : simple échec ; seule l'annulation du transfert se propage.
        currentCoroutineContext().ensureActive()
    } catch (_: Exception) {
        // Lecture reprise au début.
    }
}
