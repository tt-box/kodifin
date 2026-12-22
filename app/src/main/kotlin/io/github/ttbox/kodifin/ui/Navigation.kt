package io.github.ttbox.kodifin.ui

import io.github.ttbox.kodifin.data.VoiceSettings
import io.github.ttbox.kodifin.ui.bluetooth.BluetoothKeyboardScreen
import io.github.ttbox.kodifin.ui.adb.AdbPairingScreen
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.ttbox.kodifin.container
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import io.github.ttbox.kodifin.ui.about.AboutScreen
import io.github.ttbox.kodifin.ui.config.DeviceConfigScreen
import io.github.ttbox.kodifin.ui.devices.DevicesScreen
import io.github.ttbox.kodifin.ui.plex.PlexLinkScreen
import io.github.ttbox.kodifin.ui.remote.AppMenuActions
import io.github.ttbox.kodifin.ui.remote.RemoteScreen
import io.github.ttbox.kodifin.ui.remote.RemoteViewModel
import io.github.ttbox.kodifin.ui.settings.SettingsLinks
import io.github.ttbox.kodifin.ui.settings.SettingsScreen
import io.github.ttbox.kodifin.ui.transfer.TransferScreen
import kotlinx.serialization.Serializable

@Serializable
object DevicesRoute

/**
 * [deviceJson] : appareil pré-rempli (découvert) au format JSON, ou `null` pour une saisie manuelle.
 * Un appareil découvert ne porte aucun secret (ni mot de passe ni jeton) ; quelques centaines
 * d'octets, encodés par Navigation dans la route.
 */
@Serializable
data class ConfigRoute(val deviceJson: String? = null)

/** Modification d'un appareil enregistré, chargé par son identifiant (secrets hors de la route). */
@Serializable
data class EditRoute(val deviceId: String)

/** [automatic] : ouverte au lancement, sans choix de l'utilisateur ; lu aussi par [RemoteViewModel] (ni réveil, ni réseau retenu). */
@Serializable
data class RemoteRoute(val deviceId: String, val sharedUrl: String? = null, val automatic: Boolean = false)

@Serializable
object PlexLinkRoute

@Serializable
object AdbPairingRoute

/** Essai du pilotage par Bluetooth (la tablette se déclare comme clavier). */
@Serializable
object BluetoothKeyboardRoute

@Serializable
object SettingsRoute

@Serializable
object AboutRoute

/** [deviceId] : appareil présélectionné pour le QR code. */
@Serializable
data class TransferRoute(val deviceId: String? = null)

/**
 * Vrai si l'écran est au premier plan et stable : ignore les doubles appuis pendant une
 * transition (sinon deux « Retour » rapides dépilent aussi l'écran d'accueil et laissent
 * un écran vide, et deux appuis sur un appareil empilent deux télécommandes).
 */
private val NavBackStackEntry.isResumed: Boolean
    get() = lifecycle.currentState == Lifecycle.State.RESUMED

private fun NavBackStackEntry?.isRemoteOf(deviceId: String): Boolean =
    this != null && destination.hasRoute<RemoteRoute>() && toRoute<RemoteRoute>().deviceId == deviceId

