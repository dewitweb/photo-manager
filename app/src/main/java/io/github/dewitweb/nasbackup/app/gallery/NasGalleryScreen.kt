// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.restore.RestoreState
import io.github.dewitweb.nasbackup.app.restore.RestoreStatus
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.NasMedia

@Composable
fun NasGalleryScreen(
    state: NasGalleryState,
    onOpenFolder: (String) -> Unit,
    onUp: () -> Unit,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpen: (NasMedia) -> Unit,
    modifier: Modifier = Modifier,
    onLoadMore: () -> Unit = {},
    onToggleLock: (NasMedia) -> Unit = {},
    onViewChange: (continuous: Boolean) -> Unit = {},
    onToggleSort: () -> Unit = {},
    onStartSelection: (NasMedia) -> Unit = {},
    onToggleSelected: (NasMedia) -> Unit = {},
    onShareSelected: () -> Unit = {},
    onCancelSelection: () -> Unit = {},
    /** Restores one file to the phone; null hides "Restore". */
    onRestore: ((NasMedia) -> Unit)? = null,
    onRestoreSelected: (() -> Unit)? = null,
    onDismissRestore: () -> Unit = {},
    /** Progress and result of the background restore, shared with the restore tab. */
    restore: RestoreState? = null,
    onDismissRestoreFinished: () -> Unit = {},
) {
    BackHandler(enabled = state.canGoUp, onBack = onUp)
    BackHandler(enabled = state.selection.active, onBack = onCancelSelection)
    val tiles = NasTileActions(
        selection = state.selection,
        onOpen = { media -> if (state.selection.active) onToggleSelected(media) else onOpen(media) },
        onToggleLock = onToggleLock,
        onSelect = onStartSelection,
        onRestore = onRestore,
    )
    Column(modifier.fillMaxSize()) {
        if (state.selection.active) {
            SelectionBar(state.selection.count, onShareSelected, onCancelSelection, onRestoreSelected, restoreEnabled = !state.restore.queuing)
        } else {
            ViewModeBar(
                byFolder = !state.continuous,
                onChange = { byFolder -> onViewChange(!byFolder) },
                folderSortDescending = state.folderSortDescending,
                onToggleSort = onToggleSort,
            )
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (state.canGoUp) {
                IconButton(onClick = onUp, modifier = Modifier.testTag("nasUp")) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.gallery_nas_up))
                }
            }
            Text(
                state.title.ifEmpty { stringResource(R.string.tab_nas) },
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 12.dp),
            )
            IconButton(onClick = onRetry) { Icon(Icons.Default.Refresh, stringResource(R.string.gallery_nas_refresh)) }
        }
        restore?.let { RestoreStatus(it, onDismissRestoreFinished) }
        NasRestoreMessage(state.restore, onDismissRestore)
        when {
            state.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            state.continuous && state.sections.isNotEmpty() -> ContinuousGrid(state, tiles, onLoadMore, onRetry, onOpenSettings)
            state.error != null -> NasErrorMessage(state.error, onRetry, onOpenSettings)
            state.continuous -> Text(stringResource(R.string.gallery_nas_empty), Modifier.padding(16.dp))
            state.folder != null && state.folder.folders.isEmpty() && state.folder.media.isEmpty() ->
                Text(stringResource(R.string.gallery_nas_empty), Modifier.padding(16.dp))
            state.folder != null -> LazyVerticalGrid(
                columns = GridCells.Adaptive(96.dp),
                modifier = Modifier.fillMaxSize().testTag("nasGrid"),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(state.folder.folders, key = { it.path }, span = { GridItemSpan(maxLineSpan) }) { folder ->
                    NasFolderRow(folder.name) { onOpenFolder(folder.path) }
                }
                items(state.folder.media, key = { it.path }) { media -> MediaTile(media, media.path in state.locked, tiles) }
            }
        }
    }
}

