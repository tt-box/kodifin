package io.github.ttbox.kodifin.ui.remote

import androidx.compose.material3.rememberTooltipState
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.Forward30
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay30
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.MediaDetails
import io.github.ttbox.kodifin.model.PlaybackState
import io.github.ttbox.kodifin.model.RemoteKey
import io.github.ttbox.kodifin.model.UiCommand
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.res.stringResource
import io.github.ttbox.kodifin.R
import kotlinx.coroutines.delay
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import kotlin.math.roundToInt

/** Actions de l'écran, regroupées pour ne pas propager le ViewModel dans chaque composable. */
class RemoteActions(
    val press: (RemoteKey) -> Unit,
    val uiCommand: (UiCommand) -> Unit,
    val seekTo: (Long) -> Unit,
    val seekBy: (Long) -> Unit,
    val setVolume: (Int) -> Unit,
)

const val SEEK_STEP_MS = 30_000L

/**
 * Touches −30 s / +30 s : seulement sans flèches gauche/droite, qui font déjà le saut relatif
 * pendant la lecture (Jellyfin, Kodi…) ; sinon elles feraient doublon.
 */
fun showsSeekButtons(seekStep: Boolean, keys: Set<RemoteKey>): Boolean =
    seekStep && (RemoteKey.LEFT !in keys || RemoteKey.RIGHT !in keys)

/** Info-bulle au survol (souris, stylet) ou à l'appui long. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WithTooltip(text: String, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(text) } },
        state = rememberTooltipState(),
        modifier = modifier,
    ) { content() }
}

/** Bouton d'action avec retour haptique, cible tactile ≥ 48 dp, et son info-bulle. */
@Composable
fun RemoteIconButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    size: Dp = 64.dp,
    emphasized: Boolean = false,
) {
    val haptic = LocalHapticFeedback.current
    val click = {
        haptic.performHapticFeedback(HapticFeedbackType.VirtualKey)
        onClick()
    }
    val buttonModifier = Modifier.size(size.coerceAtLeast(48.dp))
    WithTooltip(label, modifier) {
        if (emphasized) {
            FilledIconButton(onClick = click, enabled = enabled, modifier = buttonModifier) {
                Icon(icon, contentDescription = label, modifier = Modifier.size(size * 0.5f))
            }
        } else {
            FilledTonalIconButton(onClick = click, enabled = enabled, modifier = buttonModifier) {
                Icon(icon, contentDescription = label, modifier = Modifier.size((size * 0.45f).coerceAtLeast(24.dp)))
            }
        }
    }
}

@Composable
fun KeyButton(
    icon: ImageVector,
    label: String,
    key: RemoteKey,
    keys: Set<RemoteKey>,
    press: (RemoteKey) -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 64.dp,
    emphasized: Boolean = false,
) {
    RemoteIconButton(icon, label, { press(key) }, modifier, enabled = key in keys, size = size, emphasized = emphasized)
}

@Composable
fun NowPlayingBanner(
    playback: PlaybackState,
    canSeek: Boolean,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
    details: MediaDetails? = null,
    subtitle: String? = null,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            // Épisode : la série en titre, « S01E10 · Titre de l'épisode » en dessous.
            val titles = nowPlayingTitles(playback)
            Text(
                titles.title ?: stringResource(R.string.remote_nothing_playing),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            titles.subtitle?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val playing = stringResource(R.string.remote_status_playing)
            val paused = stringResource(R.string.remote_status_paused)
            val speed = details?.speed?.takeIf { it != 1 && it != 0 }?.let { stringResource(R.string.remote_speed_status, it) }
            val status = buildList {
                add(if (playback.isPlaying) playing else if (playback.title != null) paused else null)
                add(speed)
                subtitle?.let(::add)
            }.filterNotNull().joinToString(" · ")
            if (status.isNotEmpty()) {
                Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
            }
            MediaProgress(playback.positionMs, playback.durationMs, details?.chapters.orEmpty(), canSeek, onSeek)
        }
    }
}

/**
 * Menu / Accueil et Retour / Info occupent les coins laissés libres par le cercle, ce qui
 * permet une roue aussi large que l'écran.
 */
