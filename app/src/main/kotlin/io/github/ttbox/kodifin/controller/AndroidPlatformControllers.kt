package io.github.ttbox.kodifin.controller

import android.content.Context
import io.github.ttbox.kodifin.cast.CastController
import io.github.ttbox.kodifin.connection.DeviceOptions
import io.github.ttbox.kodifin.data.KeystoreSecretStore
import io.github.ttbox.kodifin.data.SettingsRepository
import io.github.ttbox.kodifin.firetv.AdbKeyStorage
import io.github.ttbox.kodifin.firetv.DadbShell
import io.github.ttbox.kodifin.firetv.FireTvController
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.RemoteController
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient
import java.io.File

fun adbKeyStorage(context: Context): AdbKeyStorage =
    EncryptedAdbKeyStorage(File(context.filesDir, "adb"), KeystoreSecretStore(alias = "kodifin_adb"))

class AndroidPlatformControllers(
    private val context: Context,
    private val settings: SettingsRepository,
    /** Sans cookie ni authentification ; seuls le Chromecast et les hôtes du LAN sont contactés ([CastController.lanImageFetcher]). */
    private val imageHttp: OkHttpClient? = null,
) : PlatformControllers {
    private val adbKeys by lazy { adbKeyStorage(context) }

    override fun fireTv(device: Device): RemoteController =
        FireTvController(device, DadbShell(device.host, device.port, adbKeys, DeviceOptions.timeoutSeconds(device) * 1000, device.extras[DadbShell.EXTRA_TLS] == "true"))

    override fun cast(device: Device): RemoteController = CastController(
        device, context,
        settings = { settings.cast.first() },
        imageFetcher = imageHttp?.let { client -> CastController.lanImageFetcher(client, device) },
    )
}
