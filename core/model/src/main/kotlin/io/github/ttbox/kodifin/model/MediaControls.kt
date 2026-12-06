package io.github.ttbox.kodifin.model

/*
 * Contrôles avancés, facultatifs : l'interface affiche un contrôle seulement si le contrôleur
 * implémente l'interface correspondante (`controller as? SupportsTracks`), sur le même modèle
 * que [PersistsCredentials] et [DescribesServer]. Aucun envoi ailleurs qu'à l'appareil piloté.
 */

/** Chapitre du média en cours : début (ms depuis le début du média) et nom éventuel. */
data class Chapter(val startMs: Long, val name: String? = null)

/**
 * [id] : identifiant propre au protocole. [label] : vide si l'appareil n'en annonce aucun
 * (l'interface affiche un libellé traduit) ; jamais de texte rédigé par le protocole.
 */
data class MediaTrack(val id: Int, val label: String, val language: String? = null)

enum class RepeatMode { OFF, ONE, ALL }

data class MediaDetails(
    val audioTracks: List<MediaTrack> = emptyList(),
    val currentAudio: Int? = null,
    val subtitles: List<MediaTrack> = emptyList(),
    /** `null` : sous-titres désactivés. */
    val currentSubtitle: Int? = null,
    val repeat: RepeatMode? = null,
    val shuffle: Boolean? = null,
    /** Vitesse de lecture (1 = normale, 0 = pause, négative = retour rapide). */
    val speed: Int = 1,
    val chapterCount: Int = 0,
    /** Chapitres positionnés (triés), si le protocole les publie ; sinon seul [chapterCount] est connu. */
    val chapters: List<Chapter> = emptyList(),
    /** Vitesse fractionnaire (Chromecast : 0,5 à 2) ; prioritaire sur [speed] pour l'affichage. */
    val playbackRate: Double? = null,
)

interface SupportsMediaDetails {
    suspend fun mediaDetails(): MediaDetails
}

interface SupportsTracks : SupportsMediaDetails {
    suspend fun setAudioTrack(id: Int)

    /** `null` désactive les sous-titres. */
    suspend fun setSubtitle(id: Int?)
    suspend fun nextSubtitle()
    suspend fun nextAudioTrack()
}

/** Saut relatif dans le média (distinct de l'avance rapide, qui change la vitesse). */
interface SupportsSeekStep {
    suspend fun seekBy(deltaMs: Long)
}

/** Avance / retour rapides progressifs. */
interface SupportsSpeed {
    suspend fun faster()
    suspend fun slower()
}

interface SupportsSyncOffset {
    suspend fun subtitleDelay(later: Boolean)
    suspend fun audioDelay(later: Boolean)
}

interface SupportsPlayMode {
    suspend fun setRepeat(mode: RepeatMode)
    suspend fun setShuffle(enabled: Boolean)
}

interface SupportsChapters {
    suspend fun nextChapter()
    suspend fun previousChapter()
}

enum class UiCommand {
    OSD,
    CONTEXT_MENU,
    CODEC_INFO,
    FULLSCREEN,
    HOME_SCREEN,
    SETTINGS,
    SEARCH,
    PAGE_UP,
    PAGE_DOWN,
    CHANNEL_UP,
    CHANNEL_DOWN,
    GUIDE,
}

/**
 * Plein écran du lecteur avec état lisible : entrer ou sortir explicitement plutôt qu'une
 * bascule, qui ferait l'inverse de l'attendu si l'état affiché est périmé.
 */
interface SupportsFullscreen {
    /** `null` : état inconnu. */
    suspend fun isFullscreen(): Boolean?
    suspend fun setFullscreen(enabled: Boolean)
}

interface SupportsUiCommands {
    val uiCommands: Set<UiCommand>
    suspend fun uiCommand(command: UiCommand)
}

enum class PowerAction {
    SUSPEND,
    HIBERNATE,
    SHUTDOWN,
    REBOOT,
    QUIT_APP,
}

/** À confirmer par l'utilisateur avant l'appel. */
interface SupportsPower {
    suspend fun availablePowerActions(): Set<PowerAction>
    suspend fun power(action: PowerAction)
}

interface SupportsNotify {
    suspend fun showMessage(title: String, text: String)
}

interface SupportsLibraryMaintenance {
    suspend fun scanLibrary()

    /** Peut lever [UnsupportedActionException]. */
    suspend fun cleanLibrary()
}

enum class MediaKind {
    MOVIE,
    SERIES,
    SEASON,
    EPISODE,
    ARTIST,
    ALBUM,
    SONG,
    CHANNEL,
    FOLDER,
    OTHER,
}

/** Élément de bibliothèque, de file d'attente, de chaîne TV ou de favori. */
data class MediaEntry(
    /** Identifiant propre au protocole (ex. `movieid:12`, `channelid:3`, id d'élément Jellyfin). */
    val id: String,
    val title: String,
    val subtitle: String? = null,
    /** Dossier navigable (série, saison, album, catégorie) plutôt qu'élément jouable. */
    val browsable: Boolean = false,
    val kind: MediaKind? = null,
    /** Clé opaque à passer à [SupportsImages.image] (affiche, vignette), ou `null` sans image. */
    val imageKey: String? = null,
    val year: Int? = null,
    /** Épisode : saison et numéro ; `null` sinon. */
    val season: Int? = null,
    val episode: Int? = null,
    val watched: Boolean? = null,
    val overview: String? = null,
    val durationMs: Long? = null,
    val trackNumber: Int? = null,
)

