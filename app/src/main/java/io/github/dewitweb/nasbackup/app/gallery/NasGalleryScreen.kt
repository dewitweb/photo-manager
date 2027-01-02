// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Downloading
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MobileOff
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.QuestionMark
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import coil3.compose.AsyncImage
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.indexing.NasIndexProgress
import io.github.dewitweb.nasbackup.app.indexing.NasIndexRun
import io.github.dewitweb.nasbackup.app.restore.RestoreState
import io.github.dewitweb.nasbackup.app.restore.RestoreStatus
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.NasMedia
import kotlinx.coroutines.launch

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
    /** Restores all photos/videos in a folder and its subfolders; offered on a long press on the folder. */
    onRestoreFolder: ((String) -> Unit)? = null,
    onConfirmRestore: (includeUnknown: Boolean) -> Unit = {},
    onDismissRestore: () -> Unit = {},
    /** Progress and result of the background restore. */
    restore: RestoreState? = null,
    onDismissRestoreFinished: () -> Unit = {},
    index: NasIndexProgress = NasIndexProgress(),
    onIndex: (String) -> Unit = {},
    onCancelIndex: () -> Unit = {},
    onResumeIndex: () -> Unit = {},
    onDiscardIndex: (String, Long) -> Unit = { _, _ -> },
    /** Off while a full-screen viewer covers the gallery: after a recreation the gallery would get Back before the viewer. */
    backEnabled: Boolean = true,
    /** Reads the NAS again; unlike [onRetry], which goes on where loading failed. */
    onRefresh: () -> Unit = {},
    /** Whether the list is at its top; null when this screen is no longer shown. */
    onPlace: (Boolean?) -> Unit = {},
    /** Whether a full-screen viewer covers the gallery. */
    onCovered: (Boolean) -> Unit = {},
) {
    var menu by remember { mutableStateOf(false) }
    var confirmIndex by remember { mutableStateOf<String?>(null) }
    var discardIndex by remember { mutableStateOf<NasIndexRun?>(null) }
    // A list that is loaded as a whole starts at the top, as does another view or folder.
    val gridState = key(state.continuous, state.path, state.loading) { rememberLazyGridState() }
    val scope = rememberCoroutineScope()
    var scrollAfterRefresh by remember { mutableStateOf(false) }
    var refreshesSeen by remember { mutableIntStateOf(state.refreshCount) }
    var autoRefreshesSeen by remember { mutableIntStateOf(state.autoRefreshCount) }
    LaunchedEffect(gridState) { scrollAfterRefresh = false }
    LaunchedEffect(state.refreshCount, state.autoRefreshCount) {
        val refreshed = state.refreshCount != refreshesSeen
        // New items come above the first one shown, so the top is scrolled to once they are in.
        val toTop = refreshed && scrollAfterRefresh || state.autoRefreshCount != autoRefreshesSeen
        if (refreshed) scrollAfterRefresh = false
        refreshesSeen = state.refreshCount
        autoRefreshesSeen = state.autoRefreshCount
        if (toTop) gridState.scrollToItem(0)
    }
    LaunchedEffect(backEnabled) { onCovered(!backEnabled) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(gridState, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                snapshotFlow { gridState.firstVisibleItemIndex == 0 && gridState.firstVisibleItemScrollOffset == 0 }.collect { onPlace(it) }
            } finally {
                onPlace(null)
            }
        }
    }
    BackHandler(enabled = backEnabled && state.canGoUp, onBack = onUp)
    BackHandler(enabled = backEnabled && state.selection.active, onBack = onCancelSelection)
    val tiles = NasTileActions(
        selection = state.selection,
        onOpen = { media -> if (state.selection.active) onToggleSelected(media) else onOpen(media) },
        onToggleLock = onToggleLock,
        onSelect = onStartSelection,
        onRestore = onRestore,
        presence = { media -> state.presenceInfo(media.path) },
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
            // A refresh ends the selection.
            if (!state.selection.active) {
                RefreshButton(state.refreshing, "nas", R.string.gallery_nas_refresh) {
                    scrollAfterRefresh = true
                    scope.launch { gridState.scrollToItem(0) }
                    onRefresh()
                }
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, stringResource(R.string.nas_index_menu)) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.nas_index_all)) },
                        enabled = state.root != null,
                        onClick = { menu = false; confirmIndex = state.root },
                    )
                }
            }
        }
        confirmIndex?.let { path ->
            AlertDialog(
                onDismissRequest = { confirmIndex = null },
                title = { Text(stringResource(R.string.nas_index_all)) },
                text = { Text(stringResource(R.string.nas_index_explanation, path)) },
                confirmButton = { TextButton(onClick = { confirmIndex = null; onIndex(path) }) { Text(stringResource(R.string.nas_index_start)) } },
                dismissButton = { TextButton(onClick = { confirmIndex = null }) { Text(stringResource(R.string.cancel)) } },
            )
        }
        discardIndex?.let { run ->
            AlertDialog(
                onDismissRequest = { discardIndex = null },
                title = { Text(stringResource(R.string.nas_index_discard)) },
                text = { Text(stringResource(R.string.nas_index_discard_explanation)) },
                confirmButton = {
                    TextButton(
                        onClick = { discardIndex = null; onDiscardIndex(run.id, run.generation) },
                        modifier = Modifier.testTag("nasIndexDiscardConfirm"),
                    ) {
                        Text(stringResource(R.string.nas_index_discard))
                    }
                },
                dismissButton = { TextButton(onClick = { discardIndex = null }) { Text(stringResource(R.string.cancel)) } },
            )
        }
        index.run?.let { run ->
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                Text(stringResource(R.string.nas_index_status, run.state, run.completedFiles, run.completedFolders))
                if (index.total > 0) Text(stringResource(R.string.nas_index_bytes, index.bytes, index.total))
                run.problem?.let { Text(stringResource(R.string.nas_index_problem, it)) }
                if (run.state == "RUNNING" || run.state == "QUEUED") {
                    TextButton(onClick = onCancelIndex) { Text(stringResource(R.string.cancel)) }
                }
                if (run.state == "PAUSED" || ((run.state == "RUNNING" || run.state == "QUEUED") && !index.workActive)) {
                    TextButton(onClick = onResumeIndex) { Text(stringResource(R.string.nas_index_resume)) }
                }
                if (run.state == "PAUSED") {
                    TextButton(onClick = { discardIndex = run }, modifier = Modifier.testTag("nasIndexDiscard")) {
                        Text(stringResource(R.string.nas_index_discard))
                    }
                }
            }
        }
        restore?.let { RestoreStatus(it, onDismissRestoreFinished) }
        NasRestoreMessage(state.restore, onDismissRestore)
        state.restore.confirm?.let { RestoreConfirmDialog(it, onConfirmRestore, onDismissRestore) }
        state.refreshError?.takeIf { !state.selection.active }?.let { NasErrorMessage(it, onRefresh, onOpenSettings) }
        when {
            state.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            state.continuous && state.sections.isNotEmpty() -> ContinuousGrid(state, tiles, gridState, onLoadMore, onRetry, onOpenSettings) { scrollAfterRefresh = false }
            state.error != null -> NasErrorMessage(state.error, onRetry, onOpenSettings)
            state.continuous -> Text(stringResource(R.string.gallery_nas_empty), Modifier.padding(16.dp))
            state.folder != null && state.folder.folders.isEmpty() && state.folder.media.isEmpty() ->
                Text(stringResource(R.string.gallery_nas_empty), Modifier.padding(16.dp))
            state.folder != null -> LazyVerticalGrid(
                columns = GridCells.Adaptive(96.dp),
                state = gridState,
                modifier = Modifier.fillMaxSize().onUserDrag { scrollAfterRefresh = false }.testTag("nasGrid"),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(state.folder.folders, key = { it.path }, span = { GridItemSpan(maxLineSpan) }) { folder ->
                    NasFolderItem(
                        folder.name, onClick = { onOpenFolder(folder.path) },
                        onRestore = onRestoreFolder?.let { r -> { r(folder.path) } },
                        onIndex = { confirmIndex = folder.path },
                    )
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
    gridState: LazyGridState,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit,
    onDrag: () -> Unit,
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(96.dp),
        state = gridState,
        modifier = Modifier.fillMaxSize().onUserDrag(onDrag).testTag("nasGrid"),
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
                // A renewed list can have as many months as the old one.
                LaunchedEffect(state.sections.size, state.refreshCount, state.autoRefreshCount) { onLoadMore() }
                Box(Modifier.fillMaxWidth().padding(16.dp).testTag("nasLoadingMore"), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
        }
    }
}

@Composable
private fun MediaTile(media: NasMedia, locked: Boolean, tiles: NasTileActions) {
    val presence = tiles.presence(media)
    LockMenuBox(
        locked = locked,
        onToggleLock = { tiles.onToggleLock(media) },
        onClick = { tiles.onOpen(media) },
        onSelect = { tiles.onSelect(media) },
        // The phone has it: a restore would only be skipped.
        onRestore = tiles.onRestore?.takeIf { presence.presence != PhonePresence.PRESENT }?.let { restore -> { restore(media) } },
        modifier = Modifier.fillMaxWidth().aspectRatio(1f).testTag("nasTile:${media.name}"),
    ) {
        NasMediaThumbnail(media)
        if (locked) LockBadge(Modifier.align(Alignment.TopEnd).padding(4.dp))
        if (tiles.onRestore != null) PhonePresenceBadge(presence, Modifier.align(Alignment.BottomEnd).padding(4.dp).testTag("presence:${media.name}"))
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
    /** Whether the phone has the file, with the reason; presence null while it is in a restore that is not finished. */
    val presence: (NasMedia) -> PresenceInfo,
)

/** Small icon telling whether the phone has the original of a NAS file, with the reason for screen readers. */
@Composable
internal fun PhonePresenceBadge(info: PresenceInfo, modifier: Modifier = Modifier) {
    val icon = when (info.presence) {
        PhonePresence.PRESENT -> Icons.Default.PhoneAndroid
        PhonePresence.ABSENT -> Icons.Default.MobileOff
        PhonePresence.UNKNOWN -> Icons.Default.QuestionMark
        null -> Icons.Default.Downloading
    }
    Icon(
        icon,
        contentDescription = stringResource(presenceText(info)),
        tint = Color.White,
        modifier = modifier.size(20.dp).background(Color.Black.copy(alpha = 0.55f), CircleShape).padding(3.dp),
    )
}

/** Text telling the phone presence and why. */
@StringRes
internal fun presenceText(info: PresenceInfo): Int = when (info.reason) {
    PresenceReason.SCAN -> when (info.presence) {
        PhonePresence.PRESENT -> R.string.presence_on_phone
        PhonePresence.ABSENT -> R.string.presence_not_on_phone
        PhonePresence.UNKNOWN -> R.string.presence_unknown
        null -> R.string.presence_restoring
    }
    PresenceReason.FOUND -> R.string.presence_found
    PresenceReason.FOUND_NOT_SAVED -> R.string.presence_found_not_saved
    PresenceReason.NOT_FOUND -> R.string.presence_not_found
    PresenceReason.NO_ACCESS -> R.string.presence_unknown_no_access
    PresenceReason.VIDEOS_OFF -> R.string.presence_unknown_videos_off
    PresenceReason.NO_ORIGINAL -> R.string.presence_unknown_no_original
    PresenceReason.NOT_MOUNTED -> R.string.presence_unknown_not_mounted
    PresenceReason.PENDING -> R.string.presence_unknown_pending
    PresenceReason.SCAN_FAILED -> R.string.presence_unknown_scan_failed
    PresenceReason.UNREADABLE -> R.string.presence_unknown_unreadable
    PresenceReason.PHONE_CHANGED -> R.string.presence_unknown_phone_changed
    PresenceReason.NAS_CHANGED -> R.string.presence_unknown_nas_changed
    PresenceReason.NAS_ERROR -> R.string.presence_unknown_nas_error
}

/** Folder in the NAS tab: a tap opens it, a long press offers restoring all of it when [onRestore] is set. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NasFolderItem(name: String, onClick: () -> Unit, onRestore: (() -> Unit)?, onIndex: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box {
        NasFolderRow(
            name,
            Modifier.combinedClickable(onClick = onClick, onLongClick = { menu = true }).testTag("nasFolder:$name"),
            onClick = null,
        )
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            if (onRestore != null) DropdownMenuItem(
                text = { Text(stringResource(R.string.restore_folder)) },
                leadingIcon = { Icon(Icons.Default.CloudDownload, null) },
                onClick = {
                    menu = false
                    onRestore?.invoke()
                },
                modifier = Modifier.testTag("restoreFolderMenuItem"),
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.nas_index_folder)) },
                onClick = { menu = false; onIndex() },
                modifier = Modifier.testTag("indexFolderMenuItem"),
            )
        }
    }
}

/** Asks before restoring files the phone may have already; files it has are always left out. */
@Composable
private fun RestoreConfirmDialog(confirm: RestoreConfirm, onConfirm: (includeUnknown: Boolean) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.restore_confirm_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.restore_confirm_unknown, confirm.unknown.size, confirm.selected))
                if (confirm.absent.isNotEmpty()) Text(stringResource(R.string.restore_confirm_absent, confirm.absent.size))
                restoreSkipped(confirm.onPhone, confirm.alreadyQueued, 0)?.let { Text(it) }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(true) }, modifier = Modifier.testTag("restoreConfirmAll")) {
                Text(stringResource(R.string.restore_confirm_all, confirm.absent.size + confirm.unknown.size))
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onDismiss, modifier = Modifier.testTag("restoreConfirmCancel")) { Text(stringResource(R.string.cancel)) }
                if (confirm.absent.isNotEmpty()) {
                    TextButton(onClick = { onConfirm(false) }, modifier = Modifier.testTag("restoreConfirmAbsent")) {
                        Text(stringResource(R.string.restore_confirm_only_absent, confirm.absent.size))
                    }
                }
            }
        },
        modifier = Modifier.testTag("restoreConfirm"),
    )
}

