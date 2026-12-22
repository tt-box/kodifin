package io.github.ttbox.kodifin.ui.devices

import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ImportExport
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Delete
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.ttbox.kodifin.AppContainer
import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.container
import io.github.ttbox.kodifin.controller.ControllerFactory
import io.github.ttbox.kodifin.model.Device
import io.github.ttbox.kodifin.model.DeviceKind
import io.github.ttbox.kodifin.data.DeviceRelocation
import io.github.ttbox.kodifin.discovery.DEFAULT_PERIOD_MS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.runningReduce
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

data class DevicesUiState(
    /** `null` tant que le fichier des appareils n'est pas lu : « Aucun appareil » serait faux. */
    val saved: List<Device>? = null,
    val discovered: List<Device> = emptyList(),
    val scanning: Boolean = true,
)

/** Résultat courant de la découverte : `found == null` signifie « garder la liste précédente ». */
private data class Discovery(val found: List<Device>?, val scanning: Boolean)

/**
 * Combine appareils enregistrés et découverte réseau.
 * - La découverte n'émet qu'à la première réponse d'une source : sans valeur initiale,
 *   `combine` masquerait les appareils enregistrés pendant ce temps.
 * - La découverte se répète tant que l'écran est affiché et ne se termine donc pas : la
 *   recherche est présentée comme finie après [scanWindowMs], le temps d'un premier passage
 *   de chaque source ; les passages suivants mettent la liste à jour en silence.
 * - Une erreur de découverte ne doit pas faire planter l'écran (exception non interceptée
 *   dans `stateIn`) : la recherche s'arrête et les appareils déjà trouvés restent affichés.
 * - Un appareil découvert puis enregistré n'apparaît plus que dans « Mes appareils », sauf s'il a changé
 *   d'IP : le choisir dans la liste du réseau adopte sa nouvelle adresse.
 */
fun devicesUiState(
    saved: Flow<List<Device>>,
    discovered: Flow<List<Device>>,
    scanWindowMs: Long = DEFAULT_PERIOD_MS,
): Flow<DevicesUiState> = combine(
    saved,
    discovered
        .map { Discovery(it, scanning = true) }
        .onStart { emit(Discovery(emptyList(), scanning = true)) }
        .onCompletion { cause -> if (cause == null) emit(Discovery(null, scanning = false)) }
        .catch { emit(Discovery(null, scanning = false)) }
        .runningReduce { previous, next -> if (next.found == null) next.copy(found = previous.found) else next },
    flow {
        emit(true)
        delay(scanWindowMs)
        emit(false)
    },
) { savedList, discovery, firstPass ->
    val savedById = savedList.associateBy { it.id }
    DevicesUiState(
        saved = savedList,
        discovered = discovery.found.orEmpty().filter { found ->
            savedById[found.id]?.let { DeviceRelocation.hasMoved(it, found) } ?: true
        },
        scanning = discovery.scanning && firstPass,
    )
}

interface DevicesDependencies {
    val saved: Flow<List<Device>>
    fun scan(): Flow<List<Device>>
    suspend fun save(device: Device)

    /** Voir [io.github.ttbox.kodifin.data.DeviceRepository.followPorts]. */
    suspend fun followPorts(found: List<Device>)

    /** Voir [io.github.ttbox.kodifin.data.DeviceRepository.relocate]. */
    suspend fun relocate(found: Device): Boolean
    suspend fun delete(id: String)
}

fun AppContainer.devicesDependencies(): DevicesDependencies = object : DevicesDependencies {
    override val saved: Flow<List<Device>> get() = devices.saved
    override fun scan(): Flow<List<Device>> = discovery.scan()
    override suspend fun save(device: Device) = devices.save(device)
    override suspend fun followPorts(found: List<Device>) = devices.followPorts(found)
    override suspend fun relocate(found: Device) = devices.relocate(found)
    override suspend fun delete(id: String) = devices.delete(id)
}

