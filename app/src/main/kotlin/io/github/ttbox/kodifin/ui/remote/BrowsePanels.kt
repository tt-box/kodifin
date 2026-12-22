package io.github.ttbox.kodifin.ui.remote

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.ClearAll
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Equalizer
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.ttbox.kodifin.model.MediaEntry
import io.github.ttbox.kodifin.model.MediaSection
import androidx.compose.ui.res.stringResource
import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.ui.text.asString
import io.github.ttbox.kodifin.text.UiText
import io.github.ttbox.kodifin.text.text

@Composable
private fun PanelHeader(
    title: String,
    modifier: Modifier = Modifier,
    navigation: (@Composable () -> Unit)? = null,
    actions: @Composable () -> Unit = {},
) {
    Row(modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        navigation?.invoke()
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp).semantics { heading() },
        )
        actions()
    }
}

/** Titre d'un élément de la file, ou « Élément N » traduit si l'appareil n'en donne aucun. */
internal fun queueItemTitle(title: String, index: Int): UiText =
    if (title.isBlank()) UiText.Res(R.string.remote_queue_item_number, index + 1) else UiText.Raw(title)

@Composable
private fun EmptyText(text: String) {
    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun QueuePanel(
    queue: QueueState,
    onRefresh: () -> Unit,
    onPlay: (Int) -> Unit,
    /** `null` : l'appareil ne permet pas de modifier la file (bouton masqué). */
    onRemove: ((Int) -> Unit)?,
    onClear: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize()) {
        PanelHeader(stringResource(R.string.remote_queue_title, queue.items.size)) {
            val refreshLabel = stringResource(R.string.remote_queue_refresh)
            WithTooltip(refreshLabel) { IconButton(onClick = onRefresh) { Icon(Icons.Filled.Refresh, contentDescription = refreshLabel) } }
            if (onClear != null) {
                val clearLabel = stringResource(R.string.remote_queue_clear)
                WithTooltip(clearLabel) {
                    IconButton(onClick = onClear, enabled = queue.items.isNotEmpty()) {
                        Icon(Icons.Filled.ClearAll, contentDescription = clearLabel)
                    }
                }
            }
        }
        if (queue.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (queue.loaded && queue.items.isEmpty()) EmptyText(stringResource(R.string.remote_queue_empty))
        val listState = rememberLazyListState()
        LaunchedEffect(queue.position) { queue.position?.let { listState.scrollToItem((it - 1).coerceAtLeast(0)) } }
        LazyColumn(state = listState, modifier = Modifier.weight(1f)) {
            itemsIndexed(queue.items, key = { index, item -> "$index:${item.id}" }) { index, item ->
                val current = index == queue.position
                val title = queueItemTitle(item.title, index).asString()
                ListItem(
                    headlineContent = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    supportingContent = item.subtitle?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
                    leadingContent = {
                        if (current) {
                            Icon(Icons.Filled.Equalizer, contentDescription = stringResource(R.string.remote_current), tint = MaterialTheme.colorScheme.primary)
                        } else {
                            Text("${index + 1}", style = MaterialTheme.typography.labelLarge)
                        }
                    },
                    trailingContent = onRemove?.let { remove ->
                        {
                            IconButton(onClick = { remove(index) }) {
                                Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.remote_queue_remove, title))
                            }
                        }
                    },
                    colors = if (current) {
                        ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                    } else {
                        ListItemDefaults.colors()
                    },
                    modifier = Modifier.clickable(onClickLabel = stringResource(R.string.remote_play)) { onPlay(index) },
                )
            }
        }
    }
}

/** Page de dossier en échec : le contenu déjà reçu reste affiché dessous. */
@Composable
internal fun PageError(text: String, enabled: Boolean, onRetry: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onRetry, enabled = enabled) { Text(stringResource(R.string.remote_retry)) }
    }
}

