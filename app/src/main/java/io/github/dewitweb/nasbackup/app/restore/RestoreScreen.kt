// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.restore

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.gallery.NasErrorMessage
import io.github.dewitweb.nasbackup.app.gallery.NasFolderRow
import io.github.dewitweb.nasbackup.app.gallery.NasGalleryState
import io.github.dewitweb.nasbackup.app.gallery.NasMediaThumbnail
import io.github.dewitweb.nasbackup.core.media.NasMedia

/** Browses the NAS photo folder per folder; tapping photos/videos selects them for restoring to the phone. */
@Composable
fun RestoreScreen(
    browse: NasGalleryState,
    state: RestoreState,
    onOpenFolder: (String) -> Unit,
    onUp: () -> Unit,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit,
    onToggle: (NasMedia) -> Unit,
    onSelectFolder: (String) -> Unit,
    onClear: () -> Unit,
    onStart: () -> Unit,
    modifier: Modifier = Modifier,
    onDismissFinished: () -> Unit = {},
) {
    BackHandler(enabled = browse.canGoUp, onBack = onUp)
    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (browse.canGoUp) {
                IconButton(onClick = onUp, modifier = Modifier.testTag("restoreUp")) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.gallery_nas_up))
                }
            }
            Text(
                browse.title.ifEmpty { stringResource(R.string.tab_restore) },
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 12.dp),
            )
            IconButton(onClick = onRetry) { Icon(Icons.Default.Refresh, stringResource(R.string.gallery_nas_refresh)) }
        }
        RestoreStatus(state, onDismissFinished)
        Box(Modifier.weight(1f)) {
            when {
                browse.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                browse.error != null -> NasErrorMessage(browse.error, onRetry, onOpenSettings)
                browse.folder != null -> FolderGrid(browse, state, onOpenFolder, onToggle, onSelectFolder)
            }
        }
        SelectionBar(state, onClear, onStart)
    }
}

/** Progress of the running restore, or the result of the last one until it is dismissed. Shown in the NAS tab too. */
@Composable
internal fun RestoreStatus(state: RestoreState, onDismissFinished: () -> Unit) {
    Column {
        state.running?.let { p ->
            Text(stringResource(R.string.restore_progress, p.done, p.total), Modifier.padding(horizontal = 16.dp).testTag("restoreProgress"))
            LinearProgressIndicator(
                progress = { if (p.total == 0) 0f else p.done.toFloat() / p.total },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        if (state.running == null) {
            state.finished?.let { summary ->
                Row(Modifier.fillMaxWidth().padding(start = 16.dp).testTag("restoreFinished"), verticalAlignment = Alignment.CenterVertically) {
                    Text(summary.text, Modifier.weight(1f))
                    TextButton(onClick = onDismissFinished) { Text(stringResource(R.string.restore_finished_dismiss)) }
                }
            }
        }
    }
}

@Composable
private fun FolderGrid(
    browse: NasGalleryState,
    state: RestoreState,
    onOpenFolder: (String) -> Unit,
    onToggle: (NasMedia) -> Unit,
    onSelectFolder: (String) -> Unit,
) {
    val folder = browse.folder ?: return
    LazyVerticalGrid(
        columns = GridCells.Adaptive(96.dp),
        modifier = Modifier.fillMaxSize().testTag("restoreGrid"),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        item(key = "selectFolder", span = { GridItemSpan(maxLineSpan) }) {
            OutlinedButton(
                onClick = { onSelectFolder(folder.path) },
                enabled = !state.collecting,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp).testTag("restoreWholeFolder"),
            ) { Text(stringResource(R.string.restore_whole_folder)) }
        }
        if (folder.folders.isEmpty() && folder.media.isEmpty()) {
            item(key = "empty", span = { GridItemSpan(maxLineSpan) }) {
                Text(stringResource(R.string.gallery_nas_empty), Modifier.padding(16.dp))
            }
        }
        items(folder.folders, key = { it.path }, span = { GridItemSpan(maxLineSpan) }) { f ->
            NasFolderRow(f.name) { onOpenFolder(f.path) }
        }
        items(folder.media, key = { it.path }) { media -> SelectableTile(media, media.path in state.selected, onToggle) }
    }
}

@Composable
private fun SelectableTile(media: NasMedia, selected: Boolean, onToggle: (NasMedia) -> Unit) {
    val border = if (selected) Modifier.border(3.dp, MaterialTheme.colorScheme.primary) else Modifier
    Box(Modifier.fillMaxWidth().aspectRatio(1f).clickable { onToggle(media) }.then(border).testTag("restoreTile:${media.name}")) {
        NasMediaThumbnail(media)
        if (selected) {
            Icon(
                Icons.Default.CheckCircle,
                stringResource(R.string.restore_selected),
                Modifier.align(Alignment.TopEnd).padding(4.dp).size(24.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun SelectionBar(state: RestoreState, onClear: () -> Unit, onStart: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        when {
            state.collecting -> Text(stringResource(R.string.restore_collecting))
            state.collectFailed -> Text(stringResource(R.string.gallery_nas_unreachable))
            state.startFailed -> Text(stringResource(R.string.restore_queue_failed), Modifier.testTag("restoreStartFailed"))
            state.started != null -> Text(pluralStringResource(R.plurals.restore_started, state.started, state.started))
            state.count == 0 -> Text(stringResource(R.string.restore_hint))
        }
        if (state.count > 0 || state.collecting) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onClear) { Text(stringResource(R.string.restore_clear)) }
                Button(
                    onClick = onStart,
                    enabled = state.count > 0 && !state.collecting && !state.starting,
                    modifier = Modifier.weight(1f).testTag("restoreStart"),
                ) { Text(stringResource(R.string.restore_start, state.count)) }
            }
        }
    }
}
