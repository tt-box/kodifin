package io.github.ttbox.kodifin.mediaserver

import kotlin.coroutines.cancellation.CancellationException
import io.github.ttbox.kodifin.model.SupportsItemInfo
import io.github.ttbox.kodifin.model.MediaItemInfo
import io.github.ttbox.kodifin.model.DeclaresAvailability
import io.github.ttbox.kodifin.model.ControlFeature
import io.github.ttbox.kodifin.model.TransferableMedia
import io.github.ttbox.kodifin.model.SupportsTransferIn
import io.github.ttbox.kodifin.model.SupportsTransferOut
import io.github.ttbox.kodifin.model.Chapter
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.DescribesServer
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.HttpStatusException
import io.github.ttbox.kodifin.model.MediaDetails
import io.github.ttbox.kodifin.model.MediaEntry
import io.github.ttbox.kodifin.model.MediaKind
import io.github.ttbox.kodifin.model.MediaSection
import io.github.ttbox.kodifin.model.SeriesContext
import io.github.ttbox.kodifin.model.SupportsImages
import io.github.ttbox.kodifin.model.SupportsSearch
import io.github.ttbox.kodifin.model.SupportsSeries
import io.github.ttbox.kodifin.model.MediaTrack
import io.github.ttbox.kodifin.model.PersistsCredentials
import io.github.ttbox.kodifin.model.PlaybackState
import io.github.ttbox.kodifin.model.PlaybackTarget
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.RepeatMode
import io.github.ttbox.kodifin.model.SupportsChapters
import io.github.ttbox.kodifin.model.SupportsLibrary
import io.github.ttbox.kodifin.model.SupportsLibraryMaintenance
import io.github.ttbox.kodifin.model.SupportsNotify
import io.github.ttbox.kodifin.model.SupportsPlayMode
import io.github.ttbox.kodifin.model.SupportsQueue
import io.github.ttbox.kodifin.model.SupportsSeekStep
import io.github.ttbox.kodifin.model.SupportsTargets
import io.github.ttbox.kodifin.model.Setup
import io.github.ttbox.kodifin.model.SupportsTracks
import io.github.ttbox.kodifin.model.SupportsUiCommands
import io.github.ttbox.kodifin.model.UiCommand
import io.github.ttbox.kodifin.model.UnsupportedAction
import io.github.ttbox.kodifin.model.UnsupportedActionException
import io.github.ttbox.kodifin.model.requireKey
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Pilote une session cliente d'un serveur Jellyfin/Emby ; la cible est `extras[sessionId]` ou la session
 * contrôlable la plus pertinente (hors Kodifin).
 * 
 * Session disparue (404) : retrouvée uniquement sur la même machine (`DeviceId`), sans jamais rejouer
 * la commande vers une autre session. Jeton refusé (401) : UNE réauthentification (mot de passe en mémoire,
 * sinon vide) ; refusée, [RemoteError.SessionExpired] sans plus solliciter le serveur (verrouillage du compte).
 * Touches et [uiCommands] filtrées par les `SupportedCommands` de la session (absentes ou vides : tout permis).
 */