@Composable
private fun ContinuousGrid(
    state: NasGalleryState,
    tiles: NasTileActions,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(96.dp),
        modifier = Modifier.fillMaxSize().testTag("nasGrid"),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        state.sections.forEach { section ->
            item(key = "header:${section.month}", span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    section.month?.let { monthTitle(it) } ?: stringResource(R.string.gallery_nas_other),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
                )
            }
            items(section.media, key = { it.path }) { media -> MediaTile(media, media.path in state.locked, tiles) }
        }
        when {
            state.error != null -> item(key = "error", span = { GridItemSpan(maxLineSpan) }) { NasErrorMessage(state.error, onRetry, onOpenSettings) }
            !state.endReached -> item(key = "more:${state.sections.size}", span = { GridItemSpan(maxLineSpan) }) {
                LaunchedEffect(state.sections.size) { onLoadMore() }
                Box(Modifier.fillMaxWidth().padding(16.dp).testTag("nasLoadingMore"), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
        }
    }
}

@Composable
private fun MediaTile(media: NasMedia, locked: Boolean, tiles: NasTileActions) {
    LockMenuBox(
        locked = locked,
        onToggleLock = { tiles.onToggleLock(media) },
        onClick = { tiles.onOpen(media) },
        onSelect = { tiles.onSelect(media) },
        onRestore = tiles.onRestore?.let { restore -> { restore(media) } },
        modifier = Modifier.fillMaxWidth().aspectRatio(1f).testTag("nasTile:${media.name}"),
    ) {
        NasMediaThumbnail(media)
        if (locked) LockBadge(Modifier.align(Alignment.TopEnd).padding(4.dp))
        if (tiles.selection.active) SelectionMark(media.path in tiles.selection.keys)
    }
}

/** What a tile does on tap and in its long-press menu; a tap toggles the item while selecting. */
private class NasTileActions(
    val selection: Selection,
    val onOpen: (NasMedia) -> Unit,
    val onToggleLock: (NasMedia) -> Unit,
    val onSelect: (NasMedia) -> Unit,
    val onRestore: ((NasMedia) -> Unit)?,
)

/** Whether the restore asked for in this tab is being queued, was queued or could not be queued. */
@Composable
private fun NasRestoreMessage(request: NasRestoreRequest, onDismiss: () -> Unit) {
    val text = when {
        request.queuing -> stringResource(R.string.restore_queuing)
        request.failed -> stringResource(R.string.restore_queue_failed)
        request.started != null -> pluralStringResource(R.plurals.restore_started, request.started, request.started)
        else -> return
    }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp).testTag("nasRestoreMessage"), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f))
        if (!request.queuing) TextButton(onClick = onDismiss) { Text(stringResource(R.string.restore_finished_dismiss)) }
    }
}

/** Thumbnail of a NAS photo/video filling its parent, with a play icon on videos. */
@Composable
internal fun BoxScope.NasMediaThumbnail(media: NasMedia) {
    AsyncImage(
        model = NasThumbnail(media.path, media.entry.size, media.entry.modifiedAt?.toEpochMilli() ?: 0, media.kind),
        contentDescription = media.name,
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant),
    )
    if (media.kind == MediaKind.VIDEO) {
        Icon(Icons.Default.PlayCircle, null, Modifier.align(Alignment.Center).size(32.dp), tint = Color.White)
    }
}

@Composable
internal fun NasFolderRow(name: String, modifier: Modifier = Modifier, count: Int? = null, onClick: () -> Unit) {
    Row(
        modifier.fillMaxWidth().clickable(onClick = onClick).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(Icons.Default.Folder, null)
        Text(name, Modifier.weight(1f))
        count?.let { Text(it.toString()) }
    }
}

@Composable
internal fun NasErrorMessage(error: NasError, onRetry: () -> Unit, onOpenSettings: () -> Unit) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (error) {
            NasError.NOT_CONFIGURED -> {
                Text(stringResource(R.string.status_not_configured))
                Button(onClick = onOpenSettings) { Text(stringResource(R.string.status_go_to_settings)) }
            }
            NasError.NEEDS_USER -> {
                Text(stringResource(R.string.status_verify_needs_user))
                Button(onClick = onOpenSettings) { Text(stringResource(R.string.status_go_to_settings)) }
            }
            NasError.UNREACHABLE -> {
                Text(stringResource(R.string.gallery_nas_unreachable))
                Button(onClick = onRetry, modifier = Modifier.testTag("nasRetry")) { Text(stringResource(R.string.gallery_nas_retry)) }
            }
        }
    }
}