@Composable
fun NavigationCluster(
    keys: Set<RemoteKey>,
    uiCommands: Set<UiCommand>,
    actions: RemoteActions,
    modifier: Modifier = Modifier,
    maxDiameter: Dp = 420.dp,
) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val layout = navClusterLayout(
            maxWidth, maxHeight, maxDiameter,
            wantsExtras = UiCommand.OSD in uiCommands || UiCommand.FULLSCREEN in uiCommands,
        )
        val corner = layout.corner
        val diameter = layout.diameter
        val extras = layout.extras
        // Pas plus large que la roue et ses deux colonnes de coins (tablette) : les touches
        // restent près de la roue.
        val width = min(maxWidth, diameter + corner * 2)
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(CLUSTER_GAP)) {
            Box(Modifier.size(width, diameter)) {
                DPad(layout, keys, actions.press, Modifier.align(Alignment.Center))
                if (layout.corners) {
                    // Chaque touche dans son Box aligné : TooltipBox ne transmet pas Modifier.align.
                    // Menu contextuel : touche MENU, sinon la commande d'interface équivalente.
                    val contextMenu = stringResource(R.string.remote_key_context_menu)
                    if (RemoteKey.MENU !in keys && UiCommand.CONTEXT_MENU in uiCommands) {
                        Box(Modifier.align(Alignment.TopStart)) { RemoteIconButton(Icons.Filled.Menu, contextMenu, { actions.uiCommand(UiCommand.CONTEXT_MENU) }, size = corner) }
                    } else {
                        Box(Modifier.align(Alignment.TopStart)) { KeyButton(Icons.Filled.Menu, contextMenu, RemoteKey.MENU, keys, actions.press, size = corner) }
                    }
                    Box(Modifier.align(Alignment.TopEnd)) { KeyButton(Icons.Filled.Home, stringResource(R.string.remote_key_home), RemoteKey.HOME, keys, actions.press, size = corner) }
                    Box(Modifier.align(Alignment.BottomStart)) { KeyButton(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.remote_back), RemoteKey.BACK, keys, actions.press, size = corner) }
                    Box(Modifier.align(Alignment.BottomEnd)) { KeyButton(Icons.Filled.Info, stringResource(R.string.remote_key_info), RemoteKey.INFO, keys, actions.press, size = corner) }
                }
            }
            if (extras) {
                Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (UiCommand.OSD in uiCommands) {
                        RemoteIconButton(Icons.Filled.Tune, stringResource(R.string.remote_key_osd), { actions.uiCommand(UiCommand.OSD) }, size = corner)
                    }
                    // Bascule plein écran, comme le bouton de l'OSD de Jellyfin (touche F).
                    if (UiCommand.FULLSCREEN in uiCommands) {
                        RemoteIconButton(Icons.Filled.Fullscreen, stringResource(R.string.ui_command_fullscreen), { actions.uiCommand(UiCommand.FULLSCREEN) }, size = corner)
                    }
                }
            }
        }
    }
}

private val CORNER_BUTTON = 64.dp

private val CLUSTER_GAP = 8.dp

private val MIN_TOUCH = 48.dp

/** Plus petite roue où flèches de 48 dp et OK de 64 dp ne se chevauchent pas ([dpadKeys]). */
private val COMFORT_DIAMETER = 171.dp

/** Plus petite roue où flèches et OK gardent 48 dp. */
private val MIN_KEYS_DIAMETER = 154.dp

private const val ARROW_RATIO = 0.28f
private const val OK_RATIO = 0.36f
private const val INSET_RATIO = 0.03f

internal data class NavClusterLayout(
    val diameter: Dp,
    val corner: Dp,
    /** Rangée OSD / plein écran sous la roue. */
    val extras: Boolean,
    /** Touches de coin : faute de hauteur pour deux touches superposées, elles se chevaucheraient. */
    val corners: Boolean,
    val arrow: Dp,
    val ok: Dp,
)

/**
 * La page ne défile pas : la roue, ses coins et la rangée OSD tiennent dans [maxWidth] × [maxHeight].
 * Faute de place, les touches de coin rétrécissent jusqu'à 48 dp, puis la rangée OSD disparaît.
 */
