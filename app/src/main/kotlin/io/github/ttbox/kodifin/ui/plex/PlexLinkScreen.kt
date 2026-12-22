package io.github.ttbox.kodifin.ui.plex

import io.github.ttbox.kodifin.controller.androidPlexIdentity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.ttbox.kodifin.AppContainer
import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.container
import io.github.ttbox.kodifin.model.RemoteError
import io.github.ttbox.kodifin.model.RemoteException
import io.github.ttbox.kodifin.plex.PlexAccount
import io.github.ttbox.kodifin.plex.PlexHomeUser
import io.github.ttbox.kodifin.text.UiText
import io.github.ttbox.kodifin.text.toUiText
import io.github.ttbox.kodifin.ui.text.asString
import io.github.ttbox.kodifin.ui.text.saveErrorText
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

sealed interface PlexLinkState {
    data object Idle : PlexLinkState
    data object Loading : PlexLinkState
    data class WaitingForCode(val code: String) : PlexLinkState
    data object Linked : PlexLinkState
    data class Failed(val message: UiText) : PlexLinkState

    /**
     * Compte lié appartenant à un foyer Plex : choix du profil dont le jeton sera enregistré.
     * [busy] pendant la bascule ; [error] après un PIN refusé ou une erreur de plex.tv.
     */
    data class ChoosingUser(
        val users: List<PlexHomeUser>,
        val busy: Boolean = false,
        val error: UiText? = null,
    ) : PlexLinkState
}

/** Code de liaison plex.tv en attente de validation par l'utilisateur. */
interface PlexPinRequest {
    val code: String

    /** Jeton du compte une fois le code validé, sinon `null`. */
    suspend fun check(): String?
}

/** Dépendances du ViewModel, isolées pour les tests JVM (ni réseau ni DataStore). */
interface PlexLinkDependencies {
    /** Compte lié ? Le jeton lui-même n'est jamais relu ici (il est conservé chiffré). */
    val plexLinked: Flow<Boolean>

    /** Lie le compte avec [token] (chiffré par le dépôt avant écriture) ou le délie (`null`). */
    suspend fun setPlexToken(token: String?)
    suspend fun createPin(): PlexPinRequest

    /** Profils du foyer Plex (Plex Home) du compte [accountToken] ; vide hors foyer. */
    suspend fun homeUsers(accountToken: String): List<PlexHomeUser>

    /** Jeton propre au profil [user] ; [pin] uniquement pour un profil protégé. */
    suspend fun switchUser(accountToken: String, user: PlexHomeUser, pin: String?): String
}

fun AppContainer.plexLinkDependencies(): PlexLinkDependencies = object : PlexLinkDependencies {
    override val plexLinked: Flow<Boolean> get() = devices.plexLinked
    override suspend fun setPlexToken(token: String?) = devices.setPlexToken(token)

    private suspend fun account() = PlexAccount(http, androidPlexIdentity(devices.installationId()))

    override suspend fun homeUsers(accountToken: String): List<PlexHomeUser> = account().homeUsers(accountToken)

    override suspend fun switchUser(accountToken: String, user: PlexHomeUser, pin: String?): String =
        account().switchHomeUser(accountToken, user.uuid, pin)

    override suspend fun createPin(): PlexPinRequest {
        val account = account()
        val pin = account.createPin()
        return object : PlexPinRequest {
            override val code: String = pin.code
            override suspend fun check(): String? = account.checkPin(pin)
        }
    }
}

