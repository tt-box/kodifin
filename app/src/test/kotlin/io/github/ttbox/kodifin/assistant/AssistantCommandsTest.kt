package io.github.ttbox.kodifin.assistant

import io.github.ttbox.kodifin.assistant.AssistantException.Kind
import io.github.ttbox.kodifin.connection.DeviceOptions
import io.github.ttbox.kodifin.connection.NetworkInfo
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.MediaEntry
import io.github.ttbox.kodifin.model.MediaKind
import io.github.ttbox.kodifin.model.MediaSection
import io.github.ttbox.kodifin.model.PersistsCredentials
import io.github.ttbox.kodifin.model.PlaybackState
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.SupportsLibrary
import io.github.ttbox.kodifin.model.SupportsSearch
import io.github.ttbox.kodifin.model.SupportsSeekStep
import io.github.ttbox.kodifin.model.SupportsTransferOut
import io.github.ttbox.kodifin.model.TransferableMedia
import io.github.ttbox.kodifin.model.UnsupportedAction
import io.github.ttbox.kodifin.model.UnsupportedActionException
import io.github.ttbox.kodifin.ui.remote.RemoteDependencies
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AssistantCommandsTest {
    private val salon = Device("s", "TV du salon", DeviceKind.KODI, "10.0.0.2")
    private val chambre = Device("c", "Chromecast chambre", DeviceKind.CHROMECAST, "10.0.0.3")
    private val serveur = Device("j", "Serveur", DeviceKind.JELLYFIN, "10.0.0.4")

    private open class Ctrl(
        override val device: Device,
        override val supportedKeys: Set<RemoteKey> = RemoteKey.entries.toSet(),
        override val capabilities: Set<Capability> = setOf(Capability.VOLUME, Capability.SEEK, Capability.NOW_PLAYING),
        var state: PlaybackState? = PlaybackState(title = "Film", isPlaying = true, positionMs = 30_000, durationMs = 60_000, volumePercent = 40),
    ) : RemoteController {
        val calls = mutableListOf<String>()
        var connected = false
        var failConnect: Exception? = null
        var failSend: Exception? = null
        override suspend fun connect() {
            failConnect?.let { throw it }
            connected = true
        }
        override suspend fun disconnect() { calls += "disconnect" }
        override suspend fun send(key: RemoteKey) {
            failSend?.let { throw it }
            calls += "key:$key"
        }
        override suspend fun setVolume(percent: Int) { calls += "volume:$percent" }
        override suspend fun seekTo(positionMs: Long) { calls += "seekTo:$positionMs" }
        override suspend fun playUrl(url: String, title: String?) { calls += "playUrl:$url" }
        override fun playbackState(): Flow<PlaybackState> = state?.let { flowOf(it) } ?: emptyFlow()
    }

    private class Library(device: Device, val results: List<MediaEntry>) :
        Ctrl(device), SupportsSearch, SupportsLibrary, SupportsSeekStep, SupportsTransferOut, PersistsCredentials {
        var media: TransferableMedia? = TransferableMedia("http://srv/film.mkv", "Film", positionMs = 1_000)
        override val searchKinds = setOf(MediaKind.MOVIE)
        override suspend fun search(query: String, kinds: Set<MediaKind>, limit: Int): List<MediaEntry> {
            calls += "search:$query"
            return results
        }
        override suspend fun sections(): List<MediaSection> = emptyList()
        override suspend fun browse(parentId: String, offset: Int, limit: Int): List<MediaEntry> = emptyList()
        override suspend fun play(entryId: String) { calls += "play:$entryId" }
        override suspend fun enqueue(entryId: String, next: Boolean) = Unit
        override suspend fun seekBy(deltaMs: Long) { calls += "seekBy:$deltaMs" }
        override suspend fun currentMedia() = media
        override fun persistableExtras() = mapOf("token" to "t1")
    }

    private inner class Deps(
        val devices: List<Device>,
        override val network: NetworkInfo? = null,
        val make: (Device) -> Ctrl,
    ) : RemoteDependencies {
        val created = mutableMapOf<String, Ctrl>()
        val merged = mutableListOf<Map<String, String>>()
        override suspend fun loadDevice(id: String) = devices.firstOrNull { it.id == id }
        override suspend fun createController(device: Device): RemoteController = make(device).also { created[device.id] = it }
        override suspend fun saveDevice(device: Device) = Unit
        override suspend fun mergeExtras(connected: Device, changed: Map<String, String>, removed: Set<String>) {
            merged += changed
        }
        override val backgroundScope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined)
        override suspend fun allDevices() = devices
    }

    private fun commands(deps: Deps, enabled: Boolean = true) =
        AssistantCommands(enabled = { enabled }, deps = deps, io = Dispatchers.Unconfined, stateTimeoutMs = 100)

    private fun assertFails(kind: Kind, block: suspend () -> Unit): String {
        try {
            runBlocking { block() }
        } catch (e: AssistantException) {
            assertEquals(e.message, kind, e.kind)
            return e.message.orEmpty()
        }
        fail("AssistantException $kind attendue")
        error("inaccessible")
    }

    @Test
    fun `desactive par defaut, aucune connexion`() {
        val deps = Deps(listOf(salon)) { Ctrl(it) }
        val c = commands(deps, enabled = false)
        assertFails(Kind.DISABLED) { c.devices() }
        assertFails(Kind.DISABLED) { c.playback("PAUSE", null) }
        assertFails(Kind.DISABLED) { c.transferPlayback("TV", null) }
        assertTrue(deps.created.isEmpty())
    }

    private class Wifi(val wifi: Boolean, val ssid: String?) : NetworkInfo {
        override fun isWifiConnected() = wifi
        override fun currentSsid() = ssid
        override fun canReadSsid() = true
    }

    @Test
    fun `restriction reseau de l'appareil respectee, aucune connexion hors reseau autorise`() {
        val maison = salon.copy(extras = mapOf(DeviceOptions.WIFI_SSIDS to "Maison"))
        val ailleurs = Deps(listOf(maison, serveur), network = Wifi(true, "Bureau")) { if (it.id == serveur.id) Library(it, emptyList()) else Ctrl(it) }
        val c = commands(ailleurs)
        assertTrue(assertFails(Kind.DEVICE_ERROR) { c.playback("STOP", "salon") }.contains("réseaux Wi-Fi autorisés"))
        assertFails(Kind.DEVICE_ERROR) { c.transferPlayback("salon", "serveur") }
        assertTrue(ailleurs.created.keys.none { it == maison.id })
        val mobile = Deps(listOf(maison), network = Wifi(false, null)) { Ctrl(it) }
        assertFails(Kind.DEVICE_ERROR) { commands(mobile).playback("STOP", null) }
        assertTrue(mobile.created.isEmpty())
        val chezMoi = Deps(listOf(maison), network = Wifi(true, "Maison")) { Ctrl(it) }
        runBlocking { assertEquals("Lecture arrêtée sur TV du salon.", commands(chezMoi).playback("STOP", null)) }
    }

    @Test
    fun `liste des appareils sans adresse`() = runBlocking<Unit> {
        val c = commands(Deps(listOf(salon, chambre)) { Ctrl(it) })
        assertEquals(listOf(AssistantDevice("TV du salon", "Kodi"), AssistantDevice("Chromecast chambre", "Chromecast")), c.devices())
    }

    @Test
    fun `adresse retiree des noms par defaut, doublons numerotes`() = runBlocking<Unit> {
        val roku1 = Device("r1", "Roku 192.168.1.20", DeviceKind.ROKU, "192.168.1.20")
        val roku2 = Device("r2", "Roku 192.168.1.21", DeviceKind.ROKU, "192.168.1.21")
        val tv = Device("t", "Android TV (fe80::1)", DeviceKind.FIRE_TV, "fe80::1")
        val renumbered = Device("k", "Kodi 10.0.0.9", DeviceKind.KODI, "bragi.lan")
        val bare = Device("u", "10.0.0.8", DeviceKind.CHROMECAST, "10.0.0.8")
        val named = Device("n", "Salon", DeviceKind.KODI, "salon")
        val deps = Deps(listOf(roku1, roku2, tv, renumbered, bare, named)) { Ctrl(it) }
        val c = commands(deps)
        assertEquals(listOf("Roku 1", "Roku 2", "Android TV", "Kodi", "Chromecast", "Salon"), c.devices().map { it.name })
        // Le nom donné à l'assistant désigne le bon appareil, et les réponses le reprennent.
        assertEquals("Lecture arrêtée sur Roku 2.", c.playback("STOP", "Roku 2"))
        assertEquals(setOf("r2"), deps.created.keys)
        assertTrue("192.168" !in assertFails(Kind.INVALID_ARGUMENT) { c.playback("STOP", null) })
        val taken = withAssistantNames(listOf(roku1, roku2, roku1.copy(id = "r3", name = "Roku 1")))
        assertEquals(listOf("Roku 2", "Roku 3", "Roku 1"), taken.map { it.name })
    }

    @Test
    fun `refus reseau de la destination sans adresse`() {
        val target = Device("r", "Roku 10.0.0.7", DeviceKind.ROKU, "10.0.0.7", extras = mapOf(DeviceOptions.WIFI_SSIDS to "Maison"))
        val deps = Deps(listOf(serveur, target), network = Wifi(true, "Bureau")) { if (it.id == "j") Library(it, emptyList()) else Ctrl(it) }
        val message = assertFails(Kind.DEVICE_ERROR) { commands(deps).transferPlayback("roku", null) }
        assertTrue(message, message.startsWith("Roku n'est pilotable"))
    }

    @Test
    fun `choix de l'appareil par nom, nature ou unicite`() {
        val all = listOf(salon, chambre, serveur)
        assertEquals(salon, AssistantCommands.resolve(all, "tv du salon"))
        assertEquals(salon, AssistantCommands.resolve(all, "Salon"))
        assertEquals(salon, AssistantCommands.resolve(all, "la TV du salon s'il te plaît"))
        assertEquals(chambre, AssistantCommands.resolve(all, "chromecast"))
        assertEquals(serveur, AssistantCommands.resolve(all, "jellyfin"))
        assertEquals(salon, AssistantCommands.resolve(listOf(salon), null))
        assertEquals(salon, AssistantCommands.resolve(listOf(salon), " "))
        assertTrue(assertFails(Kind.INVALID_ARGUMENT) { AssistantCommands.resolve(all, null) }.contains("TV du salon"))
        assertFails(Kind.NOT_FOUND) { AssistantCommands.resolve(all, "cuisine") }
        assertFails(Kind.NOT_FOUND) { AssistantCommands.resolve(emptyList(), "tv") }
        val deux = listOf(salon, salon.copy(id = "s2", name = "TV du salon haut"))
        assertFails(Kind.INVALID_ARGUMENT) { AssistantCommands.resolve(deux, "salon") }
    }

    @Test
    fun `pause et reprise selon l'etat, puis deconnexion`() = runBlocking<Unit> {
        val deps = Deps(listOf(salon)) { Ctrl(it) }
        val c = commands(deps)
        assertTrue(c.playback("resume", null).contains("déjà en cours"))
        assertEquals("Lecture mise en pause sur TV du salon.", c.playback("PAUSE", null))
        assertEquals(listOf("key:PLAY_PAUSE", "disconnect"), deps.created.getValue("s").calls)
        assertEquals("Lecture arrêtée sur TV du salon.", c.playback("STOP", "salon"))
        assertEquals("Élément suivant sur TV du salon.", c.playback("NEXT", null))
        assertEquals("Élément précédent sur TV du salon.", c.playback("PREVIOUS", null))
        assertFails(Kind.INVALID_ARGUMENT) { c.playback("REWIND", null) }
        // État illisible : aucune bascule à l'aveugle.
        val unreadable = Deps(listOf(salon)) { Ctrl(it, state = null) }
        assertFails(Kind.DEVICE_ERROR) { commands(unreadable).playback("RESUME", null) }
        assertFails(Kind.DEVICE_ERROR) { commands(unreadable).playback("PAUSE", null) }
        assertEquals(listOf("disconnect"), unreadable.created.getValue("s").calls)
        // Appareil qui ne publie jamais son état : la bascule est envoyée, sans affirmer son effet.
        val stateless = Deps(listOf(salon)) { Ctrl(it, capabilities = emptySet(), state = null) }
        assertTrue(commands(stateless).playback("PAUSE", null).contains("ne publie pas son état"))
        assertTrue("key:PLAY_PAUSE" in stateless.created.getValue("s").calls)
        val paused = Deps(listOf(salon)) { Ctrl(it, state = PlaybackState(isPlaying = false)) }
        assertTrue(commands(paused).playback("PAUSE", null).contains("déjà en pause"))
        val noKey = Deps(listOf(salon)) { Ctrl(it, supportedKeys = emptySet()) }
        assertFails(Kind.NOT_SUPPORTED) { commands(noKey).playback("PAUSE", null) }
    }

    @Test
    fun `touches de navigation repetees et bornees`() = runBlocking<Unit> {
        val deps = Deps(listOf(salon)) { Ctrl(it) }
        val c = commands(deps)
        assertEquals("Touche DOWN envoyée à TV du salon (3 fois).", c.navigate("down", 3, null))
        assertEquals("Touche HOME envoyée à TV du salon.", c.navigate("HOME", 0, null))
        c.navigate("UP", 99, null)
        assertEquals(10, deps.created.getValue("s").calls.count { it == "key:UP" })
        assertFails(Kind.INVALID_ARGUMENT) { c.navigate("PLAY_PAUSE", 1, null) }
        val noKey = Deps(listOf(salon)) { Ctrl(it, supportedKeys = setOf(RemoteKey.UP)) }
        assertFails(Kind.NOT_SUPPORTED) { commands(noKey).navigate("DOWN", 1, null) }
    }

    @Test
    fun `volume absolu et par pas`() = runBlocking<Unit> {
        val deps = Deps(listOf(salon)) { Ctrl(it) }
        val c = commands(deps)
        assertEquals("Volume de TV du salon réglé à 30 %.", c.setVolume(30, null))
        assertFails(Kind.INVALID_ARGUMENT) { c.setVolume(150, null) }
        assertEquals("Volume de TV du salon monté.", c.adjustVolume("up", 2, null))
        assertEquals("Volume de TV du salon baissé.", c.adjustVolume("DOWN", 0, null))
        assertEquals("Son de TV du salon coupé ou rétabli.", c.adjustVolume("MUTE", 0, null))
        assertFails(Kind.INVALID_ARGUMENT) { c.adjustVolume("LOUDER", 1, null) }
        // Sans touches volume (UPnP) : pas de 5 % depuis le volume connu.
        val upnp = Deps(listOf(salon)) { Ctrl(it, supportedKeys = emptySet()) }
        assertEquals("Volume de TV du salon réglé à 50 %.", commands(upnp).adjustVolume("UP", 2, null))
        assertEquals("Volume de TV du salon réglé à 0 %.", commands(upnp).adjustVolume("DOWN", 10, null))
        assertFails(Kind.NOT_SUPPORTED) { commands(upnp).adjustVolume("MUTE", 1, null) }
        val mute = Deps(listOf(salon)) { Ctrl(it, supportedKeys = emptySet(), capabilities = emptySet()) }
        assertFails(Kind.NOT_SUPPORTED) { commands(mute).setVolume(10, null) }
        assertFails(Kind.NOT_SUPPORTED) { commands(mute).adjustVolume("UP", 1, null) }
    }

    @Test
    fun `saut, pas natif, position, touches`() = runBlocking<Unit> {
        val lib = Deps(listOf(salon)) { Library(it, emptyList()) }
        assertEquals("Avance de 30 s sur TV du salon.", commands(lib).seek(30, null))
        assertTrue("seekBy:30000" in lib.created.getValue("s").calls)

        val pos = Deps(listOf(salon)) { Ctrl(it) }
        assertEquals("Recul de 60 s sur TV du salon.", commands(pos).seek(-60, null))
        assertTrue("seekTo:0" in pos.created.getValue("s").calls)

        val keys = Deps(listOf(salon)) { Ctrl(it, capabilities = emptySet()) }
        assertTrue(commands(keys).seek(10, null).startsWith("Avance rapide"))
        assertTrue(commands(keys).seek(-10, null).startsWith("Retour rapide"))
        assertFails(Kind.INVALID_ARGUMENT) { commands(keys).seek(0, null) }
        val none = Deps(listOf(salon)) { Ctrl(it, supportedKeys = emptySet(), capabilities = emptySet()) }
        assertFails(Kind.NOT_SUPPORTED) { commands(none).seek(10, null) }
    }

    @Test
    fun `lecture d'un titre`() = runBlocking<Unit> {
        val film = MediaEntry("m1", "Inception")
        val one = Deps(listOf(serveur)) { Library(it, listOf(film)) }
        assertEquals("Lecture de « Inception » sur Serveur.", commands(one).playMedia("inception", null))
        assertTrue("play:m1" in one.created.getValue("j").calls)
        // Jeton obtenu à la connexion : enregistré.
        assertEquals(listOf(mapOf("token" to "t1")), one.merged)

        val many = Deps(listOf(serveur)) { Library(it, listOf(MediaEntry("1", "Dark City"), MediaEntry("2", "Dark Knight"))) }
        assertTrue(assertFails(Kind.INVALID_ARGUMENT) { commands(many).playMedia("dark", null) }.contains("Dark Knight"))
        val none = Deps(listOf(serveur)) { Library(it, emptyList()) }
        assertFails(Kind.NOT_FOUND) { commands(none).playMedia("dark", null) }
        val remakes = Deps(listOf(serveur)) { Library(it, listOf(MediaEntry("1", "Dune", year = 1984), MediaEntry("2", "Dune", year = 2021))) }
        val choices = assertFails(Kind.INVALID_ARGUMENT) { commands(remakes).playMedia("dune", null) }
        assertTrue(choices, "« Dune » (1984), « Dune » (2021)" in choices)
        assertTrue(remakes.created.getValue("j").calls.none { it.startsWith("play:") })
        assertFails(Kind.INVALID_ARGUMENT) { commands(none).playMedia(" ", null) }
        assertFails(Kind.NOT_SUPPORTED) { commands(Deps(listOf(salon)) { Ctrl(it) }).playMedia("dark", null) }
    }

    @Test
    fun `etat de lecture`() = runBlocking<Unit> {
        val c = commands(Deps(listOf(salon)) { Ctrl(it) })
        assertEquals(AssistantNowPlaying("TV du salon", "Film", true, 30, 60, 40), c.nowPlaying(null))
        val idle = commands(Deps(listOf(salon)) { Ctrl(it, state = PlaybackState()) })
        assertEquals(AssistantNowPlaying("TV du salon", null, false, 0, 0, null), idle.nowPlaying("salon"))
        val unreadable = commands(Deps(listOf(salon)) { Ctrl(it, state = null) })
        assertFails(Kind.DEVICE_ERROR) { unreadable.nowPlaying("salon") }
        val stateless = commands(Deps(listOf(salon)) { Ctrl(it, capabilities = emptySet(), state = null) })
        assertFails(Kind.NOT_SUPPORTED) { stateless.nowPlaying("salon") }
    }

    @Test
    fun `titre qui ressemble a une adresse jamais transmis`() = runBlocking<Unit> {
        val leaking = "stream.mkv?static=true&ApiKey=SECRET"
        val c = commands(Deps(listOf(salon)) { Ctrl(it, state = PlaybackState(title = leaking, isPlaying = true)) })
        assertEquals(null, c.nowPlaying(null).title)
        val deps = Deps(listOf(serveur, chambre)) {
            if (it.id == "j") Library(it, emptyList()).apply { media = TransferableMedia("http://srv/film.mkv", leaking) } else Ctrl(it)
        }
        assertEquals("Lecture transférée de Serveur vers Chromecast chambre.", commands(deps).transferPlayback("chambre", null))
        listOf("http://nas/film.mkv", "vfs/smb%3a%2f%2fnas%2ffilm.mkv", "192.168.1.20:8096/film", "film.mkv#token=x")
            .forEach { assertEquals(it, null, safeTitle(it)) }
        listOf("Film", "Qui a tué Harry ?", "Fast & Furious", "9.1.1 : épisode 2", "Vol. #3").forEach { assertEquals(it, safeTitle(it)) }
    }

    @Test
    fun `transfert de lecture vers un autre appareil`() = runBlocking<Unit> {
        val deps = Deps(listOf(serveur, chambre)) { if (it.id == "j") Library(it, emptyList()) else Ctrl(it) }
        val msg = commands(deps).transferPlayback("chambre", null)
        assertEquals("Lecture de « Film » transférée de Serveur vers Chromecast chambre.", msg)
        assertTrue("playUrl:http://srv/film.mkv" in deps.created.getValue("c").calls)
        // Chromecast laissé connecté ; source arrêtée puis déconnectée.
        assertTrue("disconnect" !in deps.created.getValue("c").calls)
        assertEquals(listOf("key:STOP", "disconnect"), deps.created.getValue("j").calls)
    }

    @Test
    fun `echec de la destination attribue a la destination, source non arretee`() {
        fun deps(error: Exception) = Deps(listOf(serveur, chambre)) {
            if (it.id == "j") Library(it, emptyList()) else Ctrl(it).apply { failConnect = error }
        }
        val down = deps(java.io.IOException("10.9.8.7 injoignable"))
        val message = assertFails(Kind.DEVICE_ERROR) { commands(down).transferPlayback("chambre", null) }
        assertTrue(message, message.startsWith("Transfert vers Chromecast chambre impossible"))
        assertTrue("10.9.8.7" !in message)
        assertTrue("key:STOP" !in down.created.getValue("j").calls)
        val unsupported = deps(UnsupportedActionException(UnsupportedAction.Volume, DeviceKind.CHROMECAST))
        assertTrue(assertFails(Kind.NOT_SUPPORTED) { commands(unsupported).transferPlayback("chambre", null) }.startsWith("Chromecast chambre"))
    }

    @Test
    fun `arret rate de la source signale, annulation propagee`() {
        fun deps(error: Exception) = Deps(listOf(serveur, chambre)) {
            if (it.id == "j") Library(it, emptyList()).apply { failSend = error } else Ctrl(it)
        }
        val message = runBlocking { commands(deps(java.io.IOException("10.9.8.7"))).transferPlayback("chambre", null) }
        assertTrue(message, message.contains("transférée de Serveur vers Chromecast chambre"))
        assertTrue(message, message.contains("n'a pas pu être arrêtée sur Serveur"))
        assertTrue("10.9.8.7" !in message)
        assertThrows(CancellationException::class.java) {
            runBlocking { commands(deps(CancellationException("abandon"))).transferPlayback("chambre", null) }
        }
    }

    @Test
    fun `transfert refuse pour un media dont l'adresse porte un secret`() {
        val deps = Deps(listOf(serveur, chambre)) {
            if (it.id == "j") Library(it, emptyList()).apply { media = TransferableMedia("http://srv/film.mkv?api_key=jeton", "Film") } else Ctrl(it)
        }
        val message = assertFails(Kind.NOT_SUPPORTED) { commands(deps).transferPlayback("chambre", null) }
        assertTrue(message.contains("application"))
        assertTrue("jeton" !in message && "srv" !in message)
        // Rien n'est envoyé à la destination, et la source continue sa lecture.
        assertTrue(deps.created["c"]?.calls.orEmpty().none { it.startsWith("playUrl") })
        assertTrue("key:STOP" !in deps.created.getValue("j").calls)
    }

    @Test
    fun `transfert refuse`() {
        val three = Deps(listOf(serveur, chambre, salon)) { if (it.id == "j") Library(it, emptyList()) else Ctrl(it) }
        assertTrue(assertFails(Kind.INVALID_ARGUMENT) { commands(three).transferPlayback("chambre", null) }.contains("Serveur"))
        assertFails(Kind.INVALID_ARGUMENT) { commands(three).transferPlayback("chambre", "chromecast") }
        assertFails(Kind.INVALID_ARGUMENT) { commands(three).transferPlayback(" ", null) }
        // Jellyfin ne lit pas d'adresse.
        assertFails(Kind.NOT_SUPPORTED) { commands(three).transferPlayback("Serveur", "salon") }
        // Source sans transfert sortant.
        assertFails(Kind.NOT_SUPPORTED) { commands(three).transferPlayback("chambre", "salon") }
        val idle = Deps(listOf(serveur, chambre)) { if (it.id == "j") Library(it, emptyList()).apply { media = null } else Ctrl(it) }
        assertFails(Kind.NOT_FOUND) { commands(idle).transferPlayback("chambre", "serveur") }
    }

    @Test
    fun `erreurs de connexion et de commande traduites`() {
        // Raisons génériques uniquement : le message de l'exception (adresse, hôte…) n'est jamais repris.
        val down = Deps(listOf(salon)) { Ctrl(it).apply { failConnect = java.io.IOException("10.9.8.7 injoignable") } }
        val downMessage = assertFails(Kind.DEVICE_ERROR) { commands(down).playback("STOP", null) }
        assertTrue(downMessage.startsWith("Connexion à "))
        assertTrue("10.9.8.7" !in downMessage)
        val refused = Deps(listOf(salon)) { Ctrl(it).apply { failSend = IllegalStateException("secret 10.9.8.7") } }
        val refusedMessage = assertFails(Kind.DEVICE_ERROR) { commands(refused).playback("STOP", null) }
        assertTrue(refusedMessage.contains("a refusé la commande"))
        assertTrue("10.9.8.7" !in refusedMessage)
        val unsupported = Deps(listOf(salon)) {
            Ctrl(it).apply { failSend = UnsupportedActionException(UnsupportedAction.Key(RemoteKey.STOP), DeviceKind.KODI) }
        }
        assertFails(Kind.NOT_SUPPORTED) { commands(unsupported).playback("STOP", null) }
    }
}
