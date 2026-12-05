package io.github.ttbox.kodifin.ui.remote

import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.MediaEntry
import io.github.ttbox.kodifin.model.MediaKind
import io.github.ttbox.kodifin.model.MediaSection
import io.github.ttbox.kodifin.model.PlaybackState
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.SupportsChapters
import io.github.ttbox.kodifin.model.SupportsLibrary
import io.github.ttbox.kodifin.model.SupportsSearch
import io.github.ttbox.kodifin.model.SupportsSeekStep
import io.github.ttbox.kodifin.text.UiText
import io.github.ttbox.kodifin.voice.OnDeviceStatus
import io.github.ttbox.kodifin.voice.SpeechRecognizerPort
import io.github.ttbox.kodifin.voice.VoiceAvailability
import io.github.ttbox.kodifin.voice.VoiceCommand
import io.github.ttbox.kodifin.voice.VoiceEngine
import io.github.ttbox.kodifin.voice.VoiceError
import io.github.ttbox.kodifin.voice.VoiceEvent
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceFeatureTest {
    private val dispatcher = StandardTestDispatcher()
    private val device = Device("k", "Salon", DeviceKind.KODI, "10.0.0.2")

    private class Ctrl(
        override val device: Device,
        override val supportedKeys: Set<RemoteKey> = RemoteKey.entries.toSet(),
        override val capabilities: Set<Capability> = setOf(Capability.VOLUME, Capability.SEEK),
        val results: List<MediaEntry> = emptyList(),
    ) : RemoteController, SupportsSeekStep, SupportsSearch, SupportsLibrary, SupportsChapters {
        val calls = mutableListOf<String>()
        override suspend fun send(key: RemoteKey) { calls += "key:$key" }
        override suspend fun setVolume(percent: Int) { calls += "volume:$percent" }
        override suspend fun seekTo(positionMs: Long) { calls += "seekTo:$positionMs" }
        override suspend fun seekBy(deltaMs: Long) { calls += "seekBy:$deltaMs" }
        override val searchKinds: Set<MediaKind> = setOf(MediaKind.MOVIE)
        override suspend fun search(query: String, kinds: Set<MediaKind>, limit: Int): List<MediaEntry> {
            calls += "search:$query"
            return results
        }
        override suspend fun sections(): List<MediaSection> = emptyList()
        override suspend fun browse(parentId: String, offset: Int, limit: Int): List<MediaEntry> = emptyList()
        override suspend fun play(entryId: String) { calls += "play:$entryId" }
        override suspend fun enqueue(entryId: String, next: Boolean) = Unit
        override suspend fun nextChapter() { calls += "nextChapter" }
        override suspend fun previousChapter() { calls += "previousChapter" }
    }

    private class Port(
        var availability: VoiceAvailability = VoiceAvailability(OnDeviceStatus.READY, cloudAvailable = true),
        var events: () -> Flow<VoiceEvent> = { flow {} },
    ) : SpeechRecognizerPort {
        val engines = mutableListOf<VoiceEngine>()
        var packRequests = 0
        override suspend fun availability(language: String) = availability
        override fun listen(language: String, engine: VoiceEngine): Flow<VoiceEvent> {
            engines += engine
            return events()
        }
        override fun requestLanguagePack(language: String) { packRequests++ }
    }

    private class Env(
        val state: MutableStateFlow<RemoteUiState>,
        val messages: Channel<UiText>,
        val ctrl: Ctrl,
        val port: Port,
        val voice: VoiceFeature,
    ) {
        fun drain(): List<UiText> = generateSequence { messages.tryReceive().getOrNull() }.toList()
    }

    private val allFeatures = RemoteFeatures(seekStep = true, search = true, library = true, chapters = true)

    private fun TestScope.env(
        ctrl: Ctrl = Ctrl(device),
        port: Port = Port(),
        playback: PlaybackState? = PlaybackState(isPlaying = true, positionMs = 10_000, durationMs = 60_000, volumePercent = 40),
        features: RemoteFeatures = allFeatures,
        connected: Boolean = true,
    ): Env {
        val state = MutableStateFlow(
            RemoteUiState(
                connected = connected, supportedKeys = ctrl.supportedKeys, capabilities = ctrl.capabilities,
                playback = playback, features = features,
            ),
        )
        val messages = Channel<UiText>(Channel.UNLIMITED)
        val session = RemoteSession(state, messages, backgroundScope, dispatcher) { ctrl }
        val search = SearchFeature(session, 0)
        lateinit var voice: VoiceFeature
        val playEntry: (MediaEntry) -> Unit = { e -> session.runOn<SupportsLibrary> { it.play(e.id) } }
        voice = VoiceFeature(session, port, search, playEntry)
        return Env(state, messages, ctrl, port, voice)
    }

    private fun Port.saying(vararg alternatives: String) = apply {
        events = { flow { emit(VoiceEvent.Ready); emit(VoiceEvent.Result(alternatives.toList())) } }
    }

    private fun done(label: UiText) = UiText.Res(R.string.voice_done, label)

    @Test
    fun `ecoute locale puis commande executee`() = runTest(dispatcher) {
        val e = env(port = Port().saying("monte le son"))
        e.voice.start(allowCloud = false)
        assertTrue(e.state.value.voice.listening)
        runCurrent()
        assertEquals(listOf(VoiceEngine.ON_DEVICE), e.port.engines)
        assertEquals(listOf("key:VOLUME_UP"), e.ctrl.calls)
        assertEquals(listOf(done(UiText.Res(R.string.remote_key_volume_up))), e.drain())
        assertEquals(VoiceState(), e.state.value.voice)
    }

    @Test
    fun `transcription partielle et moteur affiches, arret manuel`() = runTest(dispatcher) {
        val events = Channel<VoiceEvent>(Channel.UNLIMITED)
        val e = env(port = Port(VoiceAvailability(OnDeviceStatus.UNSUPPORTED, true), { events.receiveAsFlow() }))
        e.voice.start(allowCloud = true)
        events.send(VoiceEvent.Partial("monte"))
        runCurrent()
        assertEquals(VoiceState(listening = true, engine = VoiceEngine.CLOUD, partial = "monte"), e.state.value.voice)
        e.voice.toggle(allowCloud = true)
        runCurrent()
        assertFalse(e.state.value.voice.listening)
        assertTrue(e.ctrl.calls.isEmpty())
    }

    @Test
    fun `toggle demarre l'ecoute et un second start est ignore`() = runTest(dispatcher) {
        val events = Channel<VoiceEvent>(Channel.UNLIMITED)
        val e = env(port = Port(events = { events.receiveAsFlow() }))
        e.voice.toggle(allowCloud = false)
        e.voice.start(allowCloud = false)
        runCurrent()
        assertEquals(1, e.port.engines.size)
        e.voice.stop()
    }

    @Test
    fun `cloud refuse sans autorisation`() = runTest(dispatcher) {
        val e = env(port = Port(VoiceAvailability(OnDeviceStatus.UNSUPPORTED, cloudAvailable = true)))
        e.voice.start(allowCloud = false)
        runCurrent()
        assertTrue(e.port.engines.isEmpty())
        assertEquals(listOf(UiText.Res(R.string.voice_no_local_cloud_disabled)), e.drain())
        assertFalse(e.state.value.voice.listening)
    }

    @Test
    fun `pack de langue absent, telechargement demande`() = runTest(dispatcher) {
        val e = env(port = Port(VoiceAvailability(OnDeviceStatus.NEEDS_DOWNLOAD, cloudAvailable = false)))
        e.voice.start(allowCloud = true)
        runCurrent()
        assertEquals(1, e.port.packRequests)
        assertEquals(listOf(UiText.Res(R.string.voice_needs_language_pack)), e.drain())
    }

    @Test
    fun `aucun moteur`() = runTest(dispatcher) {
        val e = env(port = Port(VoiceAvailability(OnDeviceStatus.UNSUPPORTED, cloudAvailable = false)))
        e.voice.start(allowCloud = true)
        runCurrent()
        assertEquals(listOf(UiText.Res(R.string.voice_no_recognizer)), e.drain())
    }

    @Test
    fun `erreurs de reconnaissance`() = runTest(dispatcher) {
        val port = Port()
        val e = env(port = port)
        for (error in VoiceError.entries) {
            port.events = { flow { emit(VoiceEvent.Error(error)) } }
            e.voice.start(allowCloud = false)
            runCurrent()
        }
        assertEquals(VoiceError.entries.map { it.text }, e.drain())
        port.events = { flow { throw IllegalStateException("moteur") } }
        e.voice.start(allowCloud = false)
        runCurrent()
        assertEquals(listOf(VoiceError.OTHER.text), e.drain())
        assertFalse(e.state.value.voice.listening)
    }

    @Test
    fun `non connecte`() = runTest(dispatcher) {
        val e = env(connected = false)
        e.voice.start(allowCloud = false)
        runCurrent()
        assertTrue(e.port.engines.isEmpty())
        assertEquals(listOf(UiText.Res(R.string.remote_not_connected)), e.drain())
    }

    @Test
    fun `premiere alternative comprise, sinon message`() = runTest(dispatcher) {
        val e = env()
        e.voice.handle(listOf("bla bla", "pause"))
        runCurrent()
        assertEquals(listOf("key:PLAY_PAUSE"), e.ctrl.calls)
        e.drain()
        e.voice.handle(listOf("bonjour", "salut"))
        e.voice.handle(emptyList())
        assertEquals(
            listOf(UiText.Res(R.string.voice_not_understood, "bonjour"), UiText.Res(R.string.voice_not_understood, "")),
            e.drain(),
        )
        e.voice.execute(VoiceCommand.Unknown("x"))
        assertEquals(listOf(UiText.Res(R.string.voice_not_understood, "x")), e.drain())
    }

    @Test
    fun `touche repetee et touche non prise en charge`() = runTest(dispatcher) {
        val e = env(ctrl = Ctrl(device, supportedKeys = setOf(RemoteKey.DOWN)))
        e.voice.execute(VoiceCommand.Key(RemoteKey.DOWN, 3))
        e.voice.execute(VoiceCommand.Key(RemoteKey.HOME))
        runCurrent()
        assertEquals(List(3) { "key:DOWN" }, e.ctrl.calls)
        assertEquals(
            listOf(
                UiText.Res(R.string.voice_unsupported, UiText.Res(R.string.remote_key_home)),
                done(UiText.Res(R.string.voice_repeat, UiText.Res(R.string.remote_key_down), 3)),
            ),
            e.drain(),
        )
    }

    @Test
    fun `volume sans touche, pas de 5 pour cent sur le volume connu`() = runTest(dispatcher) {
        val e = env(ctrl = Ctrl(device, supportedKeys = emptySet()))
        e.voice.execute(VoiceCommand.Key(RemoteKey.VOLUME_UP, 2))
        e.voice.execute(VoiceCommand.Key(RemoteKey.VOLUME_DOWN, 10))
        runCurrent()
        assertEquals(listOf("volume:50", "volume:0"), e.ctrl.calls)
        // Volume inconnu : refusé.
        val unknown = env(ctrl = Ctrl(device, supportedKeys = emptySet()), playback = null)
        unknown.voice.execute(VoiceCommand.Key(RemoteKey.VOLUME_UP))
        assertEquals(listOf(UiText.Res(R.string.voice_unsupported, UiText.Res(R.string.remote_key_volume_up))), unknown.drain())
    }

    @Test
    fun `pause et reprise selon l'etat de lecture`() = runTest(dispatcher) {
        val e = env()
        e.voice.execute(VoiceCommand.Resume)
        assertEquals(listOf(UiText.Res(R.string.voice_already_playing)), e.drain())
        e.voice.execute(VoiceCommand.Pause)
        runCurrent()
        assertEquals(listOf("key:PLAY_PAUSE"), e.ctrl.calls)

        val paused = env(playback = PlaybackState(isPlaying = false))
        paused.voice.execute(VoiceCommand.Pause)
        assertEquals(listOf(UiText.Res(R.string.voice_already_paused)), paused.drain())

        val noKey = env(ctrl = Ctrl(device, supportedKeys = emptySet()))
        noKey.voice.execute(VoiceCommand.Pause)
        assertEquals(listOf(UiText.Res(R.string.voice_unsupported, UiText.Res(R.string.remote_key_pause))), noKey.drain())
    }

    @Test
    fun `volume absolu`() = runTest(dispatcher) {
        val e = env()
        e.voice.execute(VoiceCommand.SetVolume(30))
        runCurrent()
        assertEquals(listOf("volume:30"), e.ctrl.calls)
        val noVolume = env(ctrl = Ctrl(device, capabilities = emptySet()))
        noVolume.voice.execute(VoiceCommand.SetVolume(30))
        assertEquals(listOf(UiText.Res(R.string.voice_unsupported, UiText.Res(R.string.voice_cmd_volume, 30))), noVolume.drain())
    }

    @Test
    fun `saut relatif, pas natif, position absolue, puis touches`() = runTest(dispatcher) {
        val step = env()
        step.voice.execute(VoiceCommand.Seek(30_000))
        runCurrent()
        assertEquals(listOf("seekBy:30000"), step.ctrl.calls)

        val absolute = env(features = RemoteFeatures())
        absolute.voice.execute(VoiceCommand.Seek(-60_000))
        absolute.voice.execute(VoiceCommand.Seek(120_000))
        runCurrent()
        assertEquals(listOf("seekTo:0", "seekTo:60000"), absolute.ctrl.calls)

        val keys = env(ctrl = Ctrl(device, capabilities = emptySet()), features = RemoteFeatures())
        keys.voice.execute(VoiceCommand.Seek(10_000))
        keys.voice.execute(VoiceCommand.Seek(-10_000))
        runCurrent()
        assertEquals(listOf("key:FAST_FORWARD", "key:REWIND"), keys.ctrl.calls)

        val none = env(ctrl = Ctrl(device, supportedKeys = emptySet(), capabilities = emptySet()), features = RemoteFeatures())
        none.voice.execute(VoiceCommand.Seek(10_000))
        assertEquals(listOf(UiText.Res(R.string.voice_unsupported, UiText.Res(R.string.voice_cmd_seek_forward, 10L))), none.drain())
    }

    @Test
    fun `chapitres et pistes selon les fonctions du controleur`() = runTest(dispatcher) {
        val e = env()
        e.voice.execute(VoiceCommand.NextChapter)
        e.voice.execute(VoiceCommand.PreviousChapter)
        runCurrent()
        assertEquals(listOf("nextChapter", "previousChapter"), e.ctrl.calls)
        e.drain()
        e.voice.execute(VoiceCommand.NextSubtitle)
        e.voice.execute(VoiceCommand.NextAudio)
        assertEquals(
            listOf(
                UiText.Res(R.string.voice_unsupported, UiText.Res(R.string.remote_subtitles_next)),
                UiText.Res(R.string.voice_unsupported, UiText.Res(R.string.remote_audio_next)),
            ),
            e.drain(),
        )
    }

    @Test
    fun `cherche ouvre la recherche`() = runTest(dispatcher) {
        val e = env()
        e.voice.execute(VoiceCommand.Search("Inception"))
        runCurrent()
        assertTrue(e.state.value.search.open)
        assertEquals("Inception", e.state.value.search.query)

        val noSearch = env(features = RemoteFeatures())
        noSearch.voice.execute(VoiceCommand.Search("Inception"))
        assertEquals(listOf(UiText.Res(R.string.voice_unsupported, UiText.Res(R.string.voice_cmd_search, "Inception"))), noSearch.drain())
    }

    @Test
    fun `lance, resultat evident lu directement, sinon recherche`() = runTest(dispatcher) {
        val film = MediaEntry("m1", "Inception")
        val e = env(ctrl = Ctrl(device, results = listOf(film)))
        e.voice.execute(VoiceCommand.Play("inception"))
        runCurrent()
        assertEquals(listOf("search:inception", "play:m1"), e.ctrl.calls)
        assertEquals(listOf(UiText.Res(R.string.voice_playing, "Inception")), e.drain())

        val ambiguous = env(ctrl = Ctrl(device, results = listOf(MediaEntry("1", "Dark City"), MediaEntry("2", "Dark Knight"))))
        ambiguous.voice.execute(VoiceCommand.Play("dark"))
        runCurrent()
        assertTrue(ambiguous.state.value.search.open)
        assertEquals("dark", ambiguous.state.value.search.query)

        val noSearch = env(features = RemoteFeatures())
        noSearch.voice.execute(VoiceCommand.Play("dark"))
        assertEquals(listOf(UiText.Res(R.string.voice_unsupported, UiText.Res(R.string.voice_cmd_play, "dark"))), noSearch.drain())
    }

    @Test
    fun `libelles de toutes les touches`() {
        RemoteKey.entries.forEach { assertTrue(it.labelRes != 0) }
        assertEquals(UiText.Res(R.string.remote_key_play), VoiceCommand.Resume.label)
        assertEquals(UiText.Res(R.string.voice_cmd_seek_back, 5L), VoiceCommand.Seek(-5_000).label)
        assertEquals(UiText.Res(R.string.voice_cmd_next_chapter), VoiceCommand.NextChapter.label)
        assertEquals(UiText.Res(R.string.voice_cmd_previous_chapter), VoiceCommand.PreviousChapter.label)
        assertEquals(UiText.Raw("x"), VoiceCommand.Unknown("x").label)
    }
}
