package io.github.ttbox.kodifin.widget

import io.github.ttbox.kodifin.connection.DeviceOptions
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.PlaybackState
import io.github.ttbox.kodifin.model.RemoteController
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.ui.remote.nowPlayingTitles
import kotlinx.serialization.Serializable

/** État affiché par un widget. */
enum class WidgetStatus {
    /** Aucun appareil associé (configuration annulée ou perdue). */
    NOT_CONFIGURED,

    /** Appareil associé, état en cours de lecture. */
    LOADING,

    /** État lu sur l'appareil ([WidgetUiModel.title] `null` : rien en lecture). */
    READY,

    /** Appareil injoignable (éteint, hors réseau). */
    OFFLINE,

    /** Réseau courant non autorisé pour l'appareil (restriction Wi-Fi) : rien n'a été envoyé. */
    NETWORK_BLOCKED,

    /** Appareil supprimé de Kodifin. */
    DEVICE_MISSING,

    /** Commande refusée par l'appareil. */
    ERROR,

    /** Signal de réveil (Wake-on-LAN) envoyé. */
    WAKE_SENT,
}

/**
 * Contenu d'un widget, conservé entre deux mises à jour (aucun secret ni adresse : nom de
 * l'appareil et titres seulement).
 */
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
    /** Réveil Wake-on-LAN configuré pour l'appareil. */
    val canWake: Boolean = false,
) {
    /** Les commandes de lecture ont un sens (appareil joint et capable). */
    val controllable: Boolean get() = status == WidgetStatus.READY || status == WidgetStatus.ERROR

    companion object {
        /** Modèle d'un appareil connecté, d'après son état de lecture ([state] `null` : inconnu). */
        fun of(device: Device, c: RemoteController, state: PlaybackState?): WidgetUiModel {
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
            )
        }

        /** Modèle sans connexion (attente, appareil injoignable…) : garde les derniers titres connus. */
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
            )
        }
    }
}

/** Commandes proposées par les widgets. */
enum class WidgetAction { REFRESH, PLAY_PAUSE, NEXT, PREVIOUS, VOLUME_UP, VOLUME_DOWN }