@Composable
fun KodifinNavHost(
    sharedUrl: String?,
    onSharedUrlConsumed: () -> Unit,
    openDeviceId: String? = null,
    onOpenDeviceConsumed: () -> Unit = {},
) {
    val nav = rememberNavController()
    val launch = LocalContext.current.container.launchDevice

    // La liste reste sous la télécommande ouverte au lancement, mais n'est affichée (et ne cherche sur
    // le réseau) que si l'on y revient.
    var launched by rememberSaveable { mutableStateOf(false) }
    var showDevices by rememberSaveable { mutableStateOf(false) }
    val pendingUrl by rememberUpdatedState(sharedUrl)
    LaunchedEffect(Unit) {
        if (launched) return@LaunchedEffect
        val fromWidget = openDeviceId != null
        val id = if (fromWidget || sharedUrl != null) null else launch.resolve()
        launched = true
        if (fromWidget || nav.currentBackStackEntry?.destination?.hasRoute<DevicesRoute>() != true) return@LaunchedEffect
        if (id != null && pendingUrl == null) nav.navigate(RemoteRoute(id, automatic = true)) else showDevices = true
    }

    // Appui sur un widget : télécommande de son appareil, au-dessus de la liste. Déjà ouverte
    // pour cet appareil : rien à faire (pas de nouvelle entrée ni de reconnexion).
    LaunchedEffect(openDeviceId) {
        if (openDeviceId != null) {
            if (!nav.currentBackStackEntry.isRemoteOf(openDeviceId)) {
                nav.navigate(RemoteRoute(openDeviceId)) { popUpTo(DevicesRoute) }
            }
            onOpenDeviceConsumed()
        }
    }

    // Un nouveau lien partagé (onNewIntent) alors qu'un autre écran est ouvert : on revient à
    // la liste pour choisir l'appareil. Mémorisé pour ne pas refaire ce retour à la rotation.
    var handledUrl by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(sharedUrl) {
        if (sharedUrl != null && sharedUrl != handledUrl) {
            handledUrl = sharedUrl
            nav.popBackStack(DevicesRoute, inclusive = false)
        }
    }

    NavHost(navController = nav, startDestination = DevicesRoute) {
        composable<DevicesRoute> { entry ->
            LifecycleEventEffect(Lifecycle.Event.ON_START) { if (launched) showDevices = true }
            if (!showDevices) {
                LaunchScreen()
                return@composable
            }
            DevicesScreen(
                sharedUrl = sharedUrl,
                onOpen = { id ->
                    if (entry.isResumed) {
                        nav.navigate(RemoteRoute(id, sharedUrl))
                        onSharedUrlConsumed()
                    }
                },
                onConfigure = { json -> if (entry.isResumed) nav.navigate(ConfigRoute(json)) },
                onEdit = { id -> if (entry.isResumed) nav.navigate(EditRoute(id)) },
                onPlexLink = { if (entry.isResumed) nav.navigate(PlexLinkRoute) },
                onSettings = { if (entry.isResumed) nav.navigate(SettingsRoute) },
                onTransfer = { id -> if (entry.isResumed) nav.navigate(TransferRoute(id)) },
                onBluetooth = { if (entry.isResumed) nav.navigate(BluetoothKeyboardRoute) },
            )
        }
        composable<BluetoothKeyboardRoute> { entry ->
            BluetoothKeyboardScreen(onBack = { if (entry.isResumed) nav.popBackStack() })
        }
        composable<ConfigRoute> { entry ->
            DeviceConfigScreen(
                prefillJson = entry.toRoute<ConfigRoute>().deviceJson,
                onAdbPairing = { if (entry.isResumed) nav.navigate(AdbPairingRoute) },
                onSaved = { id ->
                    // Appelé une seule fois (bouton désactivé pendant l'enregistrement), y compris
                    // si l'application est passée en arrière-plan entre-temps : pas de garde ici.
                    // Le lien partagé en attente suit l'appareil qu'on vient de configurer.
                    nav.navigate(RemoteRoute(id, sharedUrl)) { popUpTo(DevicesRoute) }
                    onSharedUrlConsumed()
                },
                onBack = { if (entry.isResumed) nav.popBackStack() },
            )
        }
        composable<EditRoute> { entry ->
            DeviceConfigScreen(
                prefillJson = null,
                editDeviceId = entry.toRoute<EditRoute>().deviceId,
                onAdbPairing = { if (entry.isResumed) nav.navigate(AdbPairingRoute) },
                // Nouvelle télécommande : la connexion repart avec la configuration modifiée.
                onSaved = { id -> nav.navigate(RemoteRoute(id)) { popUpTo(DevicesRoute) } },
                onBack = { if (entry.isResumed) nav.popBackStack() },
            )
        }
        composable<RemoteRoute> { entry ->
            val route = entry.toRoute<RemoteRoute>()
            LaunchedEffect(route) { if (!route.automatic) launch.selected(route.deviceId) }
            val settings = LocalContext.current.container.settings
            val keepScreenOn by settings.keepScreenOn.collectAsStateWithLifecycle(false)
            val voice by settings.voice.collectAsStateWithLifecycle(VoiceSettings())
            RemoteScreen(
                keepScreenOn = keepScreenOn,
                voice = voice,
                onEdit = { if (entry.isResumed) nav.navigate(EditRoute(route.deviceId)) },
                // Autre télécommande : remplace celle-ci (Retour ramène toujours à l'accueil).
                onSwitch = { id ->
                    if (entry.isResumed && id != route.deviceId) nav.navigate(RemoteRoute(id)) { popUpTo(DevicesRoute) }
                },
                deviceId = route.deviceId,
                sharedUrl = route.sharedUrl,
                menu = AppMenuActions(
                    devices = { if (entry.isResumed) nav.popBackStack(DevicesRoute, inclusive = false) },
                    add = { if (entry.isResumed) nav.navigate(ConfigRoute()) },
                    settings = { if (entry.isResumed) nav.navigate(SettingsRoute) },
                    about = { if (entry.isResumed) nav.navigate(AboutRoute) },
                ),
            )
        }
        composable<AdbPairingRoute> { entry ->
            AdbPairingScreen(
                onPaired = { id ->
                    nav.navigate(RemoteRoute(id, sharedUrl)) { popUpTo(DevicesRoute) }
                    onSharedUrlConsumed()
                },
                onBack = { if (entry.isResumed) nav.popBackStack() },
            )
        }
        composable<SettingsRoute> { entry ->
            SettingsScreen(
                store = LocalContext.current.container.settings,
                links = SettingsLinks(
                    transfer = { if (entry.isResumed) nav.navigate(TransferRoute()) },
                    plex = { if (entry.isResumed) nav.navigate(PlexLinkRoute) },
                    bluetooth = { if (entry.isResumed) nav.navigate(BluetoothKeyboardRoute) },
                    about = { if (entry.isResumed) nav.navigate(AboutRoute) },
                ),
                onBack = { if (entry.isResumed) nav.popBackStack() },
            )
        }
        composable<AboutRoute> { entry ->
            AboutScreen(onBack = { if (entry.isResumed) nav.popBackStack() })
        }
        composable<TransferRoute> { entry ->
            TransferScreen(
                deviceId = entry.toRoute<TransferRoute>().deviceId,
                onBack = { if (entry.isResumed) nav.popBackStack() },
            )
        }
        composable<PlexLinkRoute> { entry ->
            PlexLinkScreen(onDone = { if (entry.isResumed) nav.popBackStack() })
        }
    }
}