/** Why files were left out, e.g. "Skipped: 2 already on the phone."; null when none were. */
@Composable
private fun restoreSkipped(onPhone: Int, alreadyQueued: Int, unknown: Int): String? {
    val parts = buildList {
        if (onPhone > 0) add(stringResource(R.string.restore_skipped_on_phone, onPhone))
        if (alreadyQueued > 0) add(stringResource(R.string.restore_skipped_queued, alreadyQueued))
        if (unknown > 0) add(stringResource(R.string.restore_skipped_unknown, unknown))
    }
    return if (parts.isEmpty()) null else stringResource(R.string.restore_skipped, parts.joinToString(", "))
}

/** Whether the restore asked for in this tab is being queued, was queued or could not be queued. */
@Composable
private fun NasRestoreMessage(request: NasRestoreRequest, onDismiss: () -> Unit) {
    val outcome = request.outcome
    val text = when {
        request.queuing -> stringResource(R.string.restore_queuing)
        request.failed -> stringResource(R.string.restore_queue_failed)
        outcome != null -> listOfNotNull(
            if (outcome.queued > 0) {
                pluralStringResource(R.plurals.restore_started, outcome.queued, outcome.queued)
            } else {
                stringResource(R.string.restore_nothing_queued)
            },
            stringResource(R.string.restore_of_selected, outcome.queued, outcome.selected).takeIf { outcome.selected != outcome.queued },
            restoreSkipped(outcome.onPhone, outcome.alreadyQueued, outcome.leftOutUnknown),
        ).joinToString(" ")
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
internal fun NasFolderRow(name: String, modifier: Modifier = Modifier, count: Int? = null, onClick: (() -> Unit)?) {
    Row(
        modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(16.dp),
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
