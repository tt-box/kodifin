package io.github.ttbox.kodifin.kodi

import kotlinx.serialization.json.doubleOrNull
import io.github.ttbox.kodifin.model.MediaItemInfo
import io.github.ttbox.kodifin.model.MediaEntry
import io.github.ttbox.kodifin.model.MediaKind
import io.github.ttbox.kodifin.model.MediaSection
import io.github.ttbox.kodifin.model.StandardSection
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.UnsupportedAction
import io.github.ttbox.kodifin.model.UnsupportedActionException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Identifiant d'élément Kodi, encodé « type:valeur » dans [MediaEntry.id] :
 * `movieid:12`, `tvshowid:3`, `season:3:1` (série 3, saison 1), `episodeid:40`, `artistid:5`,
 * `albumid:7`, `songid:90`, `musicvideoid:2`, `channelgroupid:1`, `channelid:8`,
 * `addonid:plugin.video.x`, `file:smb://…`, `window:videos|chemin`.
 */
internal data class KodiEntryId(val type: String, val value: String) {
    override fun toString() = "$type:$value"

    fun intValue(): Int = value.toIntOrNull() ?: throw RemoteException(RemoteError.InvalidAddress(toString()))

    companion object {
        /** Au premier « : » seulement : les chemins (`smb://…`) en contiennent d'autres. */
        fun parse(id: String, action: UnsupportedAction): KodiEntryId {
            val sep = id.indexOf(':')
            if (sep <= 0) throw UnsupportedActionException(action, DeviceKind.KODI)
            return KodiEntryId(id.substring(0, sep), id.substring(sep + 1))
        }
    }
}

/** Vidéo, musique, PVR, favoris, add-ons ; images `image://…` (voir [imageKey]). */
internal class KodiLibrary(private val client: KodiClient) {

    suspend fun sections(): List<MediaSection> = buildList {
        // Seul leur rôle est transmis, l'interface les traduit.
        add(MediaSection(SECTION_MOVIES, standard = StandardSection.MOVIES))
        add(MediaSection(SECTION_TV_SHOWS, standard = StandardSection.TV_SHOWS))
        add(MediaSection(SECTION_ARTISTS, standard = StandardSection.MUSIC_ARTISTS))
        add(MediaSection(SECTION_ALBUMS, standard = StandardSection.MUSIC_ALBUMS))
        if (hasPvr()) add(MediaSection(SECTION_TV, standard = StandardSection.TV_CHANNELS))
        add(MediaSection(SECTION_FAVOURITES, standard = StandardSection.FAVOURITES))
        add(MediaSection(SECTION_ADDONS, standard = StandardSection.VIDEO_ADDONS))
    }

    /** Au moins un groupe de chaînes TV. */
    suspend fun hasPvr(): Boolean = try {
        val o = client.call(
            KodiMethod.PVR_GET_CHANNEL_GROUPS,
            buildJsonObject { put("channeltype", "tv"); limits(0, 1) },
        ) as? JsonObject
        (o?.get("channelgroups") as? JsonArray)?.isNotEmpty() == true
    } catch (_: RemoteException) {
        false // PVR désactivé : Kodi répond par une erreur JSON-RPC.
    } catch (_: UnsupportedActionException) {
        false
    }

    suspend fun browse(parentId: String, offset: Int, limit: Int): List<MediaEntry> {
        val start = offset.coerceAtLeast(0)
        val end = start + limit.coerceAtLeast(0)
        return when (parentId) {
            SECTION_MOVIES -> list(
                KodiMethod.VIDEO_GET_MOVIES, "movies", "movieid", MediaKind.MOVIE, start, end, MOVIE_PROPERTIES,
                sortByLabel = true, subtitle = ::yearLabel,
            )
            SECTION_TV_SHOWS -> list(
                KodiMethod.VIDEO_GET_TV_SHOWS, "tvshows", "tvshowid", MediaKind.SERIES, start, end, TV_SHOW_PROPERTIES,
                sortByLabel = true, browsable = true, subtitle = ::yearLabel,
            )
            SECTION_ARTISTS -> list(
                KodiMethod.AUDIO_GET_ARTISTS, "artists", "artistid", MediaKind.ARTIST, start, end, ARTIST_PROPERTIES,
                sortByLabel = true, browsable = true,
            )
            SECTION_ALBUMS -> albums(start, end, artistId = null)
            SECTION_TV -> list(
                KodiMethod.PVR_GET_CHANNEL_GROUPS, "channelgroups", "channelgroupid", MediaKind.FOLDER, start, end, null,
                browsable = true, extra = { put("channeltype", "tv") },
            )
            SECTION_FAVOURITES -> favourites().drop(start).take(end - start)
            SECTION_ADDONS -> addons(start, end)
            else -> browseEntry(KodiEntryId.parse(parentId, UnsupportedAction.Browse), start, end)
        }
    }