class DevicesViewModel(private val deps: DevicesDependencies) : ViewModel() {
    val state: StateFlow<DevicesUiState> = devicesUiState(deps.saved, deps.scan().onEach { followPorts(it) })
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DevicesUiState())

    private suspend fun followPorts(found: List<Device>) = try {
        deps.followPorts(found)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Écriture impossible : la découverte continue, nouvel essai au prochain relevé.
    }

    /** Enregistre l'appareil découvert (ou sa nouvelle adresse) s'il n'exige aucun réglage ; renvoie `false` sinon. */
    suspend fun adopt(device: Device): Boolean {
        if (ControllerFactory.needsSetup(device)) return false
        if (!deps.relocate(device)) deps.save(device)
        return true
    }

    fun delete(device: Device) = viewModelScope.launch { deps.delete(device.id) }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DevicesScreen(
    sharedUrl: String?,
    onOpen: (String) -> Unit,
    onConfigure: (String?) -> Unit,
    onPlexLink: () -> Unit,
    onEdit: (String) -> Unit = {},
    onSettings: () -> Unit = {},
    onTransfer: (String?) -> Unit = {},
    onBluetooth: () -> Unit = {},
) {
    val context = LocalContext.current
    val vm: DevicesViewModel = viewModel(factory = viewModelFactory { initializer { DevicesViewModel(context.container.devicesDependencies()) } })
    val state by vm.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    // Suppression confirmée : elle efface aussi les identifiants enregistrés de l'appareil.
    var toDelete by rememberSaveable { mutableStateOf<String?>(null) }
    toDelete?.let { id ->
        // Après une rotation, la liste peut être encore vide le temps du rechargement.
        val device = state.saved?.firstOrNull { it.id == id }
        if (device != null) {
            AlertDialog(
                onDismissRequest = { toDelete = null },
                title = { Text(stringResource(R.string.devices_delete_title, device.name)) },
                text = { Text(stringResource(R.string.devices_delete_message)) },
                confirmButton = {
                    TextButton(onClick = { vm.delete(device); toDelete = null }) { Text(stringResource(R.string.devices_delete_confirm)) }
                },
                dismissButton = { TextButton(onClick = { toDelete = null }) { Text(stringResource(R.string.devices_delete_cancel)) } },
            )
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                actions = {
                    IconButton(onClick = { onTransfer(null) }) {
                        Icon(Icons.Filled.ImportExport, contentDescription = stringResource(R.string.devices_action_import_export))
                    }
                    IconButton(onClick = onBluetooth) { Icon(Icons.Filled.Bluetooth, contentDescription = stringResource(R.string.devices_action_bluetooth_keyboard)) }
                    IconButton(onClick = onPlexLink) { Icon(Icons.Filled.Link, contentDescription = stringResource(R.string.devices_action_link_plex)) }
                    IconButton(onClick = onSettings) { Icon(Icons.Filled.Settings, contentDescription = stringResource(R.string.devices_action_settings)) }
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { onConfigure(null) }) {
                Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.devices_action_add))
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (sharedUrl != null) {
                item {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp)) {
                            Text(stringResource(R.string.devices_shared_link_title), style = MaterialTheme.typography.titleSmall)
                            Text(sharedUrl, style = MaterialTheme.typography.bodySmall, maxLines = 2)
                            Text(stringResource(R.string.devices_shared_link_hint), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            item { SectionTitle(stringResource(R.string.devices_section_saved)) }
            val saved = state.saved
            when {
                saved == null -> item { LinearWavyProgressIndicator(Modifier.fillMaxWidth()) }
                saved.isEmpty() -> item { Text(stringResource(R.string.devices_empty), style = MaterialTheme.typography.bodyMedium) }
            }
            items(saved.orEmpty(), key = { "s-" + it.id }) { device ->
                DeviceRow(device, onClick = { onOpen(device.id) }, onEdit = { onEdit(device.id) }, onShare = { onTransfer(device.id) }, onDelete = { toDelete = device.id })
            }
            item {
                SectionTitle(stringResource(R.string.devices_section_network))
                if (state.scanning) LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 4.dp))
            }
            if (!state.scanning && state.discovered.isEmpty()) {
                item { Text(stringResource(R.string.devices_network_empty), style = MaterialTheme.typography.bodyMedium) }
            }
            items(state.discovered, key = { "d-" + it.id }) { device ->
                DeviceRow(device, onClick = {
                    scope.launch {
                        if (vm.adopt(device)) onOpen(device.id) else onConfigure(Json.encodeToString(Device.serializer(), device))
                    }
                })
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
}

@Composable
private fun DeviceRow(device: Device, onClick: () -> Unit, onEdit: (() -> Unit)? = null, onShare: (() -> Unit)? = null, onDelete: (() -> Unit)? = null) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        ListItem(
            // Transparent : un ListItem opaque masquerait la teinte et l'état pressé de la carte.
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            leadingContent = { Icon(deviceIcon(device.kind), contentDescription = null) },
            headlineContent = { Text(device.name) },
            supportingContent = { Text("${device.kind.label} · ${device.host}") },
            trailingContent = if (onEdit == null && onDelete == null) null else {
                {
                    Row {
                        onEdit?.let { IconButton(onClick = it) { Icon(Icons.Filled.Edit, contentDescription = stringResource(R.string.devices_edit_device, device.name)) } }
                        onShare?.let { IconButton(onClick = it) { Icon(Icons.Filled.QrCode, contentDescription = stringResource(R.string.devices_qr_device, device.name)) } }
                        onDelete?.let { IconButton(onClick = it) { Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.devices_delete_device, device.name)) } }
                    }
                }
            },
        )
    }
}

internal fun deviceIcon(kind: DeviceKind): ImageVector = when (kind) {
    DeviceKind.CHROMECAST, DeviceKind.AIRPLAY -> Icons.Filled.Cast
    DeviceKind.UPNP_RENDERER -> Icons.Filled.Speaker
    DeviceKind.JELLYFIN, DeviceKind.EMBY, DeviceKind.PLEX -> Icons.Filled.Videocam
    else -> Icons.Filled.Tv
}
