package io.github.ttbox.kodifin.cast

/**
 * Ports minces au-dessus du SDK Google Cast / MediaRouter : [CastController] ne dépend que de
 * ces interfaces et se teste avec des faux ; le câblage réel est dans [SdkCastPlatform].
 */

data class CastRoute(val id: String, val host: String?, val deviceId: String?)

data class CastNowPlaying(
    val title: String? = null,
    val subtitle: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val seriesTitle: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    /** Première image (pochette, affiche) ; [backdropUrl] : la plus large si plusieurs. */
    val imageUrl: String? = null,
    val backdropUrl: String? = null,
)

enum class CastTrackType { AUDIO, TEXT, VIDEO }

data class CastTrack(val id: Long, val type: CastTrackType, val name: String?, val language: String?)

data class CastQueueItem(val itemId: Int, val title: String?, val subtitle: String?, val imageUrl: String?)

/** MediaStatus.REPEAT_MODE_*. */
enum class CastRepeat { OFF, ALL, SINGLE, ALL_AND_SHUFFLE }

/** RemoteMediaClient. Les membres à valeur par défaut sont facultatifs. */
interface CastMediaPort {
    val title: String?
    val isPlaying: Boolean
    val positionMs: Long
    val durationMs: Long
    val nowPlaying: CastNowPlaying? get() = title?.let { CastNowPlaying(title = it) }
    val tracks: List<CastTrack> get() = emptyList()
    val activeTrackIds: Set<Long> get() = emptySet()
    val playbackRate: Double get() = 1.0
    val repeat: CastRepeat get() = CastRepeat.OFF
    val queueItems: List<CastQueueItem> get() = emptyList()
    val currentItemId: Int? get() = null

    /** contentUrl, sinon contentId s'il s'agit d'une URL. */
    val contentUrl: String? get() = null
    val contentType: String? get() = null

    // Commandes : chacune attend la réponse du récepteur et lève
    // [io.github.ttbox.kodifin.model.RemoteException] si elle est refusée ou sans réponse.
    suspend fun setActiveTracks(ids: Set<Long>) {}
    suspend fun setPlaybackRate(rate: Double) {}
    suspend fun setRepeat(mode: CastRepeat) {}
    suspend fun jumpTo(itemId: Int) {}
    suspend fun removeItems(itemIds: List<Int>) {}

    suspend fun togglePlayback()
    suspend fun stop()
    suspend fun next()
    suspend fun previous()
    suspend fun seek(positionMs: Long)

    suspend fun load(url: String, contentType: String, title: String, options: CastLoadOptions)

    suspend fun setTextTrackStyle(style: CastSubtitleStyle)
}

interface CastSessionPort {
    val deviceId: String?
    val isConnected: Boolean
    val isConnecting: Boolean
    var volume: Double
    var isMute: Boolean

    /** Application en cours sur le récepteur (« YouTube », « Récepteur multimédia par défaut »…). */
    val appName: String? get() = null

    /** `null` si aucun lecteur n'est actif. */
    val media: CastMediaPort?
}

/**
 * Événements du SessionManager. Le SDK les diffuse pour TOUTES les sessions (un autre écran peut
 * piloter un autre Chromecast) : chacun porte l'appareil concerné, `null` s'il est inconnu.
 */
interface CastSessionEvents {
    fun started(session: CastSessionPort)

    /** [detail] : libellé du SDK s'il le fournit, jamais rédigé ici. */
    fun failed(deviceId: String?, code: Int, detail: String? = null)

    fun ended(deviceId: String?) {}
}

/** Thread principal. */
interface CastPlatform {
    suspend fun ready()
    fun routes(): List<CastRoute>

    /** Découverte active jusqu'à la fermeture du résultat ; [onChange] : les [routes] ont pu changer. */
    fun discover(onChange: () -> Unit): AutoCloseable
    fun currentSession(): CastSessionPort?
    fun selectRoute(route: CastRoute)
    fun endCurrentSession()

    /** Jusqu'à la fermeture du résultat. */
    fun listen(events: CastSessionEvents): AutoCloseable
}