    private suspend fun browseEntry(id: KodiEntryId, start: Int, end: Int): List<MediaEntry> = when (id.type) {
        "tvshowid" -> seasons(id.intValue(), start, end)
        "season" -> {
            val (show, season) = seasonOf(id)
            val o = client.call(
                KodiMethod.VIDEO_GET_EPISODES,
                buildJsonObject {
                    put("tvshowid", show)
                    put("season", season)
                    properties(EPISODE_PROPERTIES)
                    limits(start, end)
                    sortBy("episode")
                },
            ).obj(KodiMethod.VIDEO_GET_EPISODES)
            objects(o["episodes"]).mapNotNull { episode(it, withShow = false) }
        }
        "artistid" -> albums(start, end, artistId = id.intValue())
        "albumid" -> list(
            KodiMethod.AUDIO_GET_SONGS, "songs", "songid", MediaKind.SONG, start, end, SONG_PROPERTIES,
            extra = {
                putJsonObject("filter") { put("albumid", id.intValue()) }
                sortBy("track")
            },
            trackNumber = { it["track"].primitive()?.intOrNull?.takeIf { t -> t > 0 } },
        )
        "channelgroupid" -> list(
            KodiMethod.PVR_GET_CHANNELS, "channels", "channelid", MediaKind.CHANNEL, start, end, CHANNEL_PROPERTIES,
            extra = { put("channelgroupid", id.intValue()) },
        )
        else -> throw UnsupportedActionException(UnsupportedAction.Browse, DeviceKind.KODI)
    }

    /** Identifiants `season:<tvshowid>:<n>`. */
    suspend fun seasons(show: Int, start: Int, end: Int): List<MediaEntry> {
        val o = client.call(
            KodiMethod.VIDEO_GET_SEASONS,
            buildJsonObject {
                put("tvshowid", show)
                properties(SEASON_PROPERTIES)
                limits(start, end)
                sortBy("season")
            },
        ).obj(KodiMethod.VIDEO_GET_SEASONS)
        return objects(o["seasons"]).mapNotNull {
            val season = it["season"].primitive()?.intOrNull ?: return@mapNotNull null
            MediaEntry(
                id = KodiEntryId("season", "$show:$season").toString(),
                // Sans libellé Kodi : titre vide, l'interface affiche « Saison N » d'après [season].
                title = label(it).orEmpty(),
                subtitle = text(it["showtitle"]),
                browsable = true,
                kind = MediaKind.SEASON,
                imageKey = imageKey(it),
                season = season,
                watched = watched(it),
            )
        }
    }

    private suspend fun albums(start: Int, end: Int, artistId: Int?): List<MediaEntry> = list(
        KodiMethod.AUDIO_GET_ALBUMS, "albums", "albumid", MediaKind.ALBUM, start, end, ALBUM_PROPERTIES,
        sortByLabel = artistId == null, browsable = true,
        extra = { if (artistId != null) putJsonObject("filter") { put("artistid", artistId) } },
        subtitle = ::artists,
    )

    /** Sous-titre = la série si [withShow] ; code et durée formatés par l'interface. */
    private fun episode(e: JsonObject, withShow: Boolean): MediaEntry? {
        val episodeId = e["episodeid"].primitive()?.intOrNull ?: return null
        val s = e["season"].primitive()?.intOrNull?.takeIf { it >= 0 }
        val n = e["episode"].primitive()?.intOrNull?.takeIf { it >= 0 }
        val show = if (withShow) text(e["showtitle"]) else null
        return MediaEntry(
            id = KodiEntryId("episodeid", episodeId.toString()).toString(),
            title = label(e).orEmpty(),
            subtitle = show,
            kind = MediaKind.EPISODE,
            imageKey = imageKey(e, preferThumb = true),
            season = s,
            episode = n,
            watched = watched(e),
            overview = text(e["plot"])?.trim(),
            durationMs = e["runtime"].primitive()?.intOrNull?.takeIf { it > 0 }?.let { it * 1000L },
        )
    }

