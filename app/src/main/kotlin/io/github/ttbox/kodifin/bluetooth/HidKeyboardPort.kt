package io.github.ttbox.kodifin.bluetooth

import io.github.ttbox.kodifin.text.UiText
import kotlinx.coroutines.flow.StateFlow

data class HidHost(val name: String, val address: String)

enum class HidAvailability {
    /** Android < 9 ou profil HID Device désactivé par le fabricant. */
    UNSUPPORTED,

    NO_BLUETOOTH,

    /** « Appareils à proximité ». */
    NO_PERMISSION,
    BLUETOOTH_OFF,
    READY,
}

data class HidLinkState(
    val registered: Boolean = false,
    val connecting: HidHost? = null,
    val connected: HidHost? = null,
    val error: UiText? = null,
)

interface HidKeyboardPort {
    val link: StateFlow<HidLinkState>
    fun availability(): HidAvailability

    /** Sans effet si déjà fait. */
    fun start()

    fun stop()
    fun bondedHosts(): List<HidHost>
    fun connect(address: String)
    fun disconnect()

    /** `false` sans hôte connecté. */
    fun send(report: HidReport): Boolean
}
