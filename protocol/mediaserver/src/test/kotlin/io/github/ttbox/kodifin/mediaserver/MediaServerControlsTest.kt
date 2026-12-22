package io.github.ttbox.kodifin.mediaserver

import io.github.ttbox.kodifin.model.ControlFeature
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.HttpStatusException
import io.github.ttbox.kodifin.model.MediaEntry
import io.github.ttbox.kodifin.model.MediaKind
import io.github.ttbox.kodifin.model.MediaSection
import io.github.ttbox.kodifin.model.MediaTrack
import io.github.ttbox.kodifin.model.PlaybackTarget
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.RepeatMode
import io.github.ttbox.kodifin.model.SupportsSpeed
import io.github.ttbox.kodifin.model.UiCommand
import io.github.ttbox.kodifin.model.UnsupportedAction
import io.github.ttbox.kodifin.model.UnsupportedActionException
import io.github.ttbox.kodifin.testing.awaitRequest
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.time.TestTimeSource

class MediaServerControlsTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() = server.close()

    private fun controller(
        kind: DeviceKind = DeviceKind.JELLYFIN,
        extras: Map<String, String> = mapOf("token" to "tok", "userId" to "u1", "sessionId" to "s1"),
    ) = MediaServerController.create(Device("srv", "Serveur", kind, server.hostName, server.port, extras), OkHttpClient(), "dev-1")

    private fun controller(time: TestTimeSource) = MediaServerController(
        Device("srv", "Serveur", DeviceKind.JELLYFIN, server.hostName, server.port, mapOf("userId" to "u1", "sessionId" to "s1")),
        MediaServerClient(OkHttpClient(), server.url("/").toString(), MediaServerFlavor.JELLYFIN, "dev-1", "tok"),
        timeSource = time,
    )

    private fun json(body: String) = server.enqueue(MockResponse.Builder().body(body).build())

    private fun noContent() = server.enqueue(MockResponse.Builder().code(204).build())

    private fun RecordedRequest.path() = url.encodedPath

    private fun RecordedRequest.text() = body?.utf8().orEmpty()

    private val streams = """
        "MediaStreams":[
          {"Type":"Video","Index":0,"DisplayTitle":"1080p"},
          {"Type":"Audio","Index":1,"DisplayTitle":"Français - AC3","Language":"fre"},
          {"Type":"Audio","Index":2,"DisplayTitle":"English - AAC","Language":"eng"},
          {"Type":"Subtitle","Index":3,"DisplayTitle":"Français (forcés)","Language":"fre"},
          {"Type":"Subtitle","Index":4,"Language":"eng"}
        ]
    """.trimIndent()

    private fun session(
        id: String = "s1",
        nowPlaying: String? = null,
        playState: String = """{"PositionTicks":0}""",
        extra: String = "",
    ) = buildString {
        append("""{"Id":"$id","Client":"Jellyfin Web","DeviceName":"Salon","UserName":"jo","SupportsRemoteControl":true""")
        nowPlaying?.let { append(""","NowPlayingItem":$it""") }
        append(""","PlayState":$playState""")
        if (extra.isNotEmpty()) append(",").append(extra)
        append("}")
    }

    @Test
    fun `tracks are parsed from the session and next subtitle is computed`() = runTest {
        val c = controller()
        json(
            "[" + session(
                nowPlaying = """{"Id":"i1","Name":"Film","RunTimeTicks":100,$streams,"Chapters":[{"StartPositionTicks":0}]}""",
                playState = """{"PositionTicks":0,"AudioStreamIndex":2,"SubtitleStreamIndex":-1,"RepeatMode":"RepeatAll","PlaybackOrder":"Shuffle","IsPaused":true}""",
            ) + "]",
        )
        val d = c.mediaDetails()
        assertEquals(
            listOf(MediaTrack(1, "Français - AC3", "fre"), MediaTrack(2, "English - AAC", "eng")),
            d.audioTracks,
        )
        assertEquals(listOf(MediaTrack(3, "Français (forcés)", "fre"), MediaTrack(4, "eng", "eng")), d.subtitles)
        assertEquals(2, d.currentAudio)
        assertNull("index -1 : sous-titres désactivés", d.currentSubtitle)
        assertEquals(RepeatMode.ALL, d.repeat)
        assertEquals(true, d.shuffle)
        assertEquals(0, d.speed)
        assertEquals(1, d.chapterCount)
        val sessions = server.awaitRequest()
        assertEquals("/Sessions", sessions.path())
        assertEquals("u1", sessions.url.queryParameter("ControllableByUserId"))

        // Sous-titres désactivés → premier sous-titre.
        json("[" + session(nowPlaying = """{"Id":"i1",$streams,"Chapters":[{"StartPositionTicks":0}]}""", playState = """{"SubtitleStreamIndex":-1}""") + "]")
        noContent()
        c.nextSubtitle()
        server.awaitRequest()
        val cmd = server.awaitRequest()
        assertEquals("/Sessions/s1/Command", cmd.path())
        assertEquals("""{"Name":"SetSubtitleStreamIndex","Arguments":{"Index":"3"}}""", cmd.text())

        // Dernier sous-titre → désactivés (-1) ; audio : dernière piste → première.
        noContent()
        c.setSubtitle(null)
        assertEquals("""{"Name":"SetSubtitleStreamIndex","Arguments":{"Index":"-1"}}""", server.awaitRequest().text())
        json("[" + session(nowPlaying = """{"Id":"i1",$streams,"Chapters":[{"StartPositionTicks":0}]}""", playState = """{"AudioStreamIndex":2}""") + "]")
        noContent()
        c.nextAudioTrack()
        server.awaitRequest()
        assertEquals("""{"Name":"SetAudioStreamIndex","Arguments":{"Index":"1"}}""", server.awaitRequest().text())
    }

    @Test
    fun `tracks fall back on the item when sessions omit media streams`() = runTest {
        val c = controller()
        json("[" + session(nowPlaying = """{"Id":"i1","Name":"Film"}""", playState = """{"MediaSourceId":"ms2","SubtitleStreamIndex":5}""") + "]")
        json(
            """{"Id":"i1","MediaSources":[
                 {"Id":"ms1","MediaStreams":[{"Type":"Audio","Index":1,"DisplayTitle":"Autre"}]},
                 {"Id":"ms2","MediaStreams":[{"Type":"Audio","Index":1,"DisplayTitle":"Bonne"},{"Type":"Subtitle","Index":5,"DisplayTitle":"FR"}]}
               ],"Chapters":[{"StartPositionTicks":0},{"StartPositionTicks":50}]}""",
        )
        val d = c.mediaDetails()
        assertEquals(listOf(MediaTrack(1, "Bonne")), d.audioTracks)
        assertEquals(5, d.currentSubtitle)
        assertEquals(2, d.chapterCount)
        server.awaitRequest()
        val item = server.awaitRequest()
        assertEquals("/Items/i1", item.path())
        assertEquals("u1", item.url.queryParameter("userId"))
    }

    @Test
    fun `emby item fallback uses the user route and Emby authorization`() = runTest {
        val c = controller(DeviceKind.EMBY)
        json("[" + session(nowPlaying = """{"Id":"i1"}""") + "]")
        json("""{"Id":"i1","MediaSources":[{"MediaStreams":[{"Type":"Audio","Index":1}]}]}""")
        // Ni nom ni langue : libellé vide, l'interface numérote la piste dans sa langue.
        assertEquals(listOf(MediaTrack(1, "")), c.mediaDetails().audioTracks)
        server.awaitRequest()
        val item = server.awaitRequest()
        assertEquals("/Users/u1/Items/i1", item.path())
        assertEquals("tok", item.headers["X-Emby-Token"])
        assertEquals(
            "Emby UserId=\"u1\", Client=\"Kodifin\", Device=\"Android\", DeviceId=\"dev-1\", Version=\"1.0\", Token=\"tok\"",
            item.headers["X-Emby-Authorization"],
        )
        assertNull(item.headers["Authorization"])
    }

    @Test
    fun `jellyfin keeps the MediaBrowser authorization header`() = runTest {
        val c = controller()
        noContent()
        c.send(RemoteKey.FAST_FORWARD)
        val r = server.awaitRequest()
        assertEquals("/Sessions/s1/Playing/FastForward", r.path())
        assertEquals(
            "MediaBrowser Client=\"Kodifin\", Device=\"Android\", DeviceId=\"dev-1\", Version=\"1.0\", Token=\"tok\"",
            r.headers["Authorization"],
        )
        assertNull(r.headers["X-Emby-Token"])
        noContent()
        c.send(RemoteKey.REWIND)
        assertEquals("/Sessions/s1/Playing/Rewind", server.awaitRequest().path())
    }

    @Test
    fun `fast forward and rewind are jumps so no speed control is advertised`() {
        val c = controller()
        assertFalse((c as Any) is SupportsSpeed)
        assertFalse(c.isAvailable(ControlFeature.SPEED))
        assertTrue(RemoteKey.FAST_FORWARD in c.supportedKeys)
        assertTrue(RemoteKey.REWIND in c.supportedKeys)
    }

    @Test
    fun `seek step adds the delta in ticks and stays within the media`() = runTest {
        val c = controller()
        json("[" + session(nowPlaying = """{"Id":"i1","RunTimeTicks":1200000000}""", playState = """{"PositionTicks":1000000000}""") + "]")
        noContent()
        c.seekBy(30_000)
        server.awaitRequest()
        val seek = server.awaitRequest()
        assertEquals("/Sessions/s1/Playing/Seek", seek.path())
        assertEquals("1200000000", seek.url.queryParameter("seekPositionTicks"))

        json("[" + session(nowPlaying = """{"Id":"i1","RunTimeTicks":1200000000}""", playState = """{"PositionTicks":100000000}""") + "]")
        noContent()
        c.seekBy(-15_000)
        server.awaitRequest()
        assertEquals("0", server.awaitRequest().url.queryParameter("seekPositionTicks"))

        json("[" + session(nowPlaying = """{"Id":"i1","RunTimeTicks":1200000000}""", playState = """{"PositionTicks":100000000}""") + "]")
        noContent()
        c.seekBy(5_000)
        server.awaitRequest()
        assertEquals("150000000", server.awaitRequest().url.queryParameter("seekPositionTicks"))
    }

    @Test
    fun `repeat and shuffle send general commands`() = runTest {
        val c = controller()
        noContent()
        c.setRepeat(RepeatMode.ONE)
        assertEquals("""{"Name":"SetRepeatMode","Arguments":{"RepeatMode":"RepeatOne"}}""", server.awaitRequest().text())
        noContent()
        c.setRepeat(RepeatMode.OFF)
        assertEquals("""{"Name":"SetRepeatMode","Arguments":{"RepeatMode":"RepeatNone"}}""", server.awaitRequest().text())
        noContent()
        c.setShuffle(true)
        assertEquals("""{"Name":"SetShuffleQueue","Arguments":{"ShuffleMode":"Shuffle"}}""", server.awaitRequest().text())
        noContent()
        c.setShuffle(false)
        assertEquals("""{"Name":"SetShuffleQueue","Arguments":{"ShuffleMode":"Sorted"}}""", server.awaitRequest().text())
    }

    @Test
    fun `supported commands filter keys and ui commands`() = runTest {
        val c = controller()
        // Session inconnue : tout est proposé.
        assertEquals(RemoteKey.entries.toSet(), c.supportedKeys)
        assertEquals(UiCommand.entries.toSet(), c.uiCommands)

        json(
            "[" + session(
                extra = """"Capabilities":{"SupportedCommands":["MoveUp","MoveDown","Select","Back","GoHome","ToggleStats","DisplayMessage"]}""",
            ) + "]",
        )
        c.targets()
        server.awaitRequest()
        assertTrue(RemoteKey.UP in c.supportedKeys)
        assertFalse("MoveLeft non déclaré", RemoteKey.LEFT in c.supportedKeys)
        assertFalse(RemoteKey.VOLUME_UP in c.supportedKeys)
        assertTrue("commande de lecture, jamais filtrée", RemoteKey.PLAY_PAUSE in c.supportedKeys)
        assertEquals(setOf(UiCommand.CODEC_INFO, UiCommand.HOME_SCREEN), c.uiCommands)

        noContent()
        c.uiCommand(UiCommand.CODEC_INFO)
        assertEquals("""{"Name":"ToggleStats","Arguments":{}}""", server.awaitRequest().text())
        expectFailure<UnsupportedActionException> { c.uiCommand(UiCommand.GUIDE) }
        expectFailure<UnsupportedActionException> { c.send(RemoteKey.LEFT) }
        expectFailure<UnsupportedActionException> { c.setRepeat(RepeatMode.ALL) }
        assertEquals("aucune requête pour une commande refusée", 2, server.requestCount)
    }

    @Test
    fun `top level SupportedCommands (Emby) are honoured`() = runTest {
        val c = controller(DeviceKind.EMBY)
        json("[" + session(extra = """"SupportedCommands":["ToggleFullscreen","PageUp","PageDown"]""") + "]")
        c.targets()
        assertEquals(setOf(UiCommand.FULLSCREEN, UiCommand.PAGE_UP, UiCommand.PAGE_DOWN), c.uiCommands)
    }

    @Test
    fun `info falls back to MoveUp when the client ignores ToggleOsdMenu`() = runTest {
        val c = controller(DeviceKind.EMBY)
        json("[" + session(extra = """"SupportedCommands":["MoveUp","MoveDown"]""") + "]")
        c.targets()
        server.awaitRequest()
        assertTrue(RemoteKey.INFO in c.supportedKeys)
        noContent()
        c.send(RemoteKey.INFO)
        assertEquals("""{"Name":"MoveUp","Arguments":{}}""", server.awaitRequest().text())
    }

    @Test
    fun `info is hidden when neither ToggleOsdMenu nor MoveUp is accepted`() = runTest {
        val c = controller(DeviceKind.EMBY)
        json("[" + session(extra = """"SupportedCommands":["PageUp"]""") + "]")
        c.targets()
        assertFalse(RemoteKey.INFO in c.supportedKeys)
    }

    @Test
    fun `every ui command maps to its general command`() = runTest {
        val c = controller()
        val expected = mapOf(
            UiCommand.OSD to "ToggleOsdMenu", UiCommand.CONTEXT_MENU to "ToggleContextMenu",
            UiCommand.CODEC_INFO to "ToggleStats", UiCommand.FULLSCREEN to "ToggleFullscreen",
            UiCommand.HOME_SCREEN to "GoHome", UiCommand.SETTINGS to "GoToSettings",
            UiCommand.SEARCH to "GoToSearch", UiCommand.PAGE_UP to "PageUp", UiCommand.PAGE_DOWN to "PageDown",
            UiCommand.CHANNEL_UP to "ChannelUp", UiCommand.CHANNEL_DOWN to "ChannelDown", UiCommand.GUIDE to "Guide",
        )
        for ((command, name) in expected) {
            noContent()
            c.uiCommand(command)
            assertEquals("""{"Name":"$name","Arguments":{}}""", server.awaitRequest().text())
        }
    }

    @Test
    fun `message is posted to the session`() = runTest {
        val c = controller()
        noContent()
        c.showMessage("Titre", "Bonjour \"vous\"")
        val r = server.awaitRequest()
        assertEquals("POST", r.method)
        assertEquals("/Sessions/s1/Message", r.path())
        assertEquals("""{"Header":"Titre","Text":"Bonjour \"vous\"","TimeoutMs":5000}""", r.text())
    }

    @Test
    fun `library scan requires an administrator`() = runTest {
        val c = controller()
        noContent()
        c.scanLibrary()
        val r = server.awaitRequest()
        assertEquals("POST", r.method)
        assertEquals("/Library/Refresh", r.path())

        server.enqueue(MockResponse.Builder().code(403).build())
        val e = expectFailure<RemoteException> { c.scanLibrary() }
        assertEquals(RemoteError.AdminRequired, e.reason)
        assertEquals(403, (e.cause as HttpStatusException).code)
        val u = expectFailure<UnsupportedActionException> { c.cleanLibrary() }
        assertEquals(UnsupportedAction.CleanLibrary, u.action)
    }

    @Test
    fun `sections browse play and enqueue`() = runTest {
        val c = controller()
        json("""{"Items":[{"Id":"v1","Name":"Films","CollectionType":"movies"},{"Id":"v2","Name":"Séries"}],"TotalRecordCount":2}""")
        assertEquals(listOf(MediaSection("v1", "Films"), MediaSection("v2", "Séries")), c.sections())
        val views = server.awaitRequest()
        assertEquals("/UserViews", views.path())
        assertEquals("u1", views.url.queryParameter("userId"))

        json(
            """{"Items":[
                 {"Id":"m1","Name":"Alien","Type":"Movie","ProductionYear":1979,"IsFolder":false,"MediaType":"Video"},
                 {"Id":"se1","Name":"Dark","Type":"Series","IsFolder":true},
                 {"Id":"sa1","Name":"Saison 1","Type":"Season"},
                 {"Id":"e1","Name":"Secrets","Type":"Episode","SeriesName":"Dark","ParentIndexNumber":1,"IndexNumber":2}
               ]}""",
        )
        val entries = c.browse("v1", offset = 20, limit = 10)
        assertEquals(
            listOf(
                MediaEntry("m1", "Alien", "1979", kind = MediaKind.MOVIE, year = 1979),
                MediaEntry("se1", "Dark", browsable = true, kind = MediaKind.SERIES),
                MediaEntry("sa1", "Saison 1", browsable = true, kind = MediaKind.SEASON),
                MediaEntry("e1", "Secrets", "Dark", kind = MediaKind.EPISODE, season = 1, episode = 2),
            ),
            entries,
        )
        val browse = server.awaitRequest()
        assertEquals("/Items", browse.path())
        assertEquals("u1", browse.url.queryParameter("userId"))
        assertEquals("v1", browse.url.queryParameter("ParentId"))
        assertEquals("20", browse.url.queryParameter("StartIndex"))
        assertEquals("10", browse.url.queryParameter("Limit"))
        assertEquals("SortName", browse.url.queryParameter("SortBy"))

        noContent()
        c.play("m1")
        val play = server.awaitRequest()
        assertEquals("POST", play.method)
        assertEquals("/Sessions/s1/Playing", play.path())
        assertEquals("PlayNow", play.url.queryParameter("playCommand"))
        assertEquals("m1", play.url.queryParameter("itemIds"))

        noContent()
        c.enqueue("m1", next = true)
        assertEquals("PlayNext", server.awaitRequest().url.queryParameter("playCommand"))
        noContent()
        c.enqueue("m1")
        assertEquals("PlayLast", server.awaitRequest().url.queryParameter("playCommand"))
    }

    @Test
    fun `jellyfin before 10_9 falls back to user routes and remembers them`() = runTest {
        val c = controller()
        server.enqueue(MockResponse.Builder().code(404).build())
        json("""{"Items":[{"Id":"v1","Name":"Films"}]}""")
        assertEquals(listOf(MediaSection("v1", "Films")), c.sections())
        assertEquals("/UserViews", server.awaitRequest().path())
        assertEquals("/Users/u1/Views", server.awaitRequest().path())

        json("""{"Id":"i1","Name":"Alien","Type":"Movie"}""")
        assertTrue(c.itemInfo("i1") != null)
        assertEquals("/Users/u1/Items/i1", server.awaitRequest().path())
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `a missing item on a recent jellyfin keeps the recent routes`() = runTest {
        val c = controller()
        server.enqueue(MockResponse.Builder().code(404).build())
        server.enqueue(MockResponse.Builder().code(404).build())
        assertNull(c.itemInfo("absent"))
        assertEquals("/Items/absent", server.awaitRequest().path())
        assertEquals("/Users/u1/Items/absent", server.awaitRequest().path())

        json("""{"Items":[]}""")
        c.sections()
        assertEquals("/UserViews", server.awaitRequest().path())
    }

    @Test
    fun `emby library uses user routes`() = runTest {
        val c = controller(DeviceKind.EMBY)
        json("""{"Items":[{"Id":"v1","Name":"Films"}]}""")
        c.sections()
        assertEquals("/Users/u1/Views", server.awaitRequest().path())
        json("""{"Items":[]}""")
        c.browse("v1")
        val r = server.awaitRequest()
        assertEquals("/Users/u1/Items", r.path())
        assertNull(r.url.queryParameter("userId"))
        assertEquals("v1", r.url.queryParameter("ParentId"))
    }

    @Test
    fun `media types not playable by the session are refused`() = runTest {
        val c = controller()
        json("[" + session(extra = """"PlayableMediaTypes":["Video"]""") + "]")
        c.targets()
        json("""{"Items":[{"Id":"a1","Name":"Chanson","MediaType":"Audio"},{"Id":"m1","Name":"Film","MediaType":"Video"}]}""")
        c.browse("v")
        expectFailure<UnsupportedActionException> { c.play("a1") }
        noContent()
        c.play("m1")
        server.awaitRequest()
        server.awaitRequest()
        assertEquals("m1", server.awaitRequest().url.queryParameter("itemIds"))
    }

    @Test
    fun `folder announced with an unknown media type is played`() = runTest {
        val c = controller()
        json("[" + session(extra = """"PlayableMediaTypes":["Audio","Video"]""") + "]")
        c.targets()
        json("""{"Items":[{"Id":"ser","Name":"Série","Type":"Series","MediaType":"Unknown"}]}""")
        c.browse("v")
        noContent()
        c.play("ser")
        repeat(2) { server.awaitRequest() }
        assertEquals("ser", server.awaitRequest().url.queryParameter("itemIds"))
    }

    @Test
    fun `long queue is read in batches and replayed around the chosen item`() = runTest {
        val c = controller()
        val entries = (0 until 450).joinToString(",") { """{"Id":"i$it","PlaylistItemId":"p$it"}""" }
        val s = "[" + session(nowPlaying = """{"Id":"i0"}""", extra = """"NowPlayingQueue":[$entries],"PlaylistItemId":"p0"""") + "]"
        json(s)
        repeat(5) { json("""{"Items":[]}""") }
        assertEquals(450, c.queue().size)
        server.awaitRequest()
        val batches = List(5) { server.awaitRequest().url.queryParameter("Ids")!!.split(",") }
        assertEquals(listOf(100, 100, 100, 100, 50), batches.map { it.size })
        assertEquals("i449", batches.last().last())

        json(s)
        noContent()
        c.playQueueItem(300)
        server.awaitRequest()
        val play = server.awaitRequest().url
        val ids = play.queryParameter("itemIds")!!.split(",")
        assertEquals(MediaServerController.MAX_PLAY_IDS, ids.size)
        assertEquals("i300", ids[play.queryParameter("startIndex")!!.toInt()])

        val all = List(450) { "i$it" }
        for (index in listOf(0, 5, 449)) {
            val (window, start) = MediaServerController.queueWindow(all, index)
            assertEquals("i$index", window[start])
        }
    }

    @Test
    fun `polling slows down with the queue length, within a limit`() {
        val c = controller()
        assertEquals(listOf(2_000L, 2_000L, 6_000L, 8_000L), listOf(0, 50, 400, 10_000).map(c::pollDelayMs))
    }

    @Test
    fun `previous queue is not relaunched while the requested media starts`() = runTest {
        val time = TestTimeSource()
        val c = controller(time)
        json("[" + session(extra = """"NowPlayingQueue":[{"Id":"a","PlaylistItemId":"p1"},{"Id":"b","PlaylistItemId":"p2"}],"PlaylistItemId":"p1"""") + "]")
        c.targets()
        noContent()
        c.play("film")
        noContent()
        c.send(RemoteKey.PLAY_PAUSE)
        repeat(2) { server.awaitRequest() }
        assertEquals("/Sessions/s1/Playing/PlayPause", server.awaitRequest().path())

        time += MediaServerController.LAUNCH_GRACE
        noContent()
        c.send(RemoteKey.PLAY_PAUSE)
        assertEquals("a,b", server.awaitRequest().url.queryParameter("itemIds"))

        // Second appui pendant le démarrage de la file relancée.
        noContent()
        c.send(RemoteKey.PLAY_PAUSE)
        assertEquals("/Sessions/s1/Playing/PlayPause", server.awaitRequest().path())
    }

    @Test
    fun `queue titles position and replay from index`() = runTest {
        val c = controller()
        val s = "[" + session(
            nowPlaying = """{"Id":"b"}""",
            extra = """"NowPlayingQueue":[{"Id":"a","PlaylistItemId":"p1"},{"Id":"b","PlaylistItemId":"p2"},{"Id":"c","PlaylistItemId":"p3"}],"PlaylistItemId":"p2"""",
        ) + "]"
        json(s)
        json("""{"Items":[{"Id":"c","Name":"Trois"},{"Id":"a","Name":"Un"},{"Id":"b","Name":"Deux"}]}""")
        assertEquals(listOf("Un", "Deux", "Trois"), c.queue().map { it.title })
        server.awaitRequest()
        val items = server.awaitRequest()
        assertEquals("/Items", items.path())
        assertEquals("a,b,c", items.url.queryParameter("Ids"))

        json(s)
        assertEquals(1, c.queuePosition())
        server.awaitRequest()

        json(s)
        noContent()
        c.playQueueItem(2)
        server.awaitRequest()
        val play = server.awaitRequest()
        assertEquals("/Sessions/s1/Playing", play.path())
        assertEquals("PlayNow", play.url.queryParameter("playCommand"))
        assertEquals("a,b,c", play.url.queryParameter("itemIds"))
        assertEquals("2", play.url.queryParameter("startIndex"))

        expectFailure<UnsupportedActionException> { c.removeQueueItem(0) }
        expectFailure<UnsupportedActionException> { c.clearQueue() }
    }

    @Test
    fun `stopped player with a queue is relaunched by play next and previous`() = runTest {
        val time = TestTimeSource()
        val c = controller(time)
        val queue = """"NowPlayingQueue":[{"Id":"a","PlaylistItemId":"p1"},{"Id":"b","PlaylistItemId":"p2"},{"Id":"c","PlaylistItemId":"p3"}]"""
        // Lecteur arrêté sur « b » : plus de NowPlayingItem, file et position conservées.
        json("[" + session(extra = """$queue,"PlaylistItemId":"p2"""") + "]")
        c.targets()
        server.awaitRequest()

        for ((key, index) in listOf(RemoteKey.NEXT to "2", RemoteKey.PREVIOUS to "0", RemoteKey.PLAY_PAUSE to "1")) {
            noContent()
            c.send(key)
            val play = server.awaitRequest()
            assertEquals("/Sessions/s1/Playing", play.path())
            assertEquals("PlayNow", play.url.queryParameter("playCommand"))
            assertEquals("a,b,c", play.url.queryParameter("itemIds"))
            assertEquals(index, play.url.queryParameter("startIndex"))
            time += MediaServerController.LAUNCH_GRACE
        }

        // Dernier élément : « suivant » reste une commande NextTrack ordinaire.
        json("[" + session(extra = """$queue,"PlaylistItemId":"p3"""") + "]")
        c.targets()
        server.awaitRequest()
        noContent()
        c.send(RemoteKey.NEXT)
        assertEquals("/Sessions/s1/Playing/NextTrack", server.awaitRequest().path())

        // En lecture : commandes de lecture habituelles.
        json("[" + session(nowPlaying = """{"Id":"b"}""", extra = """$queue,"PlaylistItemId":"p2"""") + "]")
        c.targets()
        server.awaitRequest()
        noContent()
        c.send(RemoteKey.NEXT)
        assertEquals("/Sessions/s1/Playing/NextTrack", server.awaitRequest().path())
    }

    @Test
    fun `chapters seek to next and previous start`() = runTest {
        val c = controller()
        val chapters = """"Chapters":[{"StartPositionTicks":0},{"StartPositionTicks":600000000},{"StartPositionTicks":1200000000}]"""
        json("[" + session(nowPlaying = """{"Id":"i1",$chapters}""", playState = """{"PositionTicks":700000000}""") + "]")
        noContent()
        c.nextChapter()
        server.awaitRequest()
        assertEquals("1200000000", server.awaitRequest().url.queryParameter("seekPositionTicks"))

        // 1 s après le début du chapitre 2 : « précédent » remonte au chapitre 1.
        json("[" + session(nowPlaying = """{"Id":"i1",$chapters}""", playState = """{"PositionTicks":610000000}""") + "]")
        noContent()
        c.previousChapter()
        server.awaitRequest()
        assertEquals("0", server.awaitRequest().url.queryParameter("seekPositionTicks"))

        json("[" + session(nowPlaying = """{"Id":"i1",$chapters}""", playState = """{"PositionTicks":700000000}""") + "]")
        noContent()
        c.previousChapter()
        server.awaitRequest()
        assertEquals("600000000", server.awaitRequest().url.queryParameter("seekPositionTicks"))
    }

    @Test
    fun `targets are listed and the manual selection is persisted`() = runTest {
        val c = controller(extras = mapOf("token" to "tok", "userId" to "u1"))
        val sessions = """[
            {"Id":"own","DeviceId":"dev-1","Client":"Kodifin","DeviceName":"Android","SupportsRemoteControl":true},
            {"Id":"web","Client":"Jellyfin Web","DeviceName":"Firefox","UserName":"jo","SupportsRemoteControl":true,"NowPlayingItem":{"Name":"x"}},
            {"Id":"tv","Client":"Jellyfin Android TV","DeviceName":"Salon","UserName":"jo","SupportsRemoteControl":true},
            {"Id":"dlna","Client":"DLNA","DeviceName":"Ampli","SupportsRemoteControl":false}
        ]"""
        json(sessions)
        assertEquals(
            listOf(
                PlaybackTarget("web", "Jellyfin Web – Firefox", "jo"),
                PlaybackTarget("tv", "Jellyfin Android TV – Salon", "jo"),
            ),
            c.targets(),
        )
        server.awaitRequest()

        json(sessions)
        c.connect()
        server.awaitRequest()
        assertEquals("web", c.currentTargetId)
        assertNull("sélection automatique non persistée", c.persistableExtras()["sessionId"])

        json(sessions)
        c.selectTarget("tv")
        server.awaitRequest()
        assertEquals("tv", c.currentTargetId)
        assertEquals("tv", c.persistableExtras()[MediaServerController.EXTRA_SESSION_ID])

        noContent()
        c.send(RemoteKey.SELECT)
        assertEquals("/Sessions/tv/Command", server.awaitRequest().path())

        json(sessions)
        expectFailure<RemoteException> { c.selectTarget("dlna") }
        assertEquals("tv", c.currentTargetId)

        // Persisté puis relu : la session imposée est reprise sans nouvelle sélection.
        val restored = controller(extras = c.persistableExtras())
        assertEquals("tv", restored.currentTargetId)
    }

    @Test
    fun `controller never exposes the token`() {
        val c = controller(extras = mapOf("token" to "secret-tok", "userId" to "u1", "password" to "pw"))
        assertFalse(c.toString().contains("secret-tok"))
        assertFalse(c.toString().contains("pw"))
    }
}