class PlexLinkViewModel(
    private val deps: PlexLinkDependencies,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val pollIntervalMs: Long = POLL_INTERVAL_MS,
    private val maxPolls: Int = MAX_POLLS,
) : ViewModel() {
    private val _state = MutableStateFlow<PlexLinkState>(PlexLinkState.Idle)
    val state: StateFlow<PlexLinkState> = _state

    private val _unlinkError = MutableStateFlow<UiText?>(null)

    /** Compte toujours lié parce que l'effacement du jeton a échoué ; `null` : rien à signaler. */
    val unlinkError: StateFlow<UiText?> = _unlinkError

    init {
        viewModelScope.launch {
            if (deps.plexLinked.first()) _state.value = PlexLinkState.Linked
        }
    }

    private var linkJob: Job? = null

    /** Jeton du compte, gardé en mémoire le temps du choix du profil puis oublié. */
    private var accountToken: String? = null

    /** Un second appel pendant l'attente du code est ignoré. */
    fun start() {
        if (linkJob?.isActive == true) return
        linkJob = viewModelScope.launch { link() }
    }

    private suspend fun link() {
        _state.value = PlexLinkState.Loading
        try {
            val pin = withContext(io) { deps.createPin() }
            _state.value = PlexLinkState.WaitingForCode(pin.code)
            repeat(maxPolls) { // 150 × 2 s : environ 5 minutes
                delay(pollIntervalMs)
                val token = checkTolerant(pin)
                if (token != null) {
                    // Le compte est lié tout de suite ; le choix d'un profil le remplacera.
                    deps.setPlexToken(token)
                    offerHomeUsers(token)
                    return
                }
            }
            _state.value = PlexLinkState.Failed(UiText.Res(R.string.plex_code_expired))
        } catch (e: CancellationException) {
            // Écran quitté ou liaison abandonnée : l'annulation n'est pas un échec de liaison.
            throw e
        } catch (e: Exception) {
            _state.value = PlexLinkState.Failed(errorText(e))
        }
    }

    /** Coupure passagère : le code reste valable, la vérification suivante la rattrape. */
    private suspend fun checkTolerant(pin: PlexPinRequest): String? = try {
        withContext(io) { pin.check() }
    } catch (e: RemoteException) {
        if (!isTransient(e.reason)) throw e
        null
    }

    private fun isTransient(reason: RemoteError): Boolean = when (reason) {
        is RemoteError.Unreachable, is RemoteError.Interrupted, RemoteError.Timeout -> true
        is RemoteError.Http -> reason.code in 500..599
        else -> false
    }

    /** Propose le choix du profil si le compte appartient à un foyer de plusieurs membres. */
    private suspend fun offerHomeUsers(token: String) {
        val users = try {
            withContext(io) { deps.homeUsers(token) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList() // Foyer illisible : le jeton du compte reste utilisé.
        }
        if (users.size > 1) {
            accountToken = token
            _state.value = PlexLinkState.ChoosingUser(users)
        } else {
            _state.value = PlexLinkState.Linked
        }
    }

    /**
     * Enregistre le jeton du profil [user] à la place de celui du compte. Un profil protégé
     * exige un PIN à quatre chiffres ; un PIN refusé laisse l'écran de choix ouvert.
     */
    fun chooseUser(user: PlexHomeUser, pin: String? = null) {
        val current = _state.value as? PlexLinkState.ChoosingUser ?: return
        val token = accountToken ?: return
        if (current.busy) return
        val code = pin?.trim()?.takeIf { user.isProtected }
        if (user.isProtected && (code == null || !PIN.matches(code))) {
            _state.value = current.copy(error = UiText.Res(R.string.plex_pin_required_for, user.nameText()))
            return
        }
        _state.value = current.copy(busy = true, error = null)
        linkJob = viewModelScope.launch {
            try {
                val userToken = withContext(io) { deps.switchUser(token, user, code) }
                deps.setPlexToken(userToken)
                accountToken = null
                _state.value = PlexLinkState.Linked
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = current.copy(busy = false, error = errorText(e))
            }
        }
    }

    fun keepAccount() {
        val current = _state.value as? PlexLinkState.ChoosingUser ?: return
        if (current.busy) return
        accountToken = null
        _state.value = PlexLinkState.Linked
    }

    /**
     * Délie le compte. Une liaison ou une bascule en cours est d'abord annulée (et attendue) :
     * sinon un jeton obtenu juste après réenregistrerait ce qu'on vient d'effacer.
     */
    fun unlink() = viewModelScope.launch {
        linkJob?.let { it.cancel(); it.join() }
        linkJob = null
        accountToken = null
        _unlinkError.value = null
        try {
            deps.setPlexToken(null)
            _state.value = PlexLinkState.Idle
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _unlinkError.value = saveErrorText(e)
            // Attente du code abandonnée plus haut ; un compte déjà enregistré, lui, reste lié.
            val linked = _state.value.let { it == PlexLinkState.Linked || it is PlexLinkState.ChoosingUser }
            _state.value = if (linked) PlexLinkState.Linked else PlexLinkState.Idle
        }
    }

    private fun errorText(e: Exception): UiText = e.toUiText(UiText.Res(R.string.plex_unreachable))

    private companion object {
        const val POLL_INTERVAL_MS = 2_000L
        const val MAX_POLLS = 150
        val PIN = Regex("\\d{4}")
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlexLinkScreen(onDone: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val vm: PlexLinkViewModel = viewModel(factory = viewModelFactory { initializer { PlexLinkViewModel(context.container.plexLinkDependencies()) } })
    val state by vm.state.collectAsStateWithLifecycle()
    val unlinkError by vm.unlinkError.collectAsStateWithLifecycle()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.plex_title)) },
                navigationIcon = {
                    IconButton(onClick = onDone) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.plex_back)) }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()
                .verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                stringResource(R.string.plex_intro),
                style = MaterialTheme.typography.bodyMedium,
            )
            when (val s = state) {
                PlexLinkState.Idle -> Button(onClick = { vm.start() }) { Text(stringResource(R.string.plex_get_code)) }
                PlexLinkState.Loading -> CircularProgressIndicator()
                is PlexLinkState.WaitingForCode -> {
                    Text(stringResource(R.string.plex_enter_code), style = MaterialTheme.typography.bodyLarge)
                    Text(s.code, style = MaterialTheme.typography.displayMedium)
                    OutlinedButton(onClick = {
                        // Aucun navigateur installé (profil restreint, TV) : ne pas planter.
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, "https://plex.tv/link".toUri()))
                        } catch (_: ActivityNotFoundException) {
                            Toast.makeText(context, resources.getString(R.string.plex_no_browser), Toast.LENGTH_LONG).show()
                        }
                    }) { Text(stringResource(R.string.plex_open_link)) }
                    CircularProgressIndicator()
                }
                PlexLinkState.Linked -> {
                    Text(stringResource(R.string.plex_linked), style = MaterialTheme.typography.titleMedium)
                    unlinkError?.let { Text(it.asString(), color = MaterialTheme.colorScheme.error) }
                    OutlinedButton(onClick = { vm.unlink() }) { Text(stringResource(R.string.plex_unlink)) }
                }
                is PlexLinkState.Failed -> {
                    Text(s.message.asString(), color = MaterialTheme.colorScheme.error)
                    Button(onClick = { vm.start() }) { Text(stringResource(R.string.plex_retry)) }
                }
                is PlexLinkState.ChoosingUser -> PlexUserChooser(s, onChoose = vm::chooseUser, onKeepAccount = vm::keepAccount)
            }
        }
    }
}

