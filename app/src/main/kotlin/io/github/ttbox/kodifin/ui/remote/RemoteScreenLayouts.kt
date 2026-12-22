package io.github.ttbox.kodifin.ui.remote

import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.CloseFullscreen
import io.github.ttbox.kodifin.model.DeviceKind
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.Cast
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.blur
import android.os.Build
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.background
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.SettingsRemote
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.TextButton
import io.github.ttbox.kodifin.ui.text.asString
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.ttbox.kodifin.model.Capability
import io.github.ttbox.kodifin.model.UiCommand
import kotlinx.coroutines.launch
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.text.text

internal val RemoteTab.icon: ImageVector
    get() = when (this) {
        RemoteTab.REMOTE -> Icons.Filled.SettingsRemote
        RemoteTab.NOW_PLAYING -> Icons.Filled.PlayCircle
        RemoteTab.INFO -> Icons.Filled.Movie
        RemoteTab.QUEUE -> Icons.AutoMirrored.Filled.QueueMusic
        RemoteTab.LIBRARY -> Icons.Filled.VideoLibrary
    }

/** Signale au ViewModel les volets visibles (chargement à l'ouverture) et gère le retour en bibliothèque. */
@Composable
private fun PanelsEffect(content: RemoteContent, layout: RemoteLayout, selected: RemoteTab?) {
    val visible = RemoteLayouts.visiblePanels(layout, selected, content.features, PanePreferences.detailsInPane)
    LaunchedEffect(visible, content.state.connected) { content.vm.setVisiblePanels(visible) }
    BackHandler(enabled = RemotePanel.LIBRARY in visible && content.state.library.path.isNotEmpty()) {
        content.vm.library.back()
    }
}

@Composable
internal fun PhoneLayout(content: RemoteContent) {
    val tabs = RemoteLayouts.phoneTabs(content.state.capabilities, content.features)
    val currentTabs by rememberUpdatedState(tabs)
    val pager = rememberPagerState(pageCount = { currentTabs.size })
    val scope = rememberCoroutineScope()
    val selected = tabs.getOrNull(pager.currentPage)
    PanelsEffect(content, RemoteLayout.PHONE, selected)
    Column(Modifier.fillMaxSize()) {
        if (tabs.size > 1) {
            PhoneTabs(tabs, pager.currentPage) { scope.launch { pager.animateScrollToPage(it) } }
        }
        HorizontalPager(pager, modifier = Modifier.weight(1f), key = { tabs.getOrNull(it) ?: it }) { page ->
            when (tabs.getOrNull(page)) {
                RemoteTab.REMOTE, null -> RemotePage(content)
                RemoteTab.NOW_PLAYING -> Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    PlaybackHeader(content)
                    PlaybackDetails(content.features, content.state.mediaDetails, content.keys, content.playbackActions, content.actions.press)
                }
                RemoteTab.INFO -> InfoContent(content)
                RemoteTab.QUEUE -> QueueContent(content)
                RemoteTab.LIBRARY -> LibraryContent(content)
            }
        }
    }
}