class MediaServerController(
    override val device: Device,
    private val client: MediaServerClient,
    private val pollIntervalMs: Long = 2_000,
    private val ownDeviceId: String? = null,
    /** Remplaçable dans les tests. */
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : RemoteController, PersistsCredentials, DescribesServer,
    SupportsTargets, SupportsTracks, SupportsSeekStep, SupportsPlayMode, SupportsChapters,
    SupportsUiCommands, SupportsNotify, SupportsLibraryMaintenance, SupportsLibrary, SupportsQueue,
    SupportsSeries, SupportsSearch, SupportsImages, SupportsTransferOut, SupportsTransferIn, SupportsItemInfo,
    DeclaresAvailability {

    /**
     * Masque ce que le client refuse (`SupportedCommands`) et ce que le serveur ne permet jamais (nettoyage, file d'un autre client).
     */
    override fun isAvailable(feature: ControlFeature): Boolean {
        val commands = knownCommands()
        return when (feature) {
            ControlFeature.NOTIFY -> accepts(commands, "DisplayMessage")
            ControlFeature.CLEAN_LIBRARY, ControlFeature.QUEUE_EDIT -> false
            ControlFeature.PLAY_MODE -> accepts(commands, "SetRepeatMode") || accepts(commands, "SetShuffleQueue")
            ControlFeature.TRACKS -> accepts(commands, "SetAudioStreamIndex") || accepts(commands, "SetSubtitleStreamIndex")
            ControlFeature.SCAN_LIBRARY, ControlFeature.CHAPTERS -> true
            // FastForward/Rewind de jellyfin-web sont des sauts (touches REWIND/FAST_FORWARD), pas des vitesses.
            ControlFeature.SPEED -> false
        }
    }

    override suspend fun itemInfo(entryId: String): MediaItemInfo? {
        val uid = requireUserId()
        return try {
            withAuth { client.item(uid, entryId) }.toInfo()
        } catch (e: HttpStatusException) {
            if (e.code == 404 || e.code == 400) null else throw e
        }
    }

    override suspend fun nowPlayingInfo(): MediaItemInfo? {
        val id = withCurrent { it.nowPlaying?.id }?.takeIf { it.isNotBlank() } ?: return null
        return itemInfo(id)
    }

    /**
     * Lu en direct (`/Videos/{id}/stream.<conteneur>?static=true`), avec une variante convertie (H.264/AAC MP4,
     * MP3) ; le jeton est dans l'adresse ([MediaServerClient.tokenQueryParameter]).
     */
    override suspend fun currentMedia(): TransferableMedia? = withCurrent { s ->
        val item = s.nowPlaying ?: return@withCurrent null
        val id = item.id?.takeIf { it.isNotBlank() } ?: return@withCurrent null
        val token = client.requireToken()
        val audio = item.isAudio
        val kind = if (audio) "Audio" else "Videos"
        val container = item.container?.substringBefore(',')?.trim()?.lowercase()
            ?.takeIf { it.matches(Regex("[a-z0-9]{1,8}")) }
        val common = buildMap {
            put(client.tokenQueryParameter, token)
            s.playState?.mediaSourceId?.takeIf { it.isNotBlank() }?.let { put("MediaSourceId", it) }
        }
        val position = s.playState?.positionTicks ?: 0
        val startAt = if (position > 0) mapOf("StartTimeTicks" to position.toString()) else emptyMap()
        val direct = client.url(kind, id, if (container != null) "stream.$container" else "stream", query = common + ("static" to "true"))
        val converted = if (audio) {
            mapOf("AudioCodec" to "mp3", "MaxStreamingBitrate" to "320000")
        } else {
            mapOf("VideoCodec" to "h264", "AudioCodec" to "aac", "MaxStreamingBitrate" to "20000000", "AudioChannels" to "2")
        }
        val transcoded = client.url(
            kind, id, if (audio) "stream.mp3" else "stream.mp4",
            query = common + converted + startAt +
                mapOf("static" to "false", "DeviceId" to TRANSFER_DEVICE_ID, "PlaySessionId" to java.util.UUID.randomUUID().toString()),
        )
        TransferableMedia(
            url = direct.toString(),
            title = item.name.ifBlank { null },
            positionMs = position / TICKS_PER_MS,
            transcodedUrl = transcoded.toString(),
            itemId = id,
        )
    }

    /**
     * `PlayNow` + `startPositionTicks` : le client cible lit lui-même depuis le serveur, sans jeton à lui transmettre.
     */
    override suspend fun resume(media: TransferableMedia, targetId: String) {
        val itemId = media.itemId?.takeIf { it.isNotBlank() } ?: throw RemoteException(RemoteError.ItemNotFound)
        withAuth { client.sessions(userId) }.firstOrNull { it.id == targetId && it.isControllable() }
            ?: throw RemoteException(RemoteError.NoControllableClient)
        withAuth { client.play(targetId, "PlayNow", listOf(itemId), startPositionTicks = media.positionMs * TICKS_PER_MS) }
        launched(targetId)
    }

    override fun persistableExtras(): Map<String, String> = buildMap {
        putAll(device.extras - EXTRA_PASSWORD - EXTRA_SESSION_ID - EXTRA_SESSION_DEVICE_ID - EXTRA_TOKEN - EXTRA_USER_ID)
        client.accessToken?.let { put(EXTRA_TOKEN, it) }
        userId?.let { put(EXTRA_USER_ID, it) }
        pinnedSessionId?.let { id ->
            put(EXTRA_SESSION_ID, id)
            pinnedDeviceId?.let { put(EXTRA_SESSION_DEVICE_ID, it) }
        }
        detectedBasePath?.let { put(EXTRA_BASE_PATH, it) }
    }

    /** Ex. `/jellyfin`, à enregistrer. */
    @Volatile private var detectedBasePath: String? = null

    /** Navigation, saisie et volume absolu seulement si le client les accepte. */
    override val capabilities: Set<Capability>
        get() {
            val commands = knownCommands()
            return buildSet {
                add(Capability.PLAYBACK); add(Capability.SEEK); add(Capability.NOW_PLAYING)
                if (accepts(commands, "SetVolume")) add(Capability.VOLUME)
                if (accepts(commands, "MoveUp") || accepts(commands, "Select")) add(Capability.NAVIGATION)
                if (accepts(commands, "SendString")) add(Capability.TEXT_INPUT)
            }
        }

    @Volatile private var lastSession: SessionDto? = null

    /** `Video`, `Audio`… par élément parcouru, pour [play]. */
    private val knownMediaTypes = ConcurrentHashMap<String, String>()

    /** Repli quand la session ne publie ni pistes ni chapitres. */
    @Volatile private var itemDetailsCache: Pair<String, ItemDto>? = null

    /** En minuscules ; vide : inconnues. */
    private fun knownCommands(): Set<String> = lastSession?.commands.orEmpty().mapTo(HashSet()) { it.lowercase() }

    private fun accepts(commands: Set<String>, command: String) = commands.isEmpty() || command.lowercase() in commands

    override val supportedKeys: Set<RemoteKey>
        get() {
            val commands = knownCommands()
            return RemoteKey.entries.filterTo(LinkedHashSet()) { key ->
                if (key == RemoteKey.INFO) infoCommand(commands) != null
                else KEY_COMMANDS[key]?.let { accepts(commands, it) } ?: true
            }
        }

    /**
     * Commande de la touche Info : `ToggleOsdMenu` si le client l'accepte, sinon `MoveUp`, qui
     * affiche la barre de lecture de Jellyfin Web (il ignore `ToggleOsdMenu`) ; `null` : aucune.
     */
    private fun infoCommand(commands: Set<String>): String? =
        listOf(INFO_COMMAND, INFO_FALLBACK).firstOrNull { accepts(commands, it) }

    override val uiCommands: Set<UiCommand>
        get() {
            val commands = knownCommands()
            // Plein écran non forcé : un navigateur refuse requestFullscreen() hors geste de
            // l'utilisateur (« API can only be initiated by a user gesture »).
            return UiCommand.entries.filterTo(LinkedHashSet()) { accepts(commands, UI_COMMANDS.getValue(it)) }
        }

    private fun requireCommand(command: String, action: UnsupportedAction = UnsupportedAction.ServerMethod(command)) {
        if (!accepts(knownCommands(), command)) throw UnsupportedActionException(action, device.kind)
    }

    /** Protège l'authentification et la sélection de session contre les appels concurrents. */
    private val mutex = Mutex()

    @Volatile private var userId: String? = device.extras[EXTRA_USER_ID]

    init {
        if (client.userId == null) client.userId = userId
    }

    @Volatile private var pinnedSessionId: String? = device.extras[EXTRA_SESSION_ID]

    /**
     * Machine de la session imposée : seule cible admise quand son identifiant de session change.
     * Ignorée sans [EXTRA_SESSION_ID] (le formulaire peut retirer l'une sans l'autre).
     */
    @Volatile private var pinnedDeviceId: String? =
        device.extras[EXTRA_SESSION_DEVICE_ID]?.takeIf { pinnedSessionId != null && it.isNotBlank() }

    /** Lues ensemble via une seule référence volatile. */
    private data class SessionRef(val id: String, val deviceId: String?)

    @Volatile private var sessionRef: SessionRef? = pinnedSessionId?.let { SessionRef(it, pinnedDeviceId) }

    private val sessionId: String? get() = sessionRef?.id

    /** « Jellyfin Server 10.10.3 – thor » (Emby ne publie pas `ProductName`). */
    override suspend fun serverDescription(): String = describe(device.kind, client.publicInfo())

    override suspend fun connect() {
        try {
            mutex.withLock { if (client.accessToken == null) authenticateLocked() }
        } catch (e: Exception) {
            // Réponse non JSON (redirection vers l'interface web) ou 404 : le serveur est
            // probablement publié sous un chemin de base (« URL de base » de Jellyfin/Emby).
            if (!looksLikeWrongPath(e) || !detectBasePath()) throw e
            mutex.withLock { if (client.accessToken == null) authenticateLocked() }
        }
        // Jeton enregistré révoqué : 401 traduit (renouvellement ou session expirée).
        val id = withAuth { session() }.id
        // Session imposée : ses commandes acceptées sont lues dès la connexion plutôt qu'au premier
        // sondage, pour ne pas tout annoncer en attendant.
        if (lastSession?.id != id) {
            withAuth { client.sessions(userId) }.firstOrNull { it.id == id }?.let(::remember)
        }
    }

    private fun looksLikeWrongPath(e: Exception): Boolean =
        device.extras[EXTRA_BASE_PATH].isNullOrEmpty() &&
            ((e is RemoteException && e.cause is kotlinx.serialization.SerializationException) ||
                (e is HttpStatusException && e.code == 404))

    /** `true` (client recalé) si un chemin de base usuel expose l'API. */
    private suspend fun detectBasePath(): Boolean {
        if (client.baseUrl == null) return false
        return when (val path = client.locateBasePath(BASE_PATH_CANDIDATES)) {
            "" -> false
            null -> throw RemoteException(RemoteError.SetupRequired(Setup.MEDIA_SERVER_BASE_PATH))
            else -> {
                detectedBasePath = path
                true
            }
        }
    }

    /**
     * Mot de passe saisi (extra transitoire, jamais persisté) ou vide s'il a permis la connexion.
     * `null` : aucun renouvellement possible.
     */
    @Volatile private var renewalPassword: String? = device.extras[EXTRA_PASSWORD]

    /**
     * Renouvellement refusé (ou impossible) : plus aucune authentification automatique ni
     * requête authentifiée, chaque appel lève [RemoteError.SessionExpired].
     */
    @Volatile private var authLost = false

    /** Sans mot de passe en mémoire, essaie le mot de passe vide (Jellyfin et Emby acceptent les comptes sans). */
    private suspend fun authenticateLocked() {
        val password = renewalPassword.orEmpty()
        authenticateWith(password)
        renewalPassword = password
        authLost = false
    }

    private suspend fun authenticateWith(password: String) {
        val user = device.extras[EXTRA_USERNAME]
            ?: throw RemoteException(RemoteError.SessionExpired)
        userId = try {
            client.authenticate(user, password).user.id
        } catch (e: HttpStatusException) {
            if (e.code != 401) throw e
            throw RemoteException(RemoteError.CredentialsRejected, e)
        }
    }

    private fun ensureAuthUsable() {
        if (authLost && client.accessToken == null) throw RemoteException(RemoteError.SessionExpired)
    }

    private suspend fun session(): SessionRef {
        sessionRef?.let { return it }
        return mutex.withLock {
            sessionRef ?: client.sessions(userId).let { all ->
                val pinnedDevice = pinnedDeviceId?.takeIf { pinnedSessionId != null }
                val chosen = if (pinnedDevice != null) {
                    all.firstOrNull { it.stableDeviceId == pinnedDevice && it.isControllable() }
                        ?: throw RemoteException(RemoteError.NoControllableClient)
                } else {
                    selectSession(all).let { id -> all.first { it.id == id } }
                }
                adoptLocked(chosen)
            }
        }
    }

    /** Sous [mutex] ; une session imposée suit sa machine. */
    private fun adoptLocked(session: SessionDto): SessionRef {
        val ref = SessionRef(session.id, session.stableDeviceId)
        sessionRef = ref
        lastSession = session
        if (pinnedSessionId != null) {
            pinnedSessionId = session.id
            ref.deviceId?.let { pinnedDeviceId = it }
        }
        return ref
    }

    private val SessionDto.stableDeviceId: String? get() = deviceId?.takeIf { it.isNotBlank() }

    /** Hors la nôtre, de préférence en cours de lecture. */
    internal fun selectSession(sessions: List<SessionDto>): String {
        val candidates = sessions.filter { it.supportsRemoteControl && (ownDeviceId == null || it.deviceId != ownDeviceId) }
        val target = candidates.firstOrNull { it.nowPlaying != null } ?: candidates.firstOrNull()
            ?: throw RemoteException(RemoteError.NoControllableClient)
        return target.id
    }

    /**
     * Session [stale] introuvable : la même machine sous un autre identifiant (cherchée dans
     * [known], sinon redemandée au serveur), ou `null`. Si un appel concurrent a déjà choisi une
     * session, elle est reprise, sauf si elle est sur une autre machine connue : la commande en
     * cours ne doit pas changer de machine (sans machine connue, rien ne permet d'en juger).
     * Sans machine retrouvée, la cible est oubliée ; une session imposée dont la machine est
     * connue reste imposée (la machine sera recherchée par la prochaine commande).
     */
    private suspend fun relocate(stale: SessionRef, known: List<SessionDto>? = null): SessionRef? = mutex.withLock {
        val current = sessionRef
        if (current != null && current.id != stale.id) {
            val otherMachine = stale.deviceId != null && current.deviceId != null && current.deviceId != stale.deviceId
            return@withLock current.takeUnless { otherMachine }
        }
        val found = stale.deviceId?.let { device ->
            (known ?: client.sessions(userId)).firstOrNull { it.stableDeviceId == device && it.isControllable() }
        }
        if (found != null) return@withLock adoptLocked(found)
        sessionRef = null
        lastSession = null
        if (pinnedSessionId == stale.id && pinnedDeviceId == null) pinnedSessionId = null
        null
    }

    /**
     * Seulement si [refused] est encore le jeton courant : des refus parallèles ne déclenchent qu'une
     * authentification. Une tentative par jeton ; identifiants refusés, l'authentification est perdue.
     * Une panne réseau n'est pas un refus : la tentative pourra être refaite.
     */
    private suspend fun renewToken(refused: String?) = mutex.withLock {
        if (client.accessToken != refused) return@withLock
        ensureAuthUsable()
        // Jeton enregistré sans mot de passe en mémoire : le mot de passe vide est tenté une fois, pour
        // qu'un compte sans mot de passe ne reste pas bloqué sur l'ancien jeton.
        val guessed = renewalPassword == null
        try {
            authenticateWith(renewalPassword.orEmpty())
            if (guessed) renewalPassword = ""
        } catch (e: Throwable) {
            if (client.accessToken == refused) client.accessToken = null
            val reason = (e as? RemoteException)?.reason
            if (reason == RemoteError.SessionExpired || reason == RemoteError.CredentialsRejected) {
                authLost = true
                // Mot de passe vide refusé : l'utilisateur n'a rien saisi de faux, sa session a expiré.
                if (guessed && reason == RemoteError.CredentialsRejected) throw RemoteException(RemoteError.SessionExpired, e)
            }
            throw e
        }
    }

    /** Second refus après un renouvellement réussi : jeton inutilisable, session expirée. */
    private fun expired(e: HttpStatusException): Nothing = throw RemoteException(RemoteError.SessionExpired, e)

    /**
     * Exécute [action] sur la session courante. Au plus une nouvelle authentification (401) et
     * une seule recherche de la même machine (404, voir [relocate]) : un second 401 ou un second
     * 404 est remonté tel quel, sans boucle.
     *
     * Un 404 n'est pris pour une session disparue que parce que [action] n'appelle que des routes
     * `/Sessions/{id}/…` (ou [withCurrent]). Tout autre appel fait dans [action] (bibliothèque,
     * fiche d'élément) doit intercepter lui-même son 404, qui concerne l'élément et non la session.
     */
    private suspend fun <T> withSession(action: suspend (String) -> T): T = withTarget { action(it.id) }

    private suspend fun <T> withTarget(action: suspend (SessionRef) -> T): T {
        var renewed = false
        var reselected = false
        while (true) {
            ensureAuthUsable()
            val token = client.accessToken
            val ref = try {
                session()
            } catch (e: HttpStatusException) {
                if (e.code != 401) throw e
                if (renewed) expired(e)
                renewed = true
                renewToken(token)
                continue
            }
            try {
                return action(ref)
            } catch (e: HttpStatusException) {
                when {
                    e.code == 401 && !renewed -> {
                        renewed = true
                        renewToken(token)
                    }
                    e.code == 401 -> expired(e)
                    e.code == 404 && !reselected -> {
                        reselected = true
                        relocate(ref) ?: throw RemoteException(RemoteError.NoControllableClient, e)
                    }
                    else -> throw e
                }
            }
        }
    }

    override suspend fun send(key: RemoteKey) {
        requireKey(key)
        if (resumeIdleQueue(key)) return
        withSession { id ->
            when (key) {
                RemoteKey.UP -> client.generalCommand(id, "MoveUp")
                RemoteKey.DOWN -> client.generalCommand(id, "MoveDown")
                RemoteKey.LEFT -> client.generalCommand(id, "MoveLeft")
                RemoteKey.RIGHT -> client.generalCommand(id, "MoveRight")
                RemoteKey.SELECT -> client.generalCommand(id, "Select")
                RemoteKey.BACK -> client.generalCommand(id, "Back")
                RemoteKey.HOME -> client.generalCommand(id, "GoHome")
                RemoteKey.MENU -> client.generalCommand(id, "ToggleContextMenu")
                RemoteKey.INFO -> client.generalCommand(id, infoCommand(knownCommands()) ?: INFO_COMMAND)
                RemoteKey.VOLUME_UP -> client.generalCommand(id, "VolumeUp")
                RemoteKey.VOLUME_DOWN -> client.generalCommand(id, "VolumeDown")
                RemoteKey.MUTE -> client.generalCommand(id, "ToggleMute")
                RemoteKey.PLAY_PAUSE -> client.playstate(id, "PlayPause")
                RemoteKey.STOP -> client.playstate(id, "Stop")
                RemoteKey.NEXT -> client.playstate(id, "NextTrack")
                RemoteKey.PREVIOUS -> client.playstate(id, "PreviousTrack")
                RemoteKey.REWIND -> client.playstate(id, "Rewind")
                RemoteKey.FAST_FORWARD -> client.playstate(id, "FastForward")
            }
        }
    }

    /** Session et instant du dernier lancement demandé. */
    @Volatile private var lastLaunch: Pair<String, TimeMark>? = null

    private fun launched(session: String) {
        lastLaunch = session to timeSource.markNow()
    }

    /** Le serveur publie encore l'arrêt et l'ancienne file tant que le client n'a pas démarré le média demandé. */
    private fun isStarting(session: String): Boolean =
        lastLaunch?.let { (id, at) -> id == session && at.elapsedNow() < LAUNCH_GRACE } == true

    /**
     * Lecteur arrêté mais file conservée : le client ignore alors `PlayPause`/`NextTrack`/`PreviousTrack`,
     * la file est relancée (`PlayNow` + `startIndex`). `true` si la commande a été traitée ainsi.
     */
    private suspend fun resumeIdleQueue(key: RemoteKey): Boolean {
        val offset = when (key) {
            RemoteKey.PLAY_PAUSE -> 0
            RemoteKey.NEXT -> 1
            RemoteKey.PREVIOUS -> -1
            else -> return false
        }
        val s = lastSession?.takeIf { it.id == sessionId && it.nowPlaying == null && !isStarting(it.id) } ?: return false
        val queue = s.nowPlayingQueue.orEmpty().filter { it.id.isNotBlank() }
        val current = s.playlistItemId?.let { pid -> queue.indexOfFirst { it.playlistItemId == pid } }?.takeIf { it >= 0 }
            ?: return false
        val index = (current + offset).coerceIn(0, queue.lastIndex)
        // Après le dernier élément, « suivant » ne relance pas la fin de la file.
        if (offset > 0 && current == queue.lastIndex) return false
        val (ids, start) = queueWindow(queue.map { it.id }, index)
        withSession {
            client.play(it, "PlayNow", ids, startIndex = start)
            launched(it)
        }
        return true
    }

    override suspend fun setVolume(percent: Int) {
        requireCommand("SetVolume", UnsupportedAction.Volume)
        withSession { client.generalCommand(it, "SetVolume", mapOf("Volume" to percent.coerceIn(0, 100).toString())) }
    }

    override suspend fun seekTo(positionMs: Long) {
        withSession { client.playstate(it, "Seek", seekPositionTicks = positionMs.coerceAtLeast(0) * TICKS_PER_MS) }
    }

    override suspend fun sendText(text: String) {
        withSession { client.generalCommand(it, "SendString", mapOf("String" to text)) }
    }

    override fun playbackState(): Flow<PlaybackState> = flow {
        while (true) {
            val s = withTarget { ref ->
                val all = client.sessions(userId)
                (all.firstOrNull { it.id == ref.id } ?: relocate(ref, all)?.let { r -> all.firstOrNull { it.id == r.id } })
                    ?.also(::remember)
            }
            val episode = s?.nowPlaying?.takeIf { it.isEpisode }
            emit(
                PlaybackState(
                    title = s?.nowPlaying?.name,
                    seriesTitle = episode?.seriesName?.takeIf { it.isNotBlank() },
                    season = episode?.parentIndexNumber,
                    episode = episode?.indexNumber,
                    artist = s?.nowPlaying?.takeIf { it.isAudio }
                        ?.let { it.artists?.firstOrNull() ?: it.albumArtist }?.takeIf { it.isNotBlank() },
                    album = s?.nowPlaying?.takeIf { it.isAudio }?.album?.takeIf { it.isNotBlank() },
                    artworkKey = s?.nowPlaying?.artworkKey,
                    backdropKey = s?.nowPlaying?.let { resolveBackdrop(it) },
                    isPlaying = s?.nowPlaying != null && s.playState?.isPaused == false,
                    positionMs = (s?.playState?.positionTicks ?: 0) / TICKS_PER_MS,
                    durationMs = (s?.nowPlaying?.runTimeTicks ?: 0) / TICKS_PER_MS,
                    volumePercent = s?.playState?.volumeLevel,
                    muted = s?.playState?.isMuted ?: false,
                ),
            )
            delay(pollDelayMs(s?.nowPlayingQueue.orEmpty().size))
        }
    }

    /** Une longue file alourdit chaque réponse (voir [MediaServerClient.sessions]) : relevés plus espacés. */
    internal fun pollDelayMs(queueSize: Int): Long =
        pollIntervalMs * (1 + queueSize / LONG_QUEUE).coerceAtMost(MAX_POLL_SLOWDOWN)

    /** Identifiant → clé, interrogé une fois par élément. */
    private var backdropCache: Pair<String, String?>? = null

    /**
     * La session ne publie pas toujours les étiquettes de fanart (lecture lancée ailleurs, transfert) :
     * fiche de l'élément puis de la série, une seule fois par élément.
     */
    private suspend fun resolveBackdrop(playing: NowPlayingDto): String? {
        val id = playing.id?.takeIf { it.isNotBlank() } ?: return playing.backdropKey
        if (!playing.backdropImageTags.isNullOrEmpty()) return playing.backdropKey
        backdropCache?.takeIf { it.first == id }?.let { return it.second }
        val key = try {
            lookupBackdrop(id, playing.seriesId?.takeIf { playing.isEpisode && it.isNotBlank() })
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpStatusException) {
            // Fiche absente ou interdite à ce compte : inutile de la redemander à chaque relevé.
            if (e.code != 403 && e.code != 404) return playing.backdropKey
            playing.backdropKey
        } catch (_: Exception) {
            // Fiche illisible : estimation d'après la session, sans mémoriser (nouvel essai au tour suivant).
            return playing.backdropKey
        }
        backdropCache = id to key
        return key
    }

    private suspend fun lookupBackdrop(itemId: String, seriesId: String?): String? {
        val uid = requireUserId()
        val item = withAuth { client.item(uid, itemId) }
        item.backdropImageTags?.firstOrNull()?.let { return "$itemId/Backdrop/$it" }
        val parent = item.parentBackdropItemId?.takeIf { it.isNotBlank() }
        val parentTag = item.parentBackdropImageTags?.firstOrNull()
        if (parent != null && parentTag != null) return "$parent/Backdrop/$parentTag"
        val series = seriesId ?: item.seriesId?.takeIf { it.isNotBlank() } ?: return null
        return withAuth { client.item(uid, series) }.backdropImageTags?.firstOrNull()?.let { "$series/Backdrop/$it" }
    }

    private fun remember(session: SessionDto) {
        val ref = sessionRef?.takeIf { it.id == session.id } ?: return
        lastSession = session
        // Session imposée enregistrée sans sa machine : apprise ici pour pouvoir la retrouver.
        val device = session.stableDeviceId
        if (ref.deviceId == null && device != null) {
            sessionRef = ref.copy(deviceId = device)
            if (pinnedSessionId == session.id) pinnedDeviceId = device
        }
    }

    /** Au plus une nouvelle authentification (401). */
    private suspend fun <T> withAuth(action: suspend () -> T): T {
        ensureAuthUsable()
        val token = client.accessToken
        return try {
            action()
        } catch (e: HttpStatusException) {
            if (e.code != 401) throw e
            renewToken(token)
            try {
                action()
            } catch (again: HttpStatusException) {
                if (again.code == 401) expired(again) else throw again
            }
        }
    }

    /** Une session disparue est resélectionnée. */
    private suspend fun <T> withCurrent(action: suspend (SessionDto) -> T): T = withSession { id ->
        val current = client.sessions(userId).firstOrNull { it.id == id }
            ?: throw HttpStatusException(404) // session disparue : withSession cherche la même machine
        remember(current)
        action(current)
    }

    private fun requireUserId(): String =
        userId ?: throw RemoteException(RemoteError.SessionExpired)

    /** Ni jeton ni extras (qui portent jeton et mot de passe) : sans risque dans un journal. */
    override fun toString() = "MediaServerController(device=${device.id}, kind=${device.kind}, session=$sessionId)"

    override val currentTargetId: String? get() = sessionId

    override suspend fun targets(): List<PlaybackTarget> {
        val sessions = withAuth { client.sessions(userId) }
        sessions.firstOrNull { it.id == sessionId }?.let(::remember)
        return sessions.filter { it.isControllable() }.map { s ->
            val name = listOf(s.client, s.deviceName).filter { it.isNotBlank() }.joinToString(" – ").ifEmpty { s.id }
            PlaybackTarget(s.id, name, s.userName?.takeIf { it.isNotBlank() })
        }
    }

    /** Remplace la sélection automatique ; enregistrée via [EXTRA_SESSION_ID]. */
    override suspend fun selectTarget(id: String) {
        val target = withAuth { client.sessions(userId) }.firstOrNull { it.id == id && it.isControllable() }
            ?: throw RemoteException(RemoteError.NoControllableClient)
        mutex.withLock {
            pinnedSessionId = id
            pinnedDeviceId = target.stableDeviceId
            sessionRef = SessionRef(id, target.stableDeviceId)
            lastSession = target
        }
    }

    private fun SessionDto.isControllable() = supportsRemoteControl && (ownDeviceId == null || deviceId != ownDeviceId)

    /** Repli sur l'API de bibliothèque si la session ne les publie pas. */
    private suspend fun itemDetails(session: SessionDto): ItemDto? {
        val itemId = session.nowPlaying?.id ?: return null
        val uid = userId ?: return null
        itemDetailsCache?.let { (cachedId, item) -> if (cachedId == itemId) return item }
        val item = try {
            client.item(uid, itemId)
        } catch (e: HttpStatusException) {
            // Un 404 ici concerne l'élément, pas la session : il ne doit pas la faire oublier.
            if (e.code == 401) throw e
            return null
        }
        itemDetailsCache = itemId to item
        return item
    }

    private suspend fun streams(session: SessionDto): List<MediaStreamDto> {
        session.nowPlaying?.mediaStreams?.takeIf { it.isNotEmpty() }?.let { return it }
        val item = itemDetails(session) ?: return emptyList()
        val sources = item.mediaSources.orEmpty()
        val source = sources.firstOrNull { it.id != null && it.id == session.playState?.mediaSourceId } ?: sources.firstOrNull()
        return source?.mediaStreams?.takeIf { it.isNotEmpty() } ?: item.mediaStreams.orEmpty()
    }

    private suspend fun chapters(session: SessionDto): List<ChapterDto> {
        session.nowPlaying?.chapters?.takeIf { it.isNotEmpty() }?.let { return it }
        return itemDetails(session)?.chapters.orEmpty()
    }

    private suspend fun details(session: SessionDto): MediaDetails {
        if (session.nowPlaying == null) return MediaDetails(speed = 0)
        val state = session.playState
        val streams = streams(session)
        return MediaDetails(
            audioTracks = streams.filter { it.type.equals("Audio", true) }.map { it.toTrack() },
            currentAudio = state?.audioStreamIndex,
            subtitles = streams.filter { it.type.equals("Subtitle", true) }.map { it.toTrack() },
            currentSubtitle = state?.subtitleStreamIndex?.takeIf { it >= 0 },
            repeat = repeatMode(state?.repeatMode),
            shuffle = state?.playbackOrder?.let { it.equals("Shuffle", true) }
                ?: state?.shuffleMode?.let { it.equals("Shuffle", true) },
            speed = if (state?.isPaused == true) 0 else 1,
            chapterCount = chapters(session).size,
            chapters = chapters(session)
                .map { Chapter(it.startPositionTicks / 10_000, it.name?.trim()?.takeIf(String::isNotEmpty)) }
                .sortedBy { it.startMs },
        )
    }

    override suspend fun mediaDetails(): MediaDetails = withCurrent { details(it) }

    override suspend fun setAudioTrack(id: Int) {
        requireCommand("SetAudioStreamIndex")
        withSession { client.generalCommand(it, "SetAudioStreamIndex", mapOf("Index" to id.toString())) }
    }

    /** `null` désactive les sous-titres (index -1). */
    override suspend fun setSubtitle(id: Int?) {
        requireCommand("SetSubtitleStreamIndex")
        withSession { client.generalCommand(it, "SetSubtitleStreamIndex", mapOf("Index" to (id ?: -1).toString())) }
    }

    /** Sous-titres suivants : désactivés → premier → … → dernier → désactivés. */
    override suspend fun nextSubtitle() {
        val d = mediaDetails()
        if (d.subtitles.isEmpty()) throw UnsupportedActionException(UnsupportedAction.NoSubtitles, device.kind)
        setSubtitle(nextOf(d.subtitles, d.currentSubtitle, wrapToNull = true))
    }

    override suspend fun nextAudioTrack() {
        val d = mediaDetails()
        if (d.audioTracks.isEmpty()) throw UnsupportedActionException(UnsupportedAction.NoAudioTracks, device.kind)
        setAudioTrack(nextOf(d.audioTracks, d.currentAudio, wrapToNull = false)!!)
    }

    override suspend fun seekBy(deltaMs: Long) {
        withCurrent { s ->
            val state = s.playState
            if (s.nowPlaying == null || state == null) throw RemoteException(RemoteError.NothingPlaying)
            val runtime = s.nowPlaying.runTimeTicks
            val target = (state.positionTicks + deltaMs * TICKS_PER_MS)
                .coerceAtLeast(0)
                .let { if (runtime > 0) it.coerceAtMost(runtime) else it }
            client.playstate(s.id, "Seek", seekPositionTicks = target)
        }
    }

    override suspend fun setRepeat(mode: RepeatMode) {
        requireCommand("SetRepeatMode", UnsupportedAction.PlayMode)
        val value = when (mode) {
            RepeatMode.OFF -> "RepeatNone"
            RepeatMode.ONE -> "RepeatOne"
            RepeatMode.ALL -> "RepeatAll"
        }
        withSession { client.generalCommand(it, "SetRepeatMode", mapOf("RepeatMode" to value)) }
    }

    override suspend fun setShuffle(enabled: Boolean) {
        requireCommand("SetShuffleQueue", UnsupportedAction.PlayMode)
        withSession {
            client.generalCommand(it, "SetShuffleQueue", mapOf("ShuffleMode" to if (enabled) "Shuffle" else "Sorted"))
        }
    }

    override suspend fun nextChapter() = seekChapter(next = true)

    override suspend fun previousChapter() = seekChapter(next = false)

    /**
     * Saut au chapitre suivant (sans effet après le dernier) ou précédent ; dans les
     * [CHAPTER_GRACE_MS] premières millisecondes d'un chapitre, « précédent » remonte d'un cran.
     */
    private suspend fun seekChapter(next: Boolean) {
        withCurrent { s ->
            val starts = chapters(s).map { it.startPositionTicks }.sorted()
            if (starts.isEmpty()) throw UnsupportedActionException(UnsupportedAction.NoChapters, device.kind)
            val position = s.playState?.positionTicks ?: 0
            val target = if (next) {
                starts.firstOrNull { it > position } ?: return@withCurrent
            } else {
                starts.lastOrNull { it <= position - CHAPTER_GRACE_MS * TICKS_PER_MS } ?: 0
            }
            client.playstate(s.id, "Seek", seekPositionTicks = target)
        }
    }

    override suspend fun uiCommand(command: UiCommand) {
        if (command !in uiCommands) {
            throw UnsupportedActionException(UnsupportedAction.Command(command), device.kind)
        }
        withSession { client.generalCommand(it, UI_COMMANDS.getValue(command)) }
    }

    override suspend fun showMessage(title: String, text: String) {
        requireCommand("DisplayMessage")
        withSession { client.sendMessage(it, title, text, MESSAGE_TIMEOUT_MS) }
    }

    override suspend fun scanLibrary() {
        try {
            withAuth { client.refreshLibrary() }
        } catch (e: HttpStatusException) {
            if (e.code != 401 && e.code != 403) throw e
            throw RemoteException(RemoteError.AdminRequired, e)
        }
    }

    override suspend fun cleanLibrary() {
        // Jellyfin/Emby retirent les éléments disparus lors de l'analyse.
        throw UnsupportedActionException(UnsupportedAction.CleanLibrary, device.kind)
    }

    override suspend fun sections(): List<MediaSection> {
        val uid = requireUserId()
        return withAuth { client.userViews(uid) }.filter { it.id.isNotBlank() }.map { MediaSection(it.id, it.name) }
    }

    /**
     * Contenu de [parentId]. Une saison déjà rencontrée (série en cours, parcours d'une série,
     * recherche) est listée par `GET /Shows/{seriesId}/Episodes?seasonId=…`, dans l'ordre des
     * épisodes ; tout autre dossier par la route générique ([contentsOf]).
     */
    override suspend fun browse(parentId: String, offset: Int, limit: Int): List<MediaEntry> {
        val uid = requireUserId()
        val paging = mapOf(
            "StartIndex" to offset.coerceAtLeast(0).toString(),
            "Limit" to limit.coerceIn(1, MAX_PAGE).toString(),
        )
        seasonSeries[parentId]?.let { seriesId ->
            val episodes = try {
                withAuth { client.episodes(uid, seriesId, parentId, paging + ITEM_FIELDS) }.items
            } catch (e: HttpStatusException) {
                // Saison disparue ou route absente : repli sur le parcours générique.
                if (e.code != 404 && e.code != 400) throw e
                null
            }
            if (episodes != null) {
                val sorted = episodes.filter { it.id.isNotBlank() }
                    .sortedWith(
                        compareBy<ItemDto, Int?>(nullsLast()) { it.parentIndexNumber }
                            .thenBy(nullsLast<Int>()) { it.indexNumber },
                    )
                return learn(sorted).map { it.toEntry(withSeriesName = false) }
            }
        }
        val query = contentsOf(parentId) + paging + ITEM_FIELDS
        return learn(withAuth { client.items(uid, query) }.items).map { it.toEntry() }
    }

    private fun contentsOf(parentId: String): Map<String, String> {
        val byName = mapOf("SortBy" to "SortName", "SortOrder" to "Ascending")
        return when (specialContainers[parentId]) {
            // Un artiste issu des étiquettes n'est le dossier parent d'aucun album.
            "MusicArtist" -> mapOf("ArtistIds" to parentId, "Recursive" to "true", "IncludeItemTypes" to "MusicAlbum") + byName
            // Le serveur applique l'ordre de la liste ou celui choisi pour la collection.
            "Playlist", "BoxSet" -> mapOf("ParentId" to parentId)
            else -> mapOf("ParentId" to parentId) + byName
        }
    }

    /** Type des éléments rencontrés que [contentsOf] ne parcourt pas comme un dossier. */
    private val specialContainers = ConcurrentHashMap<String, String>()

    private val seasonSeries = ConcurrentHashMap<String, String>()

    /** Retient type de média (pour [play]), rattachement des saisons et [specialContainers] ; ignore les éléments sans id. */
    private fun learn(items: List<ItemDto>): List<ItemDto> {
        val valid = items.filter { it.id.isNotBlank() }
        if (knownMediaTypes.size > MAX_KNOWN_TYPES) knownMediaTypes.clear()
        if (seasonSeries.size > MAX_KNOWN_TYPES) seasonSeries.clear()
        if (specialContainers.size > MAX_KNOWN_TYPES) specialContainers.clear()
        valid.forEach { item ->
            // « Unknown » : annoncé pour les dossiers (série, album…), que le serveur sait développer.
            item.mediaType?.takeIf { it.isNotBlank() && !it.equals("Unknown", true) }?.let { knownMediaTypes[item.id] = it }
            item.type?.takeIf { it in SPECIAL_CONTAINER_TYPES }?.let { specialContainers[item.id] = it }
            val series = item.seriesId?.takeIf { it.isNotBlank() }
            if (series != null && item.type == "Season") seasonSeries[item.id] = series
            val season = item.seasonId?.takeIf { it.isNotBlank() }
            if (series != null && season != null && item.type == "Episode") seasonSeries[season] = series
        }
        return valid
    }

    /** Sans `SeriesId` dans la session (anciens serveurs), il est lu sur la fiche de l'épisode. */
    override suspend fun currentSeries(): SeriesContext? {
        val playing = withCurrent { it.nowPlaying }?.takeIf { it.isEpisode } ?: return null
        val uid = requireUserId()
        var seriesId = playing.seriesId?.takeIf { it.isNotBlank() }
        var seasonId = playing.seasonId?.takeIf { it.isNotBlank() }
        var seriesName = playing.seriesName?.takeIf { it.isNotBlank() }
        if (seriesId == null) {
            val id = playing.id?.takeIf { it.isNotBlank() } ?: return null
            val item = try {
                withAuth { client.item(uid, id) }
            } catch (e: HttpStatusException) {
                if (e.code == 404) return null
                throw e
            }
            seriesId = item.seriesId?.takeIf { it.isNotBlank() } ?: return null
            seasonId = seasonId ?: item.seasonId?.takeIf { it.isNotBlank() }
            seriesName = seriesName ?: item.seriesName?.takeIf { it.isNotBlank() }
        }
        val seasons = learn(withAuth { client.seasons(uid, seriesId, ITEM_FIELDS) }.items)
        seasons.forEach { seasonSeries[it.id] = seriesId }
        seasonId?.let { seasonSeries[it] = seriesId }
        return SeriesContext(
            seriesId = seriesId,
            title = seriesName ?: playing.name.ifBlank { seriesId },
            seasons = seasons.map { it.toEntry() },
            currentSeasonId = seasonId,
            currentEpisodeId = playing.id?.takeIf { it.isNotBlank() },
        )
    }

    override val searchKinds: Set<MediaKind> = SEARCH_TYPES.keys

    /**
     * Recherche native : `GET /Items?searchTerm=…&Recursive=true&IncludeItemTypes=…` (Emby :
     * `/Users/{id}/Items`), dans l'ordre de pertinence du serveur (aucun `SortBy`). Préférée à
     * `/Search/Hints`, dont les résultats n'ont ni `UserData` ni le même schéma que le parcours.
     * Les artistes passent par `GET /Artists?searchTerm=…` et sont placés en tête.
     */
    override suspend fun search(query: String, kinds: Set<MediaKind>, limit: Int): List<MediaEntry> {
        val term = query.trim()
        if (term.isEmpty()) return emptyList()
        val uid = requireUserId()
        val wanted = kinds.filter { it in SEARCH_TYPES }.ifEmpty { SEARCH_TYPES.keys }.toSet()
        val max = limit.coerceIn(1, MAX_PAGE)
        val base = mapOf("searchTerm" to term, "Limit" to max.toString()) + ITEM_FIELDS
        val artists = if (MediaKind.ARTIST in wanted) withAuth { client.artists(uid, base) }.items else emptyList()
        val types = (wanted - MediaKind.ARTIST).map { SEARCH_TYPES.getValue(it) }
        val items = if (types.isEmpty()) {
            emptyList()
        } else {
            val q = base + mapOf("Recursive" to "true", "IncludeItemTypes" to types.joinToString(","))
            withAuth { client.items(uid, q) }.items
        }
        return learn(artists + items).distinctBy { it.id }.take(max).map { it.toEntry() }
    }

    /**
     * Clé `<itemId>/<type>[/<tag>]` ; même hôte et authentification que l'API, au plus [MAX_IMAGE_BYTES].
     * Clé invalide ou 404 : `null`.
     */
    override suspend fun image(imageKey: String, maxWidth: Int): ByteArray? {
        val (itemId, type, tag) = parseImageKey(imageKey) ?: return null
        return withAuth {
            client.image(itemId, type, tag, maxWidth.coerceIn(MIN_IMAGE_WIDTH, MAX_IMAGE_WIDTH), IMAGE_QUALITY, MAX_IMAGE_BYTES)
        }
    }

    override suspend fun play(entryId: String) {
        requirePlayable(entryId)
        withSession {
            client.play(it, "PlayNow", listOf(entryId))
            launched(it)
        }
    }

    override suspend fun enqueue(entryId: String, next: Boolean) {
        requirePlayable(entryId)
        withSession {
            client.play(it, if (next) "PlayNext" else "PlayLast", listOf(entryId))
            launched(it)
        }
    }

    /** Refuse un média dont le type est connu et absent des `PlayableMediaTypes` de la session. */
    private fun requirePlayable(entryId: String) {
        val playable = lastSession?.mediaTypes.orEmpty()
        val type = knownMediaTypes[entryId] ?: return
        if (playable.isNotEmpty() && playable.none { it.equals(type, true) }) {
            throw UnsupportedActionException(UnsupportedAction.MediaType(type), device.kind)
        }
    }

    override suspend fun queue(): List<MediaEntry> = withCurrent { s ->
        val queue = s.nowPlayingQueue.orEmpty().filter { it.id.isNotBlank() }
        if (queue.isEmpty()) return@withCurrent emptyList()
        val uid = userId
        val titles = if (uid == null) {
            emptyMap()
        } else {
            try {
                queue.map { it.id }.distinct().chunked(IDS_PER_REQUEST)
                    .flatMap { ids -> learn(client.items(uid, mapOf("Ids" to ids.joinToString(",")) + ITEM_FIELDS).items) }
                    .associateBy { it.id }
            } catch (e: HttpStatusException) {
                // 404 de la route de bibliothèque : il concerne les éléments, pas la session (qui
                // ne doit pas être oubliée) ; la file est alors présentée sans titres.
                if (e.code != 404) throw e
                emptyMap()
            }
        }
        queue.map { q -> titles[q.id]?.toEntry() ?: MediaEntry(q.id, q.id) }
    }

    override suspend fun queuePosition(): Int? = withCurrent { s ->
        val queue = s.nowPlayingQueue.orEmpty()
        s.playlistItemId?.let { pid -> queue.indexOfFirst { it.playlistItemId == pid } }?.takeIf { it >= 0 }
            ?: s.nowPlaying?.id?.let { id -> queue.indexOfFirst { it.id == id } }?.takeIf { it >= 0 }
    }

    /** `PlayNow` + `startIndex` ; une très longue file est réduite aux éléments voisins ([queueWindow]). */
    override suspend fun playQueueItem(index: Int) {
        withCurrent { s ->
            val ids = s.nowPlayingQueue.orEmpty().map { it.id }.filter { it.isNotBlank() }
            if (index !in ids.indices) throw RemoteException(RemoteError.ItemNotFound)
            val (window, start) = queueWindow(ids, index)
            client.play(s.id, "PlayNow", window, startIndex = start)
            launched(s.id)
        }
    }

    override suspend fun removeQueueItem(index: Int) {
        throw UnsupportedActionException(UnsupportedAction.EditQueue, device.kind)
    }

    override suspend fun clearQueue() {
        throw UnsupportedActionException(UnsupportedAction.EditQueue, device.kind)
    }

    companion object {
        /** Identifiant d'appareil des conversions lancées pour un transfert de lecture. */
        internal const val TRANSFER_DEVICE_ID = "kodifin-transfert"

        const val EXTRA_USERNAME = "username"
        const val EXTRA_PASSWORD = "password"
        const val EXTRA_USER_ID = "userId"
        const val EXTRA_SESSION_ID = "sessionId"
        const val EXTRA_SESSION_DEVICE_ID = "sessionDeviceId"
        const val EXTRA_TOKEN = "token"

        /** « URL de base » du serveur, ex. `/jellyfin`. */
        const val EXTRA_BASE_PATH = "base_path"

        const val MESSAGE_TIMEOUT_MS = 5_000L

        /** Dans un chapitre depuis moins longtemps, « chapitre précédent » remonte d'un cran. */
        const val CHAPTER_GRACE_MS = 3_000L

        private const val MAX_PAGE = 500

        /** Les identifiants passent dans l'URL, dont la ligne est limitée à 8 Kio par défaut côté serveur. */
        private const val IDS_PER_REQUEST = 100
        internal const val MAX_PLAY_IDS = 200
        private const val PLAY_IDS_BEFORE = 20

        /** Délai laissé au client pour démarrer le média demandé (chargement, conversion). */
        internal val LAUNCH_GRACE = 30.seconds

        private const val LONG_QUEUE = 200
        private const val MAX_POLL_SLOWDOWN = 4

        private const val MAX_KNOWN_TYPES = 2_000

        private val SPECIAL_CONTAINER_TYPES = setOf("MusicArtist", "Playlist", "BoxSet")

        internal const val INFO_COMMAND = "ToggleOsdMenu"

        /** Repli de la touche Info : flèche haut, qui affiche la barre de lecture de Jellyfin Web. */
        internal const val INFO_FALLBACK = "MoveUp"

        /** Touches envoyées comme commandes générales (filtrables par `SupportedCommands`). */
        internal val KEY_COMMANDS = mapOf(
            RemoteKey.UP to "MoveUp",
            RemoteKey.DOWN to "MoveDown",
            RemoteKey.LEFT to "MoveLeft",
            RemoteKey.RIGHT to "MoveRight",
            RemoteKey.SELECT to "Select",
            RemoteKey.BACK to "Back",
            RemoteKey.HOME to "GoHome",
            RemoteKey.MENU to "ToggleContextMenu",
            RemoteKey.INFO to INFO_COMMAND,
            RemoteKey.VOLUME_UP to "VolumeUp",
            RemoteKey.VOLUME_DOWN to "VolumeDown",
            RemoteKey.MUTE to "ToggleMute",
        )

        /** Commande générale (`GeneralCommandType`) de chaque commande d'interface. */
        internal val UI_COMMANDS = mapOf(
            UiCommand.OSD to "ToggleOsdMenu",
            UiCommand.CONTEXT_MENU to "ToggleContextMenu",
            UiCommand.CODEC_INFO to "ToggleStats",
            UiCommand.FULLSCREEN to "ToggleFullscreen",
            UiCommand.HOME_SCREEN to "GoHome",
            UiCommand.SETTINGS to "GoToSettings",
            UiCommand.SEARCH to "GoToSearch",
            UiCommand.PAGE_UP to "PageUp",
            UiCommand.PAGE_DOWN to "PageDown",
            UiCommand.CHANNEL_UP to "ChannelUp",
            UiCommand.CHANNEL_DOWN to "ChannelDown",
            UiCommand.GUIDE to "Guide",
        )

        /** Types toujours navigables, même si `IsFolder` est absent. */
        private val BROWSABLE_TYPES = setOf(
            "Series", "Season", "MusicAlbum", "MusicArtist", "BoxSet", "Folder", "CollectionFolder",
            "UserView", "Playlist", "PhotoAlbum",
        )

        /** Au plus [MAX_PLAY_IDS] éléments autour de [index], avec la position de celui-ci dans la fenêtre. */
        internal fun queueWindow(ids: List<String>, index: Int): Pair<List<String>, Int> {
            if (ids.size <= MAX_PLAY_IDS) return ids to index
            val from = (index - PLAY_IDS_BEFORE).coerceIn(0, ids.size - MAX_PLAY_IDS)
            return ids.subList(from, from + MAX_PLAY_IDS) to index - from
        }

        internal fun repeatMode(raw: String?): RepeatMode? = when (raw) {
            "RepeatNone" -> RepeatMode.OFF
            "RepeatOne" -> RepeatMode.ONE
            "RepeatAll" -> RepeatMode.ALL
            else -> null
        }

        /**
         * Piste suivant [current] dans [tracks] ; après la dernière : `null` si [wrapToNull]
         * (désactivation), sinon la première. Sans piste courante : la première.
         */
        internal fun nextOf(tracks: List<MediaTrack>, current: Int?, wrapToNull: Boolean): Int? {
            val position = tracks.indexOfFirst { it.id == current }
            return when {
                position < 0 -> tracks.firstOrNull()?.id
                position + 1 < tracks.size -> tracks[position + 1].id
                wrapToNull -> null
                else -> tracks.first().id
            }
        }

        internal fun MediaStreamDto.toTrack() = MediaTrack(
            id = index,
            label = displayTitle?.takeIf { it.isNotBlank() } ?: title?.takeIf { it.isNotBlank() }
                ?: language?.takeIf { it.isNotBlank() }.orEmpty(), // vide : l'interface numérote la piste
            language = language?.takeIf { it.isNotBlank() },
        )

        /** Sous-titre d'un épisode : la série ([withSeriesName]) ; code et durée sont formatés par l'interface. */
        internal fun ItemDto.toEntry(withSeriesName: Boolean = true): MediaEntry {
            val isEpisode = type == "Episode"
            val subtitle = if (isEpisode) {
                seriesName?.takeIf { withSeriesName }
            } else {
                productionYear?.toString()
            }?.takeIf { it.isNotBlank() }
            return MediaEntry(
                id = id,
                title = name.ifBlank { id },
                subtitle = subtitle,
                browsable = isFolder || type in BROWSABLE_TYPES,
                kind = mediaKind(type),
                imageKey = imageKey(),
                year = productionYear?.takeIf { it > 0 },
                season = if (isEpisode) parentIndexNumber else null,
                episode = if (isEpisode) indexNumber else null,
                watched = userData?.played,
                overview = overview?.trim()?.takeIf { it.isNotEmpty() },
                durationMs = if (isEpisode) runTimeTicks?.takeIf { it > 0 }?.div(TICKS_PER_MS) else null,
            )
        }

        internal fun ItemDto.toInfo(): MediaItemInfo {
            val isEpisode = type == "Episode"
            fun people(vararg types: String) = people.orEmpty()
                .filter { p -> types.any { it.equals(p.type, ignoreCase = true) } && p.name.isNotBlank() }
            val streams = mediaStreams ?: mediaSources?.firstOrNull()?.mediaStreams
            val video = streams?.firstOrNull { it.type == "Video" }?.displayTitle
            val audio = streams?.filter { it.type == "Audio" }?.let { a -> a.firstOrNull { it.isDefault == true } ?: a.firstOrNull() }?.displayTitle
            return MediaItemInfo(
                id = id,
                title = name.ifBlank { id },
                overview = overview?.trim()?.takeIf { it.isNotEmpty() },
                seriesTitle = seriesName?.takeIf { isEpisode && it.isNotBlank() },
                season = if (isEpisode) parentIndexNumber else null,
                episode = if (isEpisode) indexNumber else null,
                airDate = premiereDate?.take(10)?.takeIf { it.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) },
                year = productionYear?.takeIf { it > 0 },
                runtimeMs = runTimeTicks?.takeIf { it > 0 }?.div(TICKS_PER_MS),
                rating = communityRating?.takeIf { it > 0 },
                officialRating = officialRating?.takeIf { it.isNotBlank() },
                genres = genres.orEmpty().filter { it.isNotBlank() },
                studios = studios.orEmpty().map { it.name }.filter { it.isNotBlank() },
                directors = people("Director").map { it.name },
                writers = people("Writer").map { it.name },
                cast = people("Actor", "GuestStar").map { p -> p.role?.takeIf { it.isNotBlank() }?.let { "${p.name} ($it)" } ?: p.name },
                video = video?.takeIf { it.isNotBlank() },
                audio = audio?.takeIf { it.isNotBlank() },
                imageKey = imageKey(),
            )
        }

        /** Selon `Type` (`BaseItemKind`). */
        internal fun mediaKind(type: String?): MediaKind? = when (type) {
            null, "" -> null
            "Movie" -> MediaKind.MOVIE
            "Series" -> MediaKind.SERIES
            "Season" -> MediaKind.SEASON
            "Episode" -> MediaKind.EPISODE
            "MusicArtist" -> MediaKind.ARTIST
            "MusicAlbum" -> MediaKind.ALBUM
            "Audio" -> MediaKind.SONG
            "TvChannel", "LiveTvChannel" -> MediaKind.CHANNEL
            "Folder", "CollectionFolder", "UserView", "BoxSet", "Playlist", "PhotoAlbum", "AggregateFolder",
            "ManualPlaylistsFolder", "PlaylistsFolder", "UserRootFolder", "Channel", "ChannelFolderItem",
            -> MediaKind.FOLDER
            else -> MediaKind.OTHER
        }

        /**
         * Clé d'image `<itemId>/<type>/<tag>` : image `Primary` de l'élément, sinon `Thumb`,
         * sinon premier `Backdrop` ; à défaut, pour un épisode ou une saison, l'affiche de la
         * série (`<seriesId>/Primary/<SeriesPrimaryImageTag>`, ou `<seriesId>/Primary` sans
         * étiquette connue). `null` : aucune image annoncée.
         */
        internal fun ItemDto.imageKey(): String? {
            val tags = imageTags.orEmpty()
            fun key(item: String, type: String, tag: String?) =
                if (tag.isNullOrBlank()) "$item/$type" else "$item/$type/$tag"
            tags["Primary"]?.let { return key(id, "Primary", it) }
            tags["Thumb"]?.let { return key(id, "Thumb", it) }
            backdropImageTags?.firstOrNull()?.let { return key(id, "Backdrop", it) }
            val series = seriesId?.takeIf { it.isNotBlank() } ?: return null
            if (type != "Episode" && type != "Season") return null
            return key(series, "Primary", seriesPrimaryImageTag)
        }

        /** `null` si mal formée ou de type non autorisé. */
        internal fun parseImageKey(key: String): Triple<String, String, String?>? {
            val parts = key.split('/')
            if (parts.size !in 2..3) return null
            val (itemId, type) = parts
            val tag = parts.getOrNull(2)
            if (!IMAGE_ID.matches(itemId) || type !in IMAGE_TYPES) return null
            if (tag != null && !IMAGE_ID.matches(tag)) return null
            return Triple(itemId, type, tag)
        }

        /** Champs demandés en plus des champs par défaut (images, `UserData`, année, numéros). */
        internal val ITEM_FIELDS = mapOf("Fields" to "PrimaryImageAspectRatio,Overview", "EnableUserData" to "true")

        /** Natures interrogeables et `BaseItemKind` correspondants (ARTIST : route `/Artists`). */
        internal val SEARCH_TYPES = linkedMapOf(
            MediaKind.MOVIE to "Movie",
            MediaKind.SERIES to "Series",
            MediaKind.EPISODE to "Episode",
            MediaKind.ARTIST to "MusicArtist",
            MediaKind.ALBUM to "MusicAlbum",
            MediaKind.SONG to "Audio",
            MediaKind.CHANNEL to "TvChannel",
        )

        const val MAX_IMAGE_BYTES = 4L * 1024 * 1024
        private const val IMAGE_QUALITY = 85
        private const val MIN_IMAGE_WIDTH = 16
        private const val MAX_IMAGE_WIDTH = 3_840
        private val IMAGE_TYPES = setOf("Primary", "Thumb", "Backdrop", "Banner", "Logo", "Art", "Disc")
        private val IMAGE_ID = Regex("^[A-Za-z0-9-]{1,128}$")

        private val BASE_PATH_CANDIDATES = MediaServerClient.DEFAULT_BASE_PATHS
        private val BASE_PATH = Regex("^(/[A-Za-z0-9._~-]+)+$")

        /** `/a/b`, ou `null` si vide ou invalide. */
        fun normalizeBasePath(raw: String?): String? {
            val trimmed = raw?.trim()?.trim('/')?.takeIf { it.isNotEmpty() } ?: return null
            return "/$trimmed".takeIf(BASE_PATH::matches)
        }

        /**
         * URL du serveur : [Device.baseUrl] impose `http` ; le schéma `https` annoncé à la
         * découverte (extra [MediaServerDiscovery.EXTRA_SCHEME]) est respecté.
         */
        fun baseUrl(device: Device): String {
            val root = if (device.extras[MediaServerDiscovery.EXTRA_SCHEME] == "https") {
                "https://" + device.baseUrl.removePrefix("http://")
            } else {
                device.baseUrl
            }
            return root + normalizeBasePath(device.extras[EXTRA_BASE_PATH]).orEmpty()
        }

        fun describe(kind: DeviceKind, info: PublicInfoDto): String {
            val product = info.productName?.takeIf { it.isNotBlank() } ?: kind.label
            val head = listOfNotNull(product, info.version?.takeIf { it.isNotBlank() }).joinToString(" ")
            return info.serverName?.takeIf { it.isNotBlank() }?.let { "$head – $it" } ?: head
        }

        fun create(device: Device, http: OkHttpClient, deviceId: String): MediaServerController {
            val flavor = if (device.kind == DeviceKind.EMBY) MediaServerFlavor.EMBY else MediaServerFlavor.JELLYFIN
            val client = MediaServerClient(http, baseUrl(device), flavor, deviceId, device.extras[EXTRA_TOKEN])
            return MediaServerController(device, client, ownDeviceId = deviceId)
        }
    }
}