@Composable
private fun PlexUserChooser(
    state: PlexLinkState.ChoosingUser,
    onChoose: (PlexHomeUser, String?) -> Unit,
    onKeepAccount: () -> Unit,
) {
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    // Le PIN n'est pas sauvegardé dans l'état d'instance (simple remember).
    var pin by remember { mutableStateOf("") }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.plex_choose_user), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        Text(
            stringResource(R.string.plex_home_explanation),
            style = MaterialTheme.typography.bodyMedium,
        )
        state.users.forEach { user ->
            val isSelected = selected == user.uuid
            val name = user.nameText().asString()
            ListItem(
                headlineContent = { Text(name) },
                supportingContent = {
                    Text(
                        listOfNotNull(
                            stringResource(R.string.plex_user_admin).takeIf { user.admin },
                            stringResource(R.string.plex_user_restricted).takeIf { user.restricted },
                            stringResource(R.string.plex_user_pin_protected).takeIf { user.isProtected },
                        ).joinToString(" · ").ifEmpty { stringResource(R.string.plex_user_profile) },
                    )
                },
                leadingContent = { TextAvatar(name) },
                trailingContent = if (user.isProtected) {
                    { Icon(Icons.Filled.Lock, contentDescription = null) }
                } else {
                    null
                },
                colors = if (isSelected) {
                    ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                } else {
                    ListItemDefaults.colors()
                },
                modifier = Modifier.fillMaxWidth().selectable(selected = isSelected, enabled = !state.busy) {
                    selected = user.uuid
                    pin = ""
                    if (!user.isProtected) onChoose(user, null)
                },
            )
            if (isSelected && user.isProtected) {
                OutlinedTextField(
                    value = pin,
                    onValueChange = { value -> pin = value.filter(Char::isDigit).take(4) },
                    label = { Text(stringResource(R.string.plex_pin_of, user.nameText().asString())) },
                    singleLine = true,
                    enabled = !state.busy,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { onChoose(user, pin) }),
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(onClick = { onChoose(user, pin) }, enabled = !state.busy && pin.length == 4) { Text(stringResource(R.string.plex_validate)) }
            }
        }
        state.error?.let { Text(it.asString(), color = MaterialTheme.colorScheme.error) }
        if (state.busy) CircularProgressIndicator()
        TextButton(onClick = onKeepAccount, enabled = !state.busy) { Text(stringResource(R.string.plex_keep_main_account)) }
    }
}

/** Avatar texte : initiale du nom dans un disque, sans image téléchargée. */
@Composable
private fun TextAvatar(name: String) {
    Box(
        Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            name.trim().firstOrNull()?.uppercase() ?: "?",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
        )
    }
}

/** Nom du profil Plex Home : celui donné par Plex, sinon « Utilisateur N » traduit d'après son identifiant. */
internal fun PlexHomeUser.nameText(): UiText = displayName?.let(UiText::Raw) ?: UiText.Res(R.string.plex_user_number, id)