@Composable
private fun PhoneTabs(tabs: List<RemoteTab>, current: Int, onSelect: (Int) -> Unit) {
    val style = MaterialTheme.typography.labelMedium
    val labels = tabs.map { stringResource(it.shortRes) }
    val measurer = rememberTextMeasurer()
    val widths = remember(labels, style, measurer) { labels.map { measurer.measure(it, style, maxLines = 1).size.width.toFloat() } }
    BoxWithConstraints {
        val showLabels = RemoteLayouts.labelsFit(constraints.maxWidth.toFloat(), widths, with(LocalDensity.current) { TAB_LABEL_PADDING.toPx() })
        PrimaryTabRow(selectedTabIndex = current.coerceIn(0, tabs.lastIndex)) {
            tabs.forEachIndexed { index, tab ->
                val description = stringResource(tab.labelRes)
                // Contenu libre : les 16 dp que Tab réserve autour du texte tronqueraient cinq onglets à 360 dp.
                Tab(selected = index == current, onClick = { onSelect(index) }) {
                    Column(
                        Modifier.padding(horizontal = TAB_LABEL_PADDING, vertical = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (showLabels) {
                            Icon(tab.icon, contentDescription = null)
                            Text(labels[index], Modifier.clearAndSetSemantics { contentDescription = description }, style = style, maxLines = 1)
                        } else {
                            WithTooltip(description) { Icon(tab.icon, contentDescription = description) }
                        }
                    }
                }
            }
        }
    }
}

private val TAB_LABEL_PADDING = 4.dp

/** Plus petit pavé qui garde ses touches de coin (Menu, Accueil, Retour, Info) à leur taille normale. */
private val MIN_PAD_HEIGHT = 180.dp

/**
 * Pavé entre le bandeau ([above]) et les touches de lecture et de volume : il prend la place restante
 * d'une zone haute de [viewport] px, et la colonne défile s'il n'y en a pas assez.
 */
@Composable
private fun PadColumn(content: RemoteContent, viewport: Int, gap: Dp, above: @Composable () -> Unit = {}) {
    Layout(
        contents = listOf<@Composable () -> Unit>(
            above,
            { NavigationFor(content, Modifier.fillMaxSize()) },
            {
                if (content.playbackRows) TransportFor(content)
                VolumeFor(content)
            },
        ),
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
    ) { (aboveItems, padItems, belowItems), constraints ->
        val loose = constraints.copy(minHeight = 0)
        val spacing = gap.roundToPx()
        val top = aboveItems.map { it.measure(loose) }
        val bottom = belowItems.map { it.measure(loose) }
        val others = (top + bottom).sumOf { it.height + spacing }
        val padHeight = RemoteLayouts.padHeight(viewport, others, MIN_PAD_HEIGHT.roundToPx())
        val pad = padItems.map { it.measure(Constraints.fixed(constraints.maxWidth, padHeight)) }
        layout(constraints.maxWidth, others + padHeight) {
            var y = 0
            top.forEach { it.placeRelative(0, y); y += it.height + spacing }
            pad.forEach { it.placeRelative(0, y) }
            y += padHeight + spacing
            bottom.forEach { it.placeRelative(0, y); y += it.height + spacing }
        }
    }
}

/**
 * Page « Télécommande » du téléphone : le pavé prend toute la place restante ([PadColumn]).
 * En paysage (téléphone couché), bandeau et transport passent à gauche du pavé.
 */
@Composable
private fun RemotePage(content: RemoteContent) {
    BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp)) {
        if (maxWidth > maxHeight) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ProgressFor(content)
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(
                        Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
                    ) { if (content.playbackRows) TransportFor(content); VolumeFor(content) }
                    NavigationFor(content, Modifier.weight(1f).fillMaxHeight())
                }
            }
        } else {
            PadColumn(content, constraints.maxHeight, gap = 8.dp) { BannerFor(content) }
        }
    }
}

/** Tablette en portrait : télécommande à gauche, volet à onglets (lecture, file, bibliothèque) à droite. */
@Composable
internal fun TabletPortraitLayout(content: RemoteContent, sideTab: RemoteTab?, onSideTab: (RemoteTab) -> Unit) {
    val tabs = RemoteLayouts.sideTabs(RemoteLayout.TABLET_PORTRAIT, content.features)
    val hidden = PanePreferences.hidden && tabs.isNotEmpty()
    val selected = RemoteLayouts.selectedTab(tabs, sideTab)
    var expanded by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = expanded && tabs.isNotEmpty()) { expanded = false }
    PanelsEffect(content, RemoteLayout.TABLET_PORTRAIT, selected.takeUnless { hidden })
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
    ProgressFor(content)
    if (expanded && !hidden && tabs.isNotEmpty()) {
        if (content.playbackRows) TransportFor(content)
        SidePane(content, tabs, selected, onSideTab, Modifier.weight(1f).fillMaxWidth(), expanded = true, onHide = { expanded = false; PanePreferences.hidden = true }) { expanded = false }
        return@Column
    }
    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally)) {
        val remoteModifier = if (tabs.isEmpty()) Modifier.widthIn(max = 560.dp) else Modifier.weight(1f)
        BoxWithConstraints(remoteModifier.fillMaxHeight()) { PadColumn(content, constraints.maxHeight, gap = 12.dp) }
        if (hidden) {
            PaneRail(tabs) { onSideTab(it); PanePreferences.hidden = false }
        } else if (tabs.isNotEmpty()) {
            SidePane(content, tabs, selected, onSideTab, Modifier.weight(1f).fillMaxHeight(), onHide = { PanePreferences.hidden = true }) { expanded = true }
        }
    }
    }
}