internal fun navClusterLayout(maxWidth: Dp, maxHeight: Dp, maxDiameter: Dp, wantsExtras: Boolean): NavClusterLayout {
    fun diameterFor(corner: Dp, extras: Boolean): Dp {
        val height = maxHeight - if (extras) corner + CLUSTER_GAP else 0.dp
        return min(min(maxWidth, height), min(maxDiameter, cornerFitDiameter(maxWidth, corner))).coerceAtLeast(0.dp)
    }
    var corner = CORNER_BUTTON
    var extras = wantsExtras
    var diameter = diameterFor(corner, extras)
    if (diameter < COMFORT_DIAMETER) {
        corner = (CORNER_BUTTON * (diameter / COMFORT_DIAMETER)).coerceIn(MIN_TOUCH, CORNER_BUTTON)
        diameter = diameterFor(corner, extras)
        if (extras && diameter < MIN_KEYS_DIAMETER) {
            extras = false
            diameter = diameterFor(corner, false)
        }
    }
    val (arrow, ok) = dpadKeys(diameter)
    return NavClusterLayout(diameter, corner, extras, corners = diameter >= corner * 2, arrow = arrow, ok = ok)
}

/**
 * Flèche et OK sans chevauchement : de la marge à l'OK, flèche + OK / 2 ≤ 0,47 × diamètre.
 * 48 dp minimum tant que la roue le permet, proportionnels en deçà.
 */
internal fun dpadKeys(diameter: Dp): Pair<Dp, Dp> {
    val half = diameter * (0.5f - INSET_RATIO)
    val arrow = (diameter * ARROW_RATIO).coerceAtLeast(MIN_TOUCH)
    val okFit = (half - arrow) * 2
    if (okFit >= MIN_TOUCH) return arrow to min((diameter * OK_RATIO).coerceAtLeast(CORNER_BUTTON), okFit)
    return diameter * ARROW_RATIO to diameter * OK_RATIO
}

/**
 * Plus grand diamètre de roue, dans une zone de largeur [width] et de hauteur égale au diamètre,
 * qui laisse dans chaque coin une touche ronde de taille [button] sans chevauchement :
 * (width − b)² / 4 + (d − b)² / 4 ≥ (d + b)² / 4, soit d ≤ (width − b)² / (4·b).
 */
internal fun cornerFitDiameter(width: Dp, button: Dp): Dp {
    val free = (width - button).value.coerceAtLeast(0f)
    return (free * free / (4f * button.value)).dp
}

@Composable
private fun DPad(layout: NavClusterLayout, keys: Set<RemoteKey>, press: (RemoteKey) -> Unit, modifier: Modifier = Modifier) {
    val diameter = layout.diameter
    val arrow = layout.arrow
    val inset = diameter * INSET_RATIO
    Box(
        modifier.size(diameter).background(MaterialTheme.colorScheme.surfaceContainerHighest, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        DPadArrow(Icons.Filled.KeyboardArrowUp, stringResource(R.string.remote_key_up), RemoteKey.UP, keys, press, arrow, Modifier.align(Alignment.TopCenter).padding(top = inset))
        DPadArrow(Icons.Filled.KeyboardArrowDown, stringResource(R.string.remote_key_down), RemoteKey.DOWN, keys, press, arrow, Modifier.align(Alignment.BottomCenter).padding(bottom = inset))
        DPadArrow(Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(R.string.remote_key_left), RemoteKey.LEFT, keys, press, arrow, Modifier.align(Alignment.CenterStart).padding(start = inset))
        DPadArrow(Icons.AutoMirrored.Filled.KeyboardArrowRight, stringResource(R.string.remote_key_right), RemoteKey.RIGHT, keys, press, arrow, Modifier.align(Alignment.CenterEnd).padding(end = inset))
        val haptic = LocalHapticFeedback.current
        val okDescription = stringResource(R.string.remote_key_ok_description)
        Surface(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                press(RemoteKey.SELECT)
            },
            enabled = RemoteKey.SELECT in keys,
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            shadowElevation = 2.dp,
            modifier = Modifier.size(layout.ok).semantics {
                contentDescription = okDescription
                role = Role.Button
            },
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.remote_key_ok), fontSize = (diameter.value * 0.075f).coerceIn(16f, 30f).sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun DPadArrow(
    icon: ImageVector,
    label: String,
    key: RemoteKey,
    keys: Set<RemoteKey>,
    press: (RemoteKey) -> Unit,
    size: Dp,
    modifier: Modifier,
) {
    val haptic = LocalHapticFeedback.current
    Surface(
        onClick = {
            haptic.performHapticFeedback(HapticFeedbackType.VirtualKey)
            press(key)
        },
        enabled = key in keys,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        // Flèche indisponible pour cet appareil : grisée (opacité Material des contenus désactivés).
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant.let { if (key in keys) it else it.copy(alpha = DISABLED_CONTENT_ALPHA) },
        modifier = modifier.size(size).semantics { role = Role.Button },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = label, modifier = Modifier.size(size * 0.6f))
        }
    }
}

