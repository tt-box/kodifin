package io.github.ttbox.kodifin.widget

import androidx.annotation.StringRes
import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.connection.DeviceOptions
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.PlaybackState
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.ui.remote.nowPlayingTitles
import kotlinx.serialization.Serializable

enum class WidgetStatus {
    /** Configuration annulée ou perdue. */
    NOT_CONFIGURED,

    LOADING,

    /** [WidgetUiModel.title] `null` : rien en lecture. */
    READY,

    OFFLINE,

    /** Restriction Wi-Fi : rien n'a été envoyé. */
    NETWORK_BLOCKED,

    DEVICE_MISSING,

    ERROR,

    WAKE_SENT,
}

/** Aucun secret ni adresse : nom de l'appareil et titres seulement. */
@Serializable
data class WidgetUiModel(
    val deviceId: String? = null,
    val deviceName: String = "",
    val status: WidgetStatus = WidgetStatus.NOT_CONFIGURED,
    val title: String? = null,
    val subtitle: String? = null,
    val playing: Boolean = false,
    val canPlayPause: Boolean = false,
    val canSkip: Boolean = false,
    val canVolume: Boolean = false,
    val canWake: Boolean = false,
    /** Ms depuis l'époque, `null` si jamais lu. */
    val updatedAt: Long? = null,
) {
    val controllable: Boolean get() = status == WidgetStatus.READY || status == WidgetStatus.ERROR

    /** Le widget propose alors « Actualiser » plutôt que lecture/pause, dont l'icône pourrait être fausse. */
    fun isStale(now: Long, maxAgeMs: Long = STALE_AFTER_MS): Boolean =
        controllable && (updatedAt == null || now - updatedAt > maxAgeMs)

    companion object {
        const val STALE_AFTER_MS = 5 * 60_000L

        /** [state] `null` : inconnu ; [now] `null` : état non relu (pavé directionnel). */
        fun of(device: Device, c: RemoteController, state: PlaybackState?, now: Long? = null): WidgetUiModel {
            val titles = state?.let(::nowPlayingTitles)
            return WidgetUiModel(
                deviceId = device.id,
                deviceName = device.name,
                status = WidgetStatus.READY,
                title = titles?.title?.takeIf { it.isNotBlank() },
                subtitle = titles?.subtitle?.takeIf { it.isNotBlank() },
                playing = state?.isPlaying == true,
                canPlayPause = RemoteKey.PLAY_PAUSE in c.supportedKeys,
                canSkip = RemoteKey.NEXT in c.supportedKeys && RemoteKey.PREVIOUS in c.supportedKeys,
                canVolume = RemoteKey.VOLUME_UP in c.supportedKeys || Capability.VOLUME in c.capabilities,
                canWake = DeviceOptions.wakeTarget(device) != null,
                updatedAt = now,
            )
        }

        /** Garde les derniers titres connus. */
        fun placeholder(device: Device, status: WidgetStatus, previous: WidgetUiModel? = null): WidgetUiModel {
            val keep = previous?.takeIf { it.deviceId == device.id }
            return WidgetUiModel(
                deviceId = device.id,
                deviceName = device.name,
                status = status,
                title = keep?.title,
                subtitle = keep?.subtitle,
                playing = false,
                canPlayPause = keep?.canPlayPause ?: false,
                canSkip = keep?.canSkip ?: false,
                canVolume = keep?.canVolume ?: false,
                canWake = DeviceOptions.wakeTarget(device) != null,
                updatedAt = keep?.updatedAt,
            )
        }
    }
}

/** `null` quand il n'y a rien à signaler. */
@StringRes
fun WidgetStatus.labelRes(): Int? = when (this) {
    WidgetStatus.NOT_CONFIGURED -> R.string.widget_not_configured
    WidgetStatus.DEVICE_MISSING -> R.string.widget_device_missing
    WidgetStatus.OFFLINE -> R.string.widget_offline
    WidgetStatus.NETWORK_BLOCKED -> R.string.widget_network_blocked
    WidgetStatus.ERROR -> R.string.widget_error
    WidgetStatus.WAKE_SENT -> R.string.widget_wake_sent
    WidgetStatus.LOADING, WidgetStatus.READY -> null
}

enum class WidgetAction { REFRESH, PLAY_PAUSE, NEXT, PREVIOUS, VOLUME_UP, VOLUME_DOWN }