/** Tablette en paysage : lecture en cours et pistes | pavé directionnel | file d'attente ou bibliothèque. */
@Composable
internal fun TabletLandscapeLayout(content: RemoteContent, sideTab: RemoteTab?, onSideTab: (RemoteTab) -> Unit) {
    val detailsInPane = PanePreferences.detailsInPane
    val tabs = RemoteLayouts.sideTabs(RemoteLayout.TABLET_LANDSCAPE, content.features, detailsInPane)
    val hidden = PanePreferences.hidden && tabs.isNotEmpty()
    val selected = RemoteLayouts.selectedTab(tabs, sideTab)
    var expanded by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = expanded && tabs.isNotEmpty()) { expanded = false }
    PanelsEffect(content, RemoteLayout.TABLET_LANDSCAPE, selected.takeUnless { hidden })
    val detailsBack = { PanePreferences.detailsInPane = false }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
    ProgressFor(content)
    if (expanded && !hidden && tabs.isNotEmpty()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            if (content.playbackRows) Box(Modifier.weight(1f)) { TransportFor(content) }
            Box(Modifier.weight(1f)) { VolumeFor(content) }
        }
        SidePane(content, tabs, selected, onSideTab, Modifier.weight(1f).fillMaxWidth(), expanded = true, onHide = { expanded = false; PanePreferences.hidden = true }, onDetailsBack = detailsBack) { expanded = false }
        return@Column
    }
    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        val leftDetails = !detailsInPane && content.features.hasPlaybackDetails
        if (!leftDetails) {
            Row(Modifier.weight(1f).fillMaxHeight(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                VolumeColumn(
                    content.keys, content.state.capabilities, content.state.playback?.volumePercent, content.actions,
                    Modifier.fillMaxHeight().padding(vertical = 8.dp),
                )
                if (content.playbackRows) {
                    TransportGrid(
                        content.keys, content.state.playback?.isPlaying == true, content.features.seekStep, content.actions,
                        Modifier.weight(1f).fillMaxHeight(),
                    )
                }
            }
        } else Column(
            Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (content.playbackRows) TransportFor(content)
            VolumeFor(content)
            run {
                // Détails masquables : ils passent alors dans le volet de droite (onglet « Lecture »).
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.weight(1f))
                    val moveLabel = stringResource(R.string.remote_details_to_pane)
                    WithTooltip(moveLabel) {
                        IconButton(onClick = {
                            PanePreferences.detailsInPane = true
                            PanePreferences.hidden = false
                            onSideTab(RemoteTab.NOW_PLAYING)
                        }) { Icon(Icons.Filled.VisibilityOff, contentDescription = moveLabel) }
                    }
                }
                PlaybackDetails(content.features, content.state.mediaDetails, content.keys, content.playbackActions, content.actions.press)
            }
        }
        Column(Modifier.weight(1.1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            NavigationFor(content, Modifier.weight(1f).fillMaxWidth())
            // Déplacées avec les détails dans l'onglet « Lecture » du volet de droite.
            if (!detailsInPane) MoreCommandsCard(content)
        }
        if (hidden) {
            PaneRail(tabs) { onSideTab(it); PanePreferences.hidden = false }
        } else if (tabs.isNotEmpty()) {
            SidePane(content, tabs, selected, onSideTab, Modifier.weight(1f).fillMaxHeight(), onHide = { PanePreferences.hidden = true }, onDetailsBack = detailsBack) { expanded = true }
        }
    }
    }
}