/** Les sauts de 30 s disparaissent quand les flèches du pavé les font déjà ([showsSeekButtons]). */
@Composable
fun TransportGrid(
    keys: Set<RemoteKey>,
    isPlaying: Boolean,
    seekStep: Boolean,
    actions: RemoteActions,
    modifier: Modifier = Modifier,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            KeyButton(Icons.Filled.SkipPrevious, stringResource(R.string.remote_key_previous), RemoteKey.PREVIOUS, keys, actions.press, size = 72.dp)
            KeyButton(
                if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                stringResource(if (isPlaying) R.string.remote_key_pause else R.string.remote_key_play),
                RemoteKey.PLAY_PAUSE, keys, actions.press, size = 96.dp, emphasized = true,
            )
            KeyButton(Icons.Filled.SkipNext, stringResource(R.string.remote_key_next), RemoteKey.NEXT, keys, actions.press, size = 72.dp)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            val seekButtons = showsSeekButtons(seekStep, keys)
            if (seekButtons) {
                RemoteIconButton(Icons.Filled.Replay30, stringResource(R.string.remote_key_back_30), { actions.seekBy(-SEEK_STEP_MS) }, size = 72.dp)
            } else if (!seekStep) {
                KeyButton(Icons.Filled.FastRewind, stringResource(R.string.remote_key_rewind), RemoteKey.REWIND, keys, actions.press, size = 72.dp)
            }
            KeyButton(Icons.Filled.Stop, stringResource(R.string.remote_key_stop), RemoteKey.STOP, keys, actions.press, size = 72.dp)
            if (seekButtons) {
                RemoteIconButton(Icons.Filled.Forward30, stringResource(R.string.remote_key_forward_30), { actions.seekBy(SEEK_STEP_MS) }, size = 72.dp)
            } else if (!seekStep) {
                KeyButton(Icons.Filled.FastForward, stringResource(R.string.remote_key_fast_forward), RemoteKey.FAST_FORWARD, keys, actions.press, size = 72.dp)
            }
        }
    }
}

internal data class TransportLayout(
    val main: Dp,
    val side: Dp,
    /** Arrêt et sauts sous précédent / lecture / suivant. */
    val twoRows: Boolean,
)

/**
 * Tailles des touches de lecture pour une largeur [width] : nominales, puis réduites jusqu'à 48 dp,
 * puis sur deux rangées (la dernière touche, Stop, serait sinon écrasée). [sideButtons] : touches de saut présentes.
 */
internal fun transportLayout(width: Dp, sideButtons: Boolean): TransportLayout {
    val count = if (sideButtons) 5 else 3
    val main = if (sideButtons) 68.dp else 80.dp
    val side = if (sideButtons) 52.dp else 64.dp
    val nominal = main + side * count
    if (width >= nominal) return TransportLayout(main, side, twoRows = false)
    val smallSide = (side * (width / nominal)).coerceAtLeast(MIN_TOUCH)
    val smallMain = width - smallSide * count
    if (smallMain >= MIN_MAIN_TRANSPORT) return TransportLayout(smallMain, smallSide, twoRows = false)
    return TransportLayout(68.dp, 52.dp, twoRows = true)
}

/** En deçà, Lecture ne se distinguerait plus de ses voisines. */
private val MIN_MAIN_TRANSPORT = 56.dp

/**
 * Sans saut relatif, −30/+30 cèdent la place au retour / à l'avance rapides ; avec les flèches
 * gauche/droite, ils disparaissent ([showsSeekButtons]). Moins de touches, plus grandes ([transportLayout]).
 */