    /** `GetEpisodeDetails` / `GetMovieDetails` ; `null` pour les autres éléments. */
    suspend fun itemInfo(entryId: String): MediaItemInfo? {
        val id = runCatching { KodiEntryId.parse(entryId, UnsupportedAction.Browse) }.getOrNull() ?: return null
        val number = id.value.toIntOrNull() ?: return null
        val episode = when (id.type) {
            "episodeid" -> true
            "movieid" -> false
            else -> return null
        }
        val method = if (episode) KodiMethod.VIDEO_GET_EPISODE_DETAILS else KodiMethod.VIDEO_GET_MOVIE_DETAILS
        val result = client.call(method, buildJsonObject {
            put(id.type, number)
            properties(if (episode) EPISODE_INFO_PROPERTIES else MOVIE_INFO_PROPERTIES)
        }) as? JsonObject
        val o = result?.get(if (episode) "episodedetails" else "moviedetails") as? JsonObject ?: return null
        return info(entryId, o, episode)
    }

    private fun info(entryId: String, o: JsonObject, episode: Boolean): MediaItemInfo {
        fun names(key: String) = (o[key] as? JsonArray)?.mapNotNull { text(it) }.orEmpty()
        val cast = objects(o["cast"]).mapNotNull { c ->
            val name = text(c["name"]) ?: return@mapNotNull null
            text(c["role"])?.let { "$name ($it)" } ?: name
        }
        val streams = o["streamdetails"] as? JsonObject
        val video = objects(streams?.get("video")).firstOrNull()?.let { v ->
            val height = v["height"].primitive()?.intOrNull?.takeIf { it > 0 }
            listOfNotNull(height?.let { "${it}p" }, text(v["codec"])?.uppercase()).joinToString(" · ").ifEmpty { null }
        }
        val audio = objects(streams?.get("audio")).firstOrNull()?.let { a ->
            val channels = a["channels"].primitive()?.intOrNull?.takeIf { it > 0 }
            listOfNotNull(text(a["language"]), text(a["codec"])?.uppercase(), channels?.let(::channelLayout))
                .joinToString(" · ").ifEmpty { null }
        }
        val date = text(if (episode) o["firstaired"] else o["premiered"])?.take(10)?.takeIf { it.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) }
        return MediaItemInfo(
            id = entryId,
            title = label(o).orEmpty(),
            overview = text(o["plot"])?.trim(),
            seriesTitle = if (episode) text(o["showtitle"]) else null,
            season = if (episode) o["season"].primitive()?.intOrNull?.takeIf { it >= 0 } else null,
            episode = if (episode) o["episode"].primitive()?.intOrNull?.takeIf { it > 0 } else null,
            airDate = date,
            year = year(o) ?: date?.take(4)?.toIntOrNull(),
            runtimeMs = o["runtime"].primitive()?.intOrNull?.takeIf { it > 0 }?.let { it * 1000L },
            rating = o["rating"].primitive()?.doubleOrNull?.takeIf { it > 0 },
            officialRating = text(o["mpaa"]),
            genres = names("genre"),
            studios = names("studio"),
            directors = names("director"),
            writers = names("writer"),
            cast = cast,
            video = video,
            audio = audio,
            imageKey = imageKey(o, preferThumb = episode),
        )
    }

    /** Scripts et applications ignorés. */
    private suspend fun favourites(): List<MediaEntry> {
        val o = client.call(
            KodiMethod.FAVOURITES_GET,
            buildJsonObject { properties(FAVOURITE_PROPERTIES) },
        ).obj(KodiMethod.FAVOURITES_GET)
        return objects(o["favourites"]).mapNotNull { f ->
            val title = f["title"].primitive()?.contentOrNull ?: return@mapNotNull null
            val (id, kind) = when (f["type"].primitive()?.contentOrNull) {
                "media" -> f["path"].primitive()?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?.let { KodiEntryId("file", it) to MediaKind.OTHER }
                "window" -> f["window"].primitive()?.contentOrNull?.takeIf { it.isNotBlank() }?.let { w ->
                    val param = f["windowparameter"].primitive()?.contentOrNull.orEmpty()
                    KodiEntryId("window", if (param.isEmpty()) w else "$w|$param") to MediaKind.FOLDER
                }
                else -> null
            } ?: return@mapNotNull null
            MediaEntry(id.toString(), title, kind = kind, imageKey = imageKey(f))
        }
    }

    private suspend fun addons(start: Int, end: Int): List<MediaEntry> {
        val o = client.call(
            KodiMethod.ADDONS_GET_ADDONS,
            buildJsonObject {
                put("type", "xbmc.python.pluginsource")
                put("content", "video")
                put("enabled", true)
                properties(ADDON_PROPERTIES)
                limits(start, end)
            },
        ).obj(KodiMethod.ADDONS_GET_ADDONS)
        return objects(o["addons"]).mapNotNull { a ->
            val addonId = a["addonid"].primitive()?.contentOrNull ?: return@mapNotNull null
            MediaEntry(
                KodiEntryId("addonid", addonId).toString(),
                a["name"].primitive()?.contentOrNull ?: addonId,
                kind = MediaKind.OTHER,
                imageKey = imageKey(a),
            )
        }
    }

    /**
     * Filtres natifs `contains`, une requête par nature en parallèle, regroupées selon [SEARCH_ORDER]. Chaînes PVR
     * (sans filtre JSON-RPC) filtrées localement. Une nature refusée ne renvoie rien ; une erreur réseau fait échouer.
     */
    suspend fun search(query: String, kinds: Set<MediaKind>, limit: Int): List<MediaEntry> {
        val q = query.trim()
        if (q.isEmpty() || limit <= 0 || kinds.isEmpty()) return emptyList()
        return coroutineScope {
            SEARCH_ORDER.filter { it in kinds }
                .map { kind -> async { searchKind(kind, q, limit) } }
                .awaitAll()
                .flatten()
        }
    }

    private suspend fun searchKind(kind: MediaKind, q: String, limit: Int): List<MediaEntry> = try {
        when (kind) {
            MediaKind.MOVIE -> list(
                KodiMethod.VIDEO_GET_MOVIES, "movies", "movieid", kind, 0, limit, MOVIE_PROPERTIES,
                sortByLabel = true, extra = { containsFilter("title", q) }, subtitle = ::yearLabel,
            )
            MediaKind.SERIES -> list(
                KodiMethod.VIDEO_GET_TV_SHOWS, "tvshows", "tvshowid", kind, 0, limit, TV_SHOW_PROPERTIES,
                sortByLabel = true, browsable = true, extra = { containsFilter("title", q) }, subtitle = ::yearLabel,
            )
            MediaKind.EPISODE -> {
                val o = client.call(
                    KodiMethod.VIDEO_GET_EPISODES,
                    buildJsonObject {
                        containsFilter("title", q)
                        properties(EPISODE_SEARCH_PROPERTIES)
                        limits(0, limit)
                        sortByLabel()
                    },
                ).obj(KodiMethod.VIDEO_GET_EPISODES)
                objects(o["episodes"]).mapNotNull { episode(it, withShow = true) }
            }
            MediaKind.ARTIST -> list(
                KodiMethod.AUDIO_GET_ARTISTS, "artists", "artistid", kind, 0, limit, ARTIST_PROPERTIES,
                sortByLabel = true, browsable = true, extra = { containsFilter("artist", q) },
            )
            MediaKind.ALBUM -> list(
                KodiMethod.AUDIO_GET_ALBUMS, "albums", "albumid", kind, 0, limit, ALBUM_PROPERTIES,
                sortByLabel = true, browsable = true, extra = { containsFilter("album", q) }, subtitle = ::artists,
            )
            MediaKind.SONG -> list(
                KodiMethod.AUDIO_GET_SONGS, "songs", "songid", kind, 0, limit, SONG_SEARCH_PROPERTIES,
                sortByLabel = true, extra = { containsFilter("title", q) },
                subtitle = { o -> listOfNotNull(artists(o), text(o["album"])).joinToString(" — ").ifEmpty { null } },
            )
            MediaKind.CHANNEL -> channels(q, limit)
            else -> emptyList()
        }
    } catch (_: KodiRpcException) {
        emptyList()
    } catch (_: UnsupportedActionException) {
        emptyList()
    }

    /** Groupe « alltv », sans tenir compte de la casse. */
    private suspend fun channels(q: String, limit: Int): List<MediaEntry> {
        val o = client.call(
            KodiMethod.PVR_GET_CHANNELS,
            buildJsonObject {
                put("channelgroupid", "alltv")
                properties(CHANNEL_PROPERTIES)
            },
        ).obj(KodiMethod.PVR_GET_CHANNELS)
        return objects(o["channels"]).asSequence()
            .filter { label(it)?.contains(q, ignoreCase = true) == true }
            .mapNotNull { entry(it, "channelid", MediaKind.CHANNEL, browsable = false, subtitle = null) }
            .take(limit)
            .toList()
    }

    suspend fun play(entryId: String) {
        val id = KodiEntryId.parse(entryId, UnsupportedAction.Play)
        when (id.type) {
            in PLAYABLE_KEYS, "channelid" -> client.open(buildJsonObject { put(id.type, id.intValue()) })
            "file" -> client.open(buildJsonObject { put("file", id.value) })
            "addonid" -> client.call(KodiMethod.ADDONS_EXECUTE, buildJsonObject { put("addonid", id.value) })
            "window" -> {
                val window = id.value.substringBefore('|')
                val param = id.value.substringAfter('|', "")
                if (param.isEmpty()) client.activateWindow(window) else client.activateWindow(window, listOf(param))
            }
            "tvshowid", "season" -> {
                // Pas d'élément « saison » dans Player.Open : on remplit la playlist vidéo.
                val episodes = episodesOf(id) // avant de vider : rien n'est perdu si la saison est vide
                client.playlistClear(VIDEO_PLAYLIST)
                client.playlistAdd(VIDEO_PLAYLIST, episodes)
                client.open(buildJsonObject { put("playlistid", VIDEO_PLAYLIST); put("position", 0) })
            }
            else -> throw UnsupportedActionException(UnsupportedAction.Play, DeviceKind.KODI)
        }
    }

    /** Playlist 0 audio, 1 vidéo ; `null` pour la playlist active. */
    suspend fun playlistItem(entryId: String): Pair<JsonElement, Int?> {
        val id = KodiEntryId.parse(entryId, UnsupportedAction.Enqueue)
        return when (id.type) {
            "artistid", "albumid", "songid" -> buildJsonObject { put(id.type, id.intValue()) } to AUDIO_PLAYLIST
            "movieid", "episodeid", "musicvideoid" -> buildJsonObject { put(id.type, id.intValue()) } to VIDEO_PLAYLIST
            "tvshowid", "season" -> episodesOf(id) to VIDEO_PLAYLIST
            "file" -> buildJsonObject { put("file", id.value) } to null
            else -> throw UnsupportedActionException(UnsupportedAction.Enqueue, DeviceKind.KODI)
        }
    }

    /** Sous forme de `Playlist.Item`. */
    private suspend fun episodesOf(id: KodiEntryId): JsonArray {
        val o = client.call(
            KodiMethod.VIDEO_GET_EPISODES,
            buildJsonObject {
                if (id.type == "season") {
                    val (show, season) = seasonOf(id)
                    put("tvshowid", show)
                    put("season", season)
                } else {
                    put("tvshowid", id.intValue())
                }
                sortBy("episode")
            },
        ).obj(KodiMethod.VIDEO_GET_EPISODES)
        val ids = objects(o["episodes"]).mapNotNull { it["episodeid"].primitive()?.intOrNull }
        if (ids.isEmpty()) throw RemoteException(RemoteError.ItemNotFound)
        return buildJsonArray { ids.forEach { add(buildJsonObject { put("episodeid", it) }) } }
    }

    private fun seasonOf(id: KodiEntryId): Pair<Int, Int> {
        val show = id.value.substringBefore(':').toIntOrNull()
        val season = id.value.substringAfter(':', "").toIntOrNull()
        if (show == null || season == null) throw RemoteException(RemoteError.InvalidAddress(id.toString()))
        return show to season
    }

    /** [properties] `null` : aucun champ envoyé (certaines méthodes PVR n'en ont pas besoin). */
    private suspend fun list(
        method: String,
        key: String,
        idKey: String,
        kind: MediaKind,
        start: Int,
        end: Int,
        properties: List<String>?,
        sortByLabel: Boolean = false,
        browsable: Boolean = false,
        extra: JsonObjectBuilder.() -> Unit = {},
        subtitle: (JsonObject) -> String? = { null },
        trackNumber: (JsonObject) -> Int? = { null },
    ): List<MediaEntry> {
        val o = client.call(
            method,
            buildJsonObject {
                extra()
                if (properties != null) properties(properties)
                limits(start, end)
                if (sortByLabel) sortByLabel()
            },
        ).obj(method)
        return objects(o[key]).mapNotNull { entry(it, idKey, kind, browsable, subtitle(it))?.copy(trackNumber = trackNumber(it)) }
    }

    /** `null` sans identifiant. */
    private fun entry(o: JsonObject, idKey: String, kind: MediaKind, browsable: Boolean, subtitle: String?): MediaEntry? {
        val itemId = o[idKey].primitive()?.intOrNull ?: return null
        return MediaEntry(
            id = KodiEntryId(idKey, itemId.toString()).toString(),
            title = label(o).orEmpty(),
            subtitle = subtitle,
            browsable = browsable,
            kind = kind,
            imageKey = imageKey(o),
            year = year(o),
            watched = watched(o),
        )
    }

    companion object {
        const val SECTION_MOVIES = "movies"
        const val SECTION_TV_SHOWS = "tvshows"
        const val SECTION_ARTISTS = "artists"
        const val SECTION_ALBUMS = "albums"
        const val SECTION_TV = "tv"
        const val SECTION_FAVOURITES = "favourites"
        const val SECTION_ADDONS = "addons"

        const val AUDIO_PLAYLIST = 0
        const val VIDEO_PLAYLIST = 1

        /** Types acceptés directement par `Player.Open {item:{type:id}}`. */
        private val PLAYABLE_KEYS = setOf("movieid", "episodeid", "musicvideoid", "artistid", "albumid", "songid")

        val ITEM_TYPE_KEYS = mapOf(
            "movie" to "movieid",
            "episode" to "episodeid",
            "musicvideo" to "musicvideoid",
            "song" to "songid",
            "channel" to "channelid",
        )

        /** Autres : [MediaKind.OTHER]. */
        private val KIND_BY_ITEM_TYPE = mapOf(
            "movie" to MediaKind.MOVIE,
            "episode" to MediaKind.EPISODE,
            "song" to MediaKind.SONG,
            "channel" to MediaKind.CHANNEL,
        )

        val SEARCH_ORDER = listOf(
            MediaKind.MOVIE, MediaKind.SERIES, MediaKind.EPISODE,
            MediaKind.ARTIST, MediaKind.ALBUM, MediaKind.SONG, MediaKind.CHANNEL,
        )

        // Schéma JSON-RPC : Video.Fields.*, Audio.Fields.*, PVR.Fields.Channel, Favourite.Fields.Favourite, Addon.Fields.
        val MOVIE_PROPERTIES = listOf("year", "playcount", "art", "thumbnail")
        val TV_SHOW_PROPERTIES = listOf("year", "playcount", "art", "thumbnail")
        val SEASON_PROPERTIES = listOf("season", "showtitle", "playcount", "art", "thumbnail")
        val EPISODE_PROPERTIES = listOf("season", "episode", "playcount", "runtime", "art", "thumbnail", "plot")
        val EPISODE_INFO_PROPERTIES = listOf(
            "title", "plot", "showtitle", "season", "episode", "firstaired", "rating", "runtime",
            "director", "writer", "cast", "art", "thumbnail", "streamdetails",
        )
        val MOVIE_INFO_PROPERTIES = listOf(
            "title", "plot", "year", "premiered", "rating", "runtime", "genre", "studio", "director", "writer",
            "cast", "mpaa", "art", "thumbnail", "streamdetails",
        )
        val EPISODE_SEARCH_PROPERTIES = EPISODE_PROPERTIES + "showtitle"
        val ARTIST_PROPERTIES = listOf("thumbnail", "fanart")
        val ALBUM_PROPERTIES = listOf("artist", "year", "playcount", "art", "thumbnail")
        val SONG_PROPERTIES = listOf("track", "playcount", "thumbnail")
        val SONG_SEARCH_PROPERTIES = listOf("artist", "album", "playcount", "thumbnail")
        val CHANNEL_PROPERTIES = listOf("thumbnail")
        val FAVOURITE_PROPERTIES = listOf("window", "windowparameter", "path", "thumbnail")
        val ADDON_PROPERTIES = listOf("name", "thumbnail")
        val QUEUE_PROPERTIES = listOf(
            "title", "file", "showtitle", "artist", "season", "episode", "year", "playcount", "art", "thumbnail",
        )

        fun JsonObjectBuilder.limits(start: Int, end: Int) {
            putJsonObject("limits") { put("start", start); put("end", end) }
        }

        private fun JsonObjectBuilder.properties(names: List<String>) {
            putJsonArray("properties") { names.forEach { add(JsonPrimitive(it)) } }
        }

        /** Sans tri demandé, Kodi rend l'ordre d'ajout à la base ; `episode` classe aussi par saison. */
        private fun JsonObjectBuilder.sortBy(method: String) {
            putJsonObject("sort") { put("method", method) }
        }

        private fun JsonObjectBuilder.sortByLabel() {
            putJsonObject("sort") { put("method", "label"); put("ignorearticle", true) }
        }

        /** La valeur est échappée par le sérialiseur JSON. */
        private fun JsonObjectBuilder.containsFilter(field: String, value: String) {
            putJsonObject("filter") {
                put("field", field)
                put("operator", "contains")
                put("value", value)
            }
        }

        fun objects(element: JsonElement?): List<JsonObject> =
            (element as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

        fun label(o: JsonObject): String? =
            listOf("title", "label").firstNotNullOfOrNull { key -> o[key].primitive()?.contentOrNull?.takeIf { it.isNotBlank() } }

        fun text(element: JsonElement?): String? = element.primitive()?.contentOrNull?.takeIf { it.isNotBlank() }

        /** Kodi renvoie 0 quand elle est inconnue. */
        fun year(o: JsonObject): Int? = o["year"].primitive()?.intOrNull?.takeIf { it > 0 }

        private fun yearLabel(o: JsonObject): String? = year(o)?.toString()

        /** `null` si Kodi ne le publie pas. */
        fun watched(o: JsonObject): Boolean? = o["playcount"].primitive()?.intOrNull?.let { it > 0 }

        fun artists(o: JsonObject): String? =
            (o["artist"] as? JsonArray)?.mapNotNull { it.primitive()?.contentOrNull }?.joinToString(", ")?.takeIf { it.isNotBlank() }

        /** Disposition des canaux en notation universelle : « 2.0 », « 5.1 », « 7.1 ». */
        fun channelLayout(channels: Int): String = when (channels) {
            6 -> "5.1"
            7 -> "6.1"
            8 -> "7.1"
            else -> "$channels.0"
        }

        /**
         * `art.poster`, sinon `thumbnail`/`art.thumb`, sinon `fanart` ; [preferThumb] (capture d'épisode) place la vignette en tête.
         */
        fun imageKey(o: JsonObject, preferThumb: Boolean = false): String? {
            val art = o["art"] as? JsonObject
            val poster = text(art?.get("poster"))
            val thumb = text(o["thumbnail"]) ?: text(art?.get("thumb"))
            val fanart = text(art?.get("fanart")) ?: text(o["fanart"])
            return if (preferThumb) thumb ?: poster ?: fanart else poster ?: thumb ?: fanart
        }

        /** `Playlist.GetItems` avec [QUEUE_PROPERTIES]. */
        fun queueEntry(o: JsonObject, index: Int): MediaEntry {
            val type = o["type"].primitive()?.contentOrNull
            val idKey = ITEM_TYPE_KEYS[type]
            val itemId = o["id"].primitive()?.intOrNull
            val file = o["file"].primitive()?.contentOrNull?.takeIf { it.isNotBlank() }
            val id = when {
                idKey != null && itemId != null -> KodiEntryId(idKey, itemId.toString())
                file != null -> KodiEntryId("file", file)
                else -> KodiEntryId("position", index.toString())
            }
            val isEpisode = type == "episode"
            return MediaEntry(
                id = id.toString(),
                title = label(o).orEmpty(),
                subtitle = text(o["showtitle"]) ?: artists(o),
                kind = KIND_BY_ITEM_TYPE[type] ?: MediaKind.OTHER,
                imageKey = imageKey(o, preferThumb = isEpisode),
                year = year(o),
                season = if (isEpisode) o["season"].primitive()?.intOrNull?.takeIf { it >= 0 } else null,
                episode = if (isEpisode) o["episode"].primitive()?.intOrNull?.takeIf { it >= 0 } else null,
                watched = watched(o),
            )
        }
    }
}