@Composable
private fun PaneRail(tabs: List<RemoteTab>, onShow: (RemoteTab) -> Unit) {
    Surface(
        Modifier.fillMaxHeight().width(64.dp),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.88f),
    ) {
        Column(Modifier.padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            tabs.forEach { tab ->
                val showLabel = stringResource(R.string.remote_show_pane, stringResource(tab.labelRes))
                WithTooltip(showLabel) {
                    IconButton(onClick = { onShow(tab) }) { Icon(tab.icon, contentDescription = showLabel) }
                }
            }
        }
    }
}

/** [onToggleExpand] : agrandit le volet à toute la largeur, ou le réduit. */
@Composable
private fun SidePane(
    content: RemoteContent,
    tabs: List<RemoteTab>,
    selected: RemoteTab?,
    onSelect: (RemoteTab) -> Unit,
    modifier: Modifier,
    expanded: Boolean = false,
    onHide: () -> Unit,
    /** Paysage : remet l'onglet « Lecture » dans la colonne de gauche ; `null` : sans objet. */
    onDetailsBack: (() -> Unit)? = null,
    onToggleExpand: () -> Unit,
) {
    Surface(modifier, shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.88f)) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (tabs.size > 1) {
                    // Volet étroit avec trois onglets ou plus : icônes seules (libellés tronqués sinon).
                    val iconsOnly = !expanded && tabs.size >= 3
                    PrimaryTabRow(selectedTabIndex = tabs.indexOf(selected).coerceAtLeast(0), modifier = Modifier.weight(1f)) {
                        tabs.forEach { tab ->
                            val label = stringResource(tab.labelRes)
                            Tab(
                                selected = tab == selected,
                                onClick = { onSelect(tab) },
                                text = if (iconsOnly) null else ({ Text(stringResource(tab.shortRes), maxLines = 1, overflow = TextOverflow.Ellipsis) }),
                                icon = {
                                    // Libellé visible : TalkBack le lit déjà, l'icône reste muette.
                                    if (iconsOnly) WithTooltip(label) { Icon(tab.icon, contentDescription = label) }
                                    else Icon(tab.icon, contentDescription = null)
                                },
                            )
                        }
                    }
                } else {
                    Text(
                        selected?.let { stringResource(it.labelRes) }.orEmpty(),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f).padding(start = 16.dp).semantics { heading() },
                    )
                }
                if (onDetailsBack != null && selected == RemoteTab.NOW_PLAYING) {
                    val backLabel = stringResource(R.string.remote_details_to_left)
                    WithTooltip(backLabel) {
                        IconButton(onClick = onDetailsBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = backLabel)
                        }
                    }
                }
                val expandLabel = stringResource(if (expanded) R.string.remote_pane_collapse else R.string.remote_pane_expand)
                WithTooltip(expandLabel) {
                    IconButton(onClick = onToggleExpand) {
                        Icon(if (expanded) Icons.Filled.CloseFullscreen else Icons.Filled.OpenInFull, contentDescription = expandLabel)
                    }
                }
                val hideLabel = stringResource(R.string.remote_pane_hide)
                WithTooltip(hideLabel) {
                    IconButton(onClick = onHide) {
                        Icon(Icons.Filled.VisibilityOff, contentDescription = hideLabel)
                    }
                }
            }
            Box(Modifier.weight(1f)) {
                when (selected) {
                    RemoteTab.NOW_PLAYING -> Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        PlaybackDetails(content.features, content.state.mediaDetails, content.keys, content.playbackActions, content.actions.press)
                        // Paysage, détails déplacés : « Plus de commandes » les accompagne.
                        if (onDetailsBack != null) MoreCommandsCard(content)
                    }
                    RemoteTab.INFO -> InfoContent(content)
                    RemoteTab.QUEUE -> QueueContent(content)
                    RemoteTab.LIBRARY -> LibraryContent(content)
                    RemoteTab.REMOTE, null -> Unit
                }
            }
        }
    }
}