/** Série du média en cours : ses saisons (navigables via [SupportsLibrary.browse]) et la position courante. */
data class SeriesContext(
    val seriesId: String,
    val title: String,
    val seasons: List<MediaEntry>,
    val currentSeasonId: String? = null,
    val currentEpisodeId: String? = null,
)

interface SupportsSeries {
    /** `null` si le média en cours n'est pas un épisode de série. */
    suspend fun currentSeries(): SeriesContext?
}

interface SupportsSearch {
    val searchKinds: Set<MediaKind>

    /** [kinds] vide : toutes les natures de [searchKinds]. */
    suspend fun search(query: String, kinds: Set<MediaKind> = emptySet(), limit: Int = 60): List<MediaEntry>
}

/**
 * Images (affiches, vignettes) récupérées par le contrôleur avec son authentification : aucun
 * jeton n'apparaît dans une URL ni ne sort vers un autre hôte. Taille bornée par l'implémentation.
 */
interface SupportsImages {
    /** Octets de l'image (JPEG/PNG/WebP) redimensionnée côté serveur si possible, ou `null`. */
    suspend fun image(imageKey: String, maxWidth: Int): ByteArray?
}

data class MediaItemInfo(
    val id: String,
    val title: String,
    val overview: String? = null,
    val seriesTitle: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    /** Date de première diffusion ou de sortie, `AAAA-MM-JJ`. */
    val airDate: String? = null,
    val year: Int? = null,
    val runtimeMs: Long? = null,
    /** Note du public sur 10. */
    val rating: Double? = null,
    /** Classification (« TV-14 », « 12 »…). */
    val officialRating: String? = null,
    val genres: List<String> = emptyList(),
    val studios: List<String> = emptyList(),
    val directors: List<String> = emptyList(),
    val writers: List<String> = emptyList(),
    /** Distribution : « Acteur (Rôle) ». */
    val cast: List<String> = emptyList(),
    /** Résumés techniques : « 1080p · HEVC », « Français · AAC 5.1 ». */
    val video: String? = null,
    val audio: String? = null,
    val imageKey: String? = null,
)

interface SupportsItemInfo {
    /** `null` si l'élément est inconnu. */
    suspend fun itemInfo(entryId: String): MediaItemInfo?

    suspend fun nowPlayingInfo(): MediaItemInfo?
}

/** Fonctions facultatives dont la disponibilité dépend de l'appareil ou du client piloté. */
enum class ControlFeature { NOTIFY, SCAN_LIBRARY, CLEAN_LIBRARY, QUEUE_EDIT, PLAY_MODE, TRACKS, SPEED, CHAPTERS }

/**
 * Une fonction `Supports*` impossible avec l'appareil courant (client Jellyfin qui refuse la
 * commande…) est masquée au lieu d'échouer. Réévalué à chaque mise à jour de l'état.
 */
interface DeclaresAvailability {
    fun isAvailable(feature: ControlFeature): Boolean
}

/** Rubriques racines fixes, nommées par l'application (Kodi) plutôt que par le serveur. */
enum class StandardSection { MOVIES, TV_SHOWS, MUSIC_ARTISTS, MUSIC_ALBUMS, TV_CHANNELS, FAVOURITES, VIDEO_ADDONS }

/**
 * Rubrique racine de la bibliothèque (films, séries, musique, chaînes TV, favoris, add-ons…).
 * [title] : nom donné par le serveur (Jellyfin, Plex) ; vide quand [standard] la désigne, et
 * l'interface affiche alors son libellé traduit.
 */
data class MediaSection(val id: String, val title: String = "", val standard: StandardSection? = null)

interface SupportsLibrary {
    suspend fun sections(): List<MediaSection>

    suspend fun browse(parentId: String, offset: Int = 0, limit: Int = 100): List<MediaEntry>
    suspend fun play(entryId: String)

    /** [next] : juste après l'élément en cours. */
    suspend fun enqueue(entryId: String, next: Boolean = false)
}

interface SupportsQueue {
    suspend fun queue(): List<MediaEntry>

    suspend fun queuePosition(): Int?
    suspend fun playQueueItem(index: Int)
    suspend fun removeQueueItem(index: Int)
    suspend fun clearQueue()
}

/** Plusieurs cibles de lecture possibles (sessions Jellyfin/Emby). */
data class PlaybackTarget(val id: String, val name: String, val detail: String? = null)

interface SupportsTargets {
    suspend fun targets(): List<PlaybackTarget>
    val currentTargetId: String?
    suspend fun selectTarget(id: String)
}

/**
 * Contrôleur dont [RemoteController.disconnect] agit sur l'appareil lui-même (fin de la session
 * Cast, donc de la diffusion). [detach] ne libère que ce que le téléphone a ouvert : à utiliser
 * quand la connexion est remplacée (reconnexion, perte de liaison, réseau refusé), pas quand
 * l'utilisateur quitte la télécommande.
 */
interface DetachableController {
    suspend fun detach()
}