@Composable
fun TransportRow(
    keys: Set<RemoteKey>,
    isPlaying: Boolean,
    seekStep: Boolean,
    actions: RemoteActions,
    modifier: Modifier = Modifier,
) {
    val seekButtons = showsSeekButtons(seekStep, keys)
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val layout = transportLayout(maxWidth, sideButtons = seekButtons || !seekStep)
        val size = layout.side
        val previous = @Composable {
            KeyButton(Icons.Filled.SkipPrevious, stringResource(R.string.remote_key_previous), RemoteKey.PREVIOUS, keys, actions.press, size = size)
        }
        val back = @Composable {
            if (seekButtons) {
                RemoteIconButton(Icons.Filled.Replay30, stringResource(R.string.remote_key_back_30), { actions.seekBy(-SEEK_STEP_MS) }, size = size)
            } else if (!seekStep) {
                KeyButton(Icons.Filled.FastRewind, stringResource(R.string.remote_key_rewind), RemoteKey.REWIND, keys, actions.press, size = size)
            }
        }
        val playPause = @Composable {
            KeyButton(
                if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                stringResource(if (isPlaying) R.string.remote_key_pause else R.string.remote_key_play),
                RemoteKey.PLAY_PAUSE, keys, actions.press, size = layout.main, emphasized = true,
            )
        }
        val forward = @Composable {
            if (seekButtons) {
                RemoteIconButton(Icons.Filled.Forward30, stringResource(R.string.remote_key_forward_30), { actions.seekBy(SEEK_STEP_MS) }, size = size)
            } else if (!seekStep) {
                KeyButton(Icons.Filled.FastForward, stringResource(R.string.remote_key_fast_forward), RemoteKey.FAST_FORWARD, keys, actions.press, size = size)
            }
        }
        val next = @Composable {
            KeyButton(Icons.Filled.SkipNext, stringResource(R.string.remote_key_next), RemoteKey.NEXT, keys, actions.press, size = size)
        }
        val stop = @Composable {
            KeyButton(Icons.Filled.Stop, stringResource(R.string.remote_key_stop), RemoteKey.STOP, keys, actions.press, size = size)
        }
        if (layout.twoRows) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ButtonsRow { previous(); playPause(); next() }
                ButtonsRow { back(); stop(); forward() }
            }
        } else {
            ButtonsRow { previous(); back(); playPause(); forward(); next(); stop() }
        }
    }
}

@Composable
private fun ButtonsRow(buttons: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) { buttons() }
}

/** Curseur si l'appareil publie son volume ; sinon volume − et volume +. */
@Composable
fun VolumeRow(
    keys: Set<RemoteKey>,
    capabilities: Set<Capability>,
    volumePercent: Int?,
    actions: RemoteActions,
    modifier: Modifier = Modifier,
) {
    val slider = Capability.VOLUME in capabilities && volumePercent != null
    val anyKey = keys.any { it == RemoteKey.VOLUME_UP || it == RemoteKey.VOLUME_DOWN || it == RemoteKey.MUTE }
    if (!slider && !anyKey) return
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val volumeDown = stringResource(R.string.remote_key_volume_down)
        val volumeUp = stringResource(R.string.remote_key_volume_up)
        if (RemoteKey.MUTE in keys) KeyButton(Icons.AutoMirrored.Filled.VolumeOff, stringResource(R.string.remote_key_mute), RemoteKey.MUTE, keys, actions.press, size = 56.dp)
        if (slider) {
            VolumeSlider(volumePercent, actions.setVolume, Modifier.weight(1f))
        } else {
            Spacer(Modifier.weight(1f))
            KeyButton(Icons.AutoMirrored.Filled.VolumeDown, volumeDown, RemoteKey.VOLUME_DOWN, keys, actions.press)
            KeyButton(Icons.AutoMirrored.Filled.VolumeUp, volumeUp, RemoteKey.VOLUME_UP, keys, actions.press)
            Spacer(Modifier.weight(1f))
        }
    }
}