/**
 * Carte dépliante « Plus de commandes » : commandes d'interface hors OSD, menu contextuel et
 * simple bascule plein écran (déjà sous le pavé) ; le plein écran explicite (Kodi) y reste.
 */
@Composable
private fun MoreCommandsCard(content: RemoteContent) {
    val onPad = buildSet {
        add(UiCommand.OSD)
        add(UiCommand.CONTEXT_MENU)
        if (content.navigation && !content.features.fullscreen) add(UiCommand.FULLSCREEN)
    }
    val extra = content.features.uiCommands - onPad
    if (extra.isEmpty()) return
    CollapsibleCard(
        stringResource(R.string.remote_more_commands),
        summary = pluralStringResource(R.plurals.remote_device_commands_count, extra.size, extra.size),
        modifier = Modifier.fillMaxWidth(),
    ) {
        UiCommandChips(
            extra, content.actions.uiCommand, Modifier.fillMaxWidth(),
            fullscreen = content.state.fullscreen,
            onFullscreen = content.vm::setFullscreen.takeIf { content.features.fullscreen },
        )
    }
}

@Composable
private fun BannerFor(content: RemoteContent) {
    val playback = content.state.playback ?: return
    NowPlayingBanner(
        playback = playback,
        canSeek = Capability.SEEK in content.state.capabilities,
        onSeek = content.actions.seekTo,
        details = content.state.mediaDetails,
    )
}

@Composable
private fun ProgressFor(content: RemoteContent) {
    val playback = content.state.playback ?: return
    val details = content.state.mediaDetails
    val titles = nowPlayingTitles(playback)
    val status = when {
        playback.isPlaying -> stringResource(R.string.remote_status_playing)
        playback.title != null -> stringResource(R.string.remote_status_paused)
        else -> null
    }
    ProgressCard(
        title = titles.title,
        subtitle = titles.subtitle,
        status = status,
        positionMs = playback.positionMs,
        durationMs = playback.durationMs,
        chapters = details?.chapters.orEmpty(),
        canSeek = Capability.SEEK in content.state.capabilities,
        onSeek = content.actions.seekTo,
    )
}

@Composable
private fun PlaybackHeader(content: RemoteContent) {
    BannerFor(content)
    if (content.playbackRows) TransportFor(content)
}

@Composable
private fun TransportFor(content: RemoteContent) {
    TransportRow(content.keys, content.state.playback?.isPlaying == true, content.features.seekStep, content.actions)
}

@Composable
private fun VolumeFor(content: RemoteContent) {
    VolumeRow(content.keys, content.state.capabilities, content.state.playback?.volumePercent, content.actions)
}

@Composable
private fun NavigationFor(content: RemoteContent, modifier: Modifier) {
    if (content.navigation) {
        NavigationCluster(content.keys, content.features.uiCommands, content.actions, modifier)
    } else {
        // Lecteurs sans pavé (Chromecast, DLNA, AirPlay…) : la place revient à la pochette.
        NowPlayingArtwork(content, modifier)
    }
}

@Composable
private fun NowPlayingArtwork(content: RemoteContent, modifier: Modifier) {
    val playback = content.state.playback
    Box(modifier.padding(8.dp), contentAlignment = Alignment.Center) {
        KeyedImage(playback?.artworkKey, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) {
            Surface(Modifier.size(160.dp), shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceVariant) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        if (content.state.device?.kind == DeviceKind.CHROMECAST) Icons.Filled.Cast else Icons.Filled.Speaker,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(72.dp),
                    )
                }
            }
        }
        playback?.appName?.takeIf { it.isNotBlank() }?.let { app ->
            Surface(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp),
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.9f),
            ) {
                Text(app, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
            }
        }
    }
}

