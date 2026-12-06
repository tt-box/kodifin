package io.github.ttbox.kodifin.cast

import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.testing.assertHonorsCapabilities
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Contrat des capacités appliqué à [CastController] (y compris ses interfaces facultatives :
 * pistes, vitesse, modes, file, images, alimentation, transfert), le SDK Cast étant remplacé
 * par un faux [CastPlatform] : la route de l'appareil ouvre aussitôt une session.
 */
class CastCapabilityContractTest {
    private class Media : CastMediaPort {
        override val title: String? = "Film"
        override val isPlaying = true
        override val positionMs = 30_000L
        override val durationMs = 60_000L
        override suspend fun togglePlayback() = Unit
        override suspend fun stop() = Unit
        override suspend fun next() = Unit
        override suspend fun previous() = Unit
        override suspend fun seek(positionMs: Long) = Unit
        override suspend fun load(url: String, contentType: String, title: String, options: CastLoadOptions) = Unit
        override suspend fun setTextTrackStyle(style: CastSubtitleStyle) = Unit
    }

    private class Session(override val deviceId: String?, override val media: CastMediaPort?) : CastSessionPort {
        override val isConnected = true
        override val isConnecting = false
        override var volume = 0.5
        override var isMute = false
    }

    /** Faux SDK : une seule route, dont la sélection ouvre une session (avec ou sans lecteur). */
    private class Platform(private val withMedia: Boolean) : CastPlatform {
        private val route = CastRoute(ROUTE_ID, "192.168.1.20", "cast-salon")
        private val listeners = mutableListOf<CastSessionEvents>()
        private var current: CastSessionPort? = null

        override suspend fun ready() = Unit
        override fun routes() = listOf(route)
        override fun currentSession() = current
        override fun selectRoute(route: CastRoute) {
            val session = Session(route.deviceId, if (withMedia) Media() else null)
            current = session
            listeners.toList().forEach { it.started(session) }
        }

        override fun endCurrentSession() {
            current = null
        }

        override fun listen(events: CastSessionEvents): AutoCloseable {
            listeners += events
            return AutoCloseable { listeners -= events }
        }
    }

    private fun check(withMedia: Boolean) = runBlocking {
        val device = Device(id = ROUTE_ID, name = "Salon", kind = DeviceKind.CHROMECAST, host = "192.168.1.20")
        assertHonorsCapabilities(CastController(device, Platform(withMedia), EmptyCoroutineContext))
    }

    @Test
    fun `every advertised capability and optional feature is implemented while playing`() = check(withMedia = true)

    @Test
    fun `nothing playing is not reported as unsupported`() = check(withMedia = false)

    private companion object {
        const val ROUTE_ID = "route-salon"
    }
}