/** Sans curseur : volume + en haut, volume − en bas. */
@Composable
fun VolumeColumn(
    keys: Set<RemoteKey>,
    capabilities: Set<Capability>,
    volumePercent: Int?,
    actions: RemoteActions,
    modifier: Modifier = Modifier,
) {
    val slider = Capability.VOLUME in capabilities && volumePercent != null
    val anyKey = keys.any { it == RemoteKey.VOLUME_UP || it == RemoteKey.VOLUME_DOWN || it == RemoteKey.MUTE }
    if (!slider && !anyKey) return
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!slider && RemoteKey.VOLUME_UP in keys) {
            KeyButton(Icons.AutoMirrored.Filled.VolumeUp, stringResource(R.string.remote_key_volume_up), RemoteKey.VOLUME_UP, keys, actions.press, size = 56.dp)
        }
        if (slider) VolumeSlider(volumePercent, actions.setVolume, Modifier.weight(1f), vertical = true) else Spacer(Modifier.weight(1f))
        if (!slider && RemoteKey.VOLUME_DOWN in keys) {
            KeyButton(Icons.AutoMirrored.Filled.VolumeDown, stringResource(R.string.remote_key_volume_down), RemoteKey.VOLUME_DOWN, keys, actions.press, size = 56.dp)
        }
        if (RemoteKey.MUTE in keys) {
            KeyButton(Icons.AutoMirrored.Filled.VolumeOff, stringResource(R.string.remote_key_mute), RemoteKey.MUTE, keys, actions.press, size = 56.dp)
        }
    }
}

/** Fait pivoter un composant horizontal d'un quart de tour (bas → haut), dimensions échangées. */
private fun Modifier.verticalRotation(): Modifier = this
    .graphicsLayer {
        rotationZ = 270f
        transformOrigin = TransformOrigin(0f, 0f)
    }
    .layout { measurable, constraints ->
        val placeable = measurable.measure(
            Constraints(
                minWidth = constraints.minHeight,
                maxWidth = constraints.maxHeight,
                minHeight = constraints.minWidth,
                maxHeight = constraints.maxWidth,
            ),
        )
        layout(placeable.height, placeable.width) { placeable.place(-placeable.width, 0) }
    }

@Composable
private fun VolumeSlider(volume: Int, onChange: (Int) -> Unit, modifier: Modifier = Modifier, vertical: Boolean = false) {
    // Pas de remember(volume) : une valeur reçue pendant le glissement réinitialiserait le curseur.
    val slider = remember { RemoteSliderState(tolerance = 1f) }
    val remote = volume.toFloat()
    LaunchedEffect(remote) { slider.onRemoteValue(remote) }
    PendingExpiry(slider)
    val shown = slider.displayed(remote).coerceIn(0f, 100f)
    val percent = shown.roundToInt()
    val description = stringResource(R.string.remote_volume_description, percent)
    val label = @Composable { padding: Modifier ->
        Text(
            stringResource(R.string.remote_volume_percent, percent),
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            softWrap = false,
            modifier = padding,
        )
    }
    val bar = @Composable { barModifier: Modifier ->
        Slider(
            value = shown,
            onValueChange = slider::onDrag,
            onValueChangeFinished = { slider.onDragFinished()?.let { onChange(it.roundToInt()) } },
            valueRange = 0f..100f,
            modifier = barModifier.semantics { contentDescription = description },
        )
    }
    if (vertical) {
        Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
            label(Modifier.padding(bottom = 4.dp))
            bar(Modifier.weight(1f).verticalRotation())
        }
    } else {
        Row(modifier, verticalAlignment = Alignment.CenterVertically) {
            bar(Modifier.weight(1f))
            label(Modifier.padding(start = 8.dp).widthIn(min = 52.dp))
        }
    }
}

/** Abandonne la valeur en attente si l'appareil ne la confirme pas à temps. */
@Composable
internal fun PendingExpiry(slider: RemoteSliderState) {
    val pending = slider.pending
    LaunchedEffect(pending) {
        if (pending != null) {
            delay(PENDING_TIMEOUT_MS)
            slider.expirePending()
        }
    }
}

internal const val SEEK_TOLERANCE_MS = 3_000f
private const val PENDING_TIMEOUT_MS = 4_000L

private const val DISABLED_CONTENT_ALPHA = 0.38f