/** Fanart très atténué et voilé par un dégradé ; à défaut, la pochette floutée. */
@Composable
internal fun RemoteBackdrop(backdrop: String?, artwork: String?, connected: Boolean = true) {
    if (backdrop == null && artwork == null) return
    val background = MaterialTheme.colorScheme.background
    Box(Modifier.fillMaxSize()) {
        val blurredArtwork: @Composable () -> Unit = {
            if (artwork != null) {
                KeyedImage(
                    artwork, Modifier.fillMaxSize().blur(BACKDROP_BLUR),
                    alpha = artworkBackdropAlpha(Build.VERSION.SDK_INT), retryKey = connected,
                )
            }
        }
        if (backdrop != null) {
            KeyedImage(backdrop, Modifier.fillMaxSize(), alpha = BACKDROP_ALPHA, retryKey = connected, fallback = blurredArtwork)
        } else {
            blurredArtwork()
        }
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(listOf(background.copy(alpha = 0.25f), background.copy(alpha = 0.7f))),
            ),
        )
    }
}

/** Flou léger de la pochette utilisée comme fond (sans fanart) : reconnaissable, sans gêner les commandes. */
private val BACKDROP_BLUR = 3.dp

private const val BACKDROP_ALPHA = 0.35f

/** Pochette nette (pas de flou avant Android 12) : plus atténuée pour ne pas gêner les commandes. */
private const val SHARP_ARTWORK_ALPHA = 0.2f

/** Opacité de la pochette de repli : [Modifier.blur] est sans effet avant l'API 31. */
internal fun artworkBackdropAlpha(sdkInt: Int): Float =
    if (sdkInt >= Build.VERSION_CODES.S) BACKDROP_ALPHA else SHARP_ARTWORK_ALPHA

@Composable
private fun QueueContent(content: RemoteContent) {
    val vm = content.vm
    val queueActions = remember(vm, content.onClearQueue) {
        QueueActions(vm.queue::refresh, vm.queue::play, vm.queue::remove, content.onClearQueue)
    }
    val seriesActions = remember(vm) {
        SeriesActions(
            vm.series::refresh, vm.series::selectSeason, vm::playEntry,
            enqueue = { entry, next -> vm.enqueue(entry, next) },
            info = vm::openItemInfo,
        )
    }
    QueueTabPanel(
        features = content.features,
        queue = content.state.queue,
        series = content.state.series,
        playback = content.state.playback,
        queueActions = queueActions,
        seriesActions = seriesActions,
    )
}

@Composable
private fun InfoContent(content: RemoteContent) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        val state = content.state
        val info = state.nowPlayingInfo
        val error = state.nowPlayingInfoError
        when {
            info != null -> ItemInfoContent(info, showImage = true)
            state.nowPlayingInfoLoading -> Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                InfoMessage(stringResource(R.string.remote_info_loading))
            }
            error != null -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                InfoMessage(stringResource(R.string.remote_info_failed, error.asString()))
                TextButton(onClick = content.vm::retryNowPlayingInfo) { Text(stringResource(R.string.remote_retry)) }
            }
            else -> InfoMessage(
                stringResource(if (state.playback?.title != null) R.string.remote_info_none else R.string.remote_info_nothing_playing),
            )
        }
    }
}

@Composable
private fun InfoMessage(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun LibraryContent(content: RemoteContent) {
    LibraryPanel(
        library = content.state.library,
        listScroll = content.vm.library.listScroll,
        gridScroll = content.vm.library.gridScroll,
        onOpenSection = content.vm.library::openSection,
        onOpenEntry = content.vm.library::openEntry,
        onEnqueue = content.vm::enqueue,
        onBack = { content.vm.library.back() },
        onLoadMore = content.vm.library::loadMore,
        onRetry = content.vm.library::open,
        onRetryPage = content.vm.library::retry,
        onSearch = if (content.features.search) content.vm.search::open else null,
        images = content.features.images,
        onPlay = content.vm::playEntry,
    )
}