@Composable
internal fun LibraryPanel(
    library: LibraryState,
    listScroll: LevelScrollMemory,
    gridScroll: LevelScrollMemory,
    onOpenSection: (MediaSection) -> Unit,
    onOpenEntry: (MediaEntry) -> Unit,
    onEnqueue: (MediaEntry, Boolean) -> Unit,
    onBack: () -> Unit,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    onRetryPage: () -> Unit,
    modifier: Modifier = Modifier,
    onSearch: (() -> Unit)? = null,
    /** Affiches disponibles : grille au lieu de la liste dès qu'un élément a une image. */
    images: Boolean = false,
    onPlay: (MediaEntry) -> Unit = onOpenEntry,
) {
    val level = library.current
    var sheetEntry by remember { mutableStateOf<MediaEntry?>(null) }
    Column(modifier.fillMaxSize()) {
        if (onSearch != null) SearchLauncher(onSearch)
        PanelHeader(
            title = level?.title?.asString() ?: stringResource(R.string.remote_tab_library),
            navigation = if (level != null) {
                {
                    val parentLabel = stringResource(R.string.remote_library_parent)
                    WithTooltip(parentLabel) { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = parentLabel) } }
                }
            } else {
                null
            },
        ) {
            if (level == null && !library.sectionsLoaded && !library.loading) {
                val reloadLabel = stringResource(R.string.remote_library_reload)
                WithTooltip(reloadLabel) { IconButton(onClick = onRetry) { Icon(Icons.Filled.Refresh, contentDescription = reloadLabel) } }
            }
        }
        if (library.path.size > 1) {
            Text(
                library.path.map { it.title.asString() }.joinToString(" › "),
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
        if (library.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        HorizontalDivider()
        // Une liste par niveau : un dossier ouvert part du haut, le retour au parent retrouve
        // la position qu'il avait.
        val listState = rememberLevelListState(listScroll, library.path.size, level?.id)
        if (level == null) {
            if (library.sectionsLoaded && library.sections.isEmpty()) EmptyText(stringResource(R.string.remote_library_no_sections))
            LazyColumn(state = listState, modifier = Modifier.weight(1f)) {
                items(library.sections, key = { it.id }) { section ->
                    ListItem(
                        headlineContent = { Text(section.text.asString()) },
                        leadingContent = { Icon(Icons.Filled.LibraryMusic, contentDescription = null) },
                        modifier = Modifier.clickable(onClickLabel = stringResource(R.string.remote_open)) { onOpenSection(section) },
                    )
                }
            }
        } else {
            val pageError = level.error
            if (pageError != null) {
                PageError(pageError.asString(), enabled = !library.loading, onRetry = onRetryPage)
            } else if (level.endReached && level.entries.isEmpty()) {
                EmptyText(stringResource(R.string.remote_folder_empty))
            }
            val autoLoad = !level.endReached && pageError == null
            val grid = images && level.entries.any { it.imageKey != null }
            // Hors du `if (grid)` : un dossier qui s'ouvre (encore vide, donc en liste) ne doit pas
            // faire oublier la position de la grille du parent.
            val gridState = rememberLevelGridState(gridScroll, library.path.size, level.id)
            val nearEnd by remember(listState) {
                derivedStateOf {
                    val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
                    last >= listState.layoutInfo.totalItemsCount - LOAD_MORE_THRESHOLD
                }
            }
            LaunchedEffect(nearEnd, level.offset, autoLoad) {
                if (!grid && nearEnd && autoLoad) onLoadMore()
            }
            if (grid) {
                MediaGrid(
                    entries = level.entries,
                    onEntry = { if (it.browsable) onOpenEntry(it) else sheetEntry = it },
                    onEntryLongPress = { sheetEntry = it },
                    state = gridState,
                    onLoadMore = onLoadMore.takeIf { autoLoad },
                    loadedCount = level.offset,
                    modifier = Modifier.weight(1f),
                )
            } else {
                LazyColumn(state = listState, modifier = Modifier.weight(1f)) {
                    itemsIndexed(level.entries, key = { index, entry -> "$index:${entry.id}" }) { _, entry ->
                        LibraryEntryItem(entry, onOpenEntry, onEnqueue)
                    }
                }
            }
        }
    }
    sheetEntry?.let { entry ->
        EntryActionsSheet(entry = entry, onDismiss = { sheetEntry = null }, onPlay = onPlay, onEnqueue = onEnqueue)
    }
}

@Composable
private fun SearchLauncher(onSearch: () -> Unit) {
    Surface(
        onClick = onSearch,
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(22.dp))
            Text(
                stringResource(R.string.remote_search),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 12.dp),
            )
        }
    }
}

@Composable
private fun LibraryEntryItem(entry: MediaEntry, onOpen: (MediaEntry) -> Unit, onEnqueue: (MediaEntry, Boolean) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val title = entry.titleText().asString()
    ListItem(
        headlineContent = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = entry.listCaption().joinedText()?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
        leadingContent = {
            Icon(
                if (entry.browsable) Icons.Filled.Folder else Icons.Filled.PlayArrow,
                contentDescription = stringResource(if (entry.browsable) R.string.remote_folder else R.string.remote_playable),
            )
        },
        trailingContent = if (entry.browsable) {
            null
        } else {
            {
                Box {
                    IconButton(onClick = { menu = true }) {
                        Icon(Icons.AutoMirrored.Filled.PlaylistAdd, contentDescription = stringResource(R.string.remote_enqueue_item, title))
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.remote_play_now)) }, onClick = { menu = false; onOpen(entry) })
                        DropdownMenuItem(text = { Text(stringResource(R.string.remote_play_right_after)) }, onClick = { menu = false; onEnqueue(entry, true) })
                        DropdownMenuItem(text = { Text(stringResource(R.string.remote_add_to_queue)) }, onClick = { menu = false; onEnqueue(entry, false) })
                    }
                }
            }
        },
        modifier = Modifier.clickable(onClickLabel = stringResource(if (entry.browsable) R.string.remote_open else R.string.remote_play)) { onOpen(entry) },
    )
}

private const val LOAD_MORE_THRESHOLD = 10
