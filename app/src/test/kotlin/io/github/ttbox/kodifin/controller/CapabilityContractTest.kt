package io.github.ttbox.kodifin.controller

import io.github.ttbox.kodifin.data.DeviceRepository
import io.github.ttbox.kodifin.data.FakeSecretStore
import io.github.ttbox.kodifin.data.testStore
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.ControlFeature
import io.github.ttbox.kodifin.model.DeclaresAvailability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.model.MediaEntry
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.SupportsLibraryMaintenance
import io.github.ttbox.kodifin.model.SupportsQueue
import io.github.ttbox.kodifin.model.UnsupportedAction
import io.github.ttbox.kodifin.model.UnsupportedActionException
import io.github.ttbox.kodifin.testing.assertHonorsCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Contrat des capacités appliqué à chaque contrôleur produit par [ControllerFactory] : ce
 * qu'il annonce ne lève jamais « non pris en charge ». Les appareils pointent vers
 * 127.0.0.1:1, qui refuse aussitôt ; seules les erreurs « non pris en charge » comptent.
 * Le contrat couvre aussi les interfaces facultatives `Supports*` implémentées. Fire TV et
 * Chromecast (faux SDK via `CastPlatform`) sont couverts dans leur module.
 */
class CapabilityContractTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private val secrets = FakeSecretStore()
    private val http = OkHttpClient.Builder()
        .connectTimeout(1, TimeUnit.SECONDS)
        .readTimeout(1, TimeUnit.SECONDS)
        .build()

    private val platform = object : PlatformControllers {
        override fun fireTv(device: Device): RemoteController = error("hors périmètre")
        override fun cast(device: Device): RemoteController = error("hors périmètre")
    }

    @After
    fun tearDown() = scope.cancel()

    private fun factory() =
        ControllerFactory(http, DeviceRepository(testStore(scope, File(tmp.root, "c.preferences_pb")), secrets), secrets, platform)

    private fun device(kind: DeviceKind) = Device(
        id = "contrat-$kind",
        name = "Contrat",
        kind = kind,
        host = "127.0.0.1",
        port = 1,
        extras = when (kind) {
            DeviceKind.UPNP_RENDERER -> mapOf("location" to "http://127.0.0.1:1/description.xml")
            DeviceKind.JELLYFIN, DeviceKind.EMBY -> mapOf("token" to "t", "userId" to "u")
            DeviceKind.PLEX -> mapOf("token" to "t", "clientIdentifier" to "c")
            else -> emptyMap()
        },
    )

    private fun check(kind: DeviceKind) = runBlocking {
        assertHonorsCapabilities(factory().create(device(kind)))
    }

    @Test fun kodi() = check(DeviceKind.KODI)
    @Test fun jellyfin() = check(DeviceKind.JELLYFIN)
    @Test fun emby() = check(DeviceKind.EMBY)
    @Test fun plex() = check(DeviceKind.PLEX)
    @Test fun upnp() = check(DeviceKind.UPNP_RENDERER)
    @Test fun roku() = check(DeviceKind.ROKU)
    @Test fun airplay() = check(DeviceKind.AIRPLAY)

    /** Le contrat détecte bien une capacité annoncée mais absente. */
    @Test(expected = AssertionError::class)
    fun `contract catches an advertised but missing capability`() = runBlocking {
        assertHonorsCapabilities(object : RemoteController {
            override val device = device(DeviceKind.ROKU)
            override val capabilities = setOf(Capability.VOLUME)
            override val supportedKeys = emptySet<RemoteKey>()
            override suspend fun send(key: RemoteKey) = Unit
        })
    }

    /** Contrôleur minimal qui implémente la maintenance de bibliothèque et la file d'attente. */
    private open inner class Optional(
        private val cleanUnsupported: Boolean = false,
        private val playUnsupported: Boolean = false,
    ) : RemoteController, SupportsLibraryMaintenance, SupportsQueue {
        override val device = device(DeviceKind.KODI)
        override val capabilities = emptySet<Capability>()
        override val supportedKeys = emptySet<RemoteKey>()
        override suspend fun send(key: RemoteKey) = Unit
        override suspend fun scanLibrary() = Unit
        override suspend fun cleanLibrary() {
            if (cleanUnsupported) throw UnsupportedActionException(UnsupportedAction.CleanLibrary, device.kind)
        }
        override suspend fun queue() = emptyList<MediaEntry>()
        override suspend fun queuePosition(): Int? = null
        override suspend fun playQueueItem(index: Int) {
            // Refus lié au contenu (élément illisible) : toléré par le contrat.
            if (playUnsupported) throw UnsupportedActionException(UnsupportedAction.Play, device.kind)
        }
        override suspend fun removeQueueItem(index: Int) = Unit
        override suspend fun clearQueue() = Unit
    }

    /** Une interface facultative implémentée mais qui refuse « non pris en charge » est détectée. */
    @Test
    fun `contract checks optional interfaces`() = runBlocking {
        val error = assertFailsWith<AssertionError> { assertHonorsCapabilities(Optional(cleanUnsupported = true)) }
        assertTrue("SupportsLibraryMaintenance.cleanLibrary" in error.message.orEmpty())
    }

    /** Une fonction déclarée indisponible ([DeclaresAvailability]) est masquée, donc pas vérifiée. */
    @Test
    fun `feature declared unavailable is not checked`() = runBlocking {
        assertHonorsCapabilities(object : Optional(cleanUnsupported = true), DeclaresAvailability {
            override fun isAvailable(feature: ControlFeature) = feature != ControlFeature.CLEAN_LIBRARY
        })
    }

    /** Les refus liés au contenu (élément visé, média en cours) ne sont pas des manquements. */
    @Test
    fun `content dependent refusal is tolerated`() = runBlocking {
        assertHonorsCapabilities(Optional(playUnsupported = true))
    }

    /** Un manquement connu est toléré ; une exception devenue inutile fait échouer le contrat. */
    @Test
    fun `known gaps are tolerated and must stay necessary`() = runBlocking {
        val gap = setOf("SupportsLibraryMaintenance.cleanLibrary")
        assertHonorsCapabilities(Optional(cleanUnsupported = true), knownGaps = gap)
        val error = assertFailsWith<AssertionError> { assertHonorsCapabilities(Optional(), knownGaps = gap) }
        assertTrue("devenue inutile" in error.message.orEmpty())
    }
}
