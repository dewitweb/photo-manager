// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.delete.BatchChoiceDialog
import io.github.dewitweb.nasbackup.app.delete.ChoiceDialog
import io.github.dewitweb.nasbackup.app.delete.DialogChoice
import io.github.dewitweb.nasbackup.app.delete.ManageMediaDialog
import io.github.dewitweb.nasbackup.app.delete.PhoneChoice
import io.github.dewitweb.nasbackup.app.delete.batchNothingText
import io.github.dewitweb.nasbackup.core.media.MediaKind
import java.time.YearMonth
import java.time.format.TextStyle
import java.util.Locale
import kotlinx.coroutines.launch

@Composable
fun PhoneGalleryScreen(
    state: PhoneGalleryState,
    hasMediaPermission: Boolean,
    onRequestPermission: () -> Unit,
    onOpen: (PhoneItem) -> Unit,
    modifier: Modifier = Modifier,
    onToggleLock: (PhoneItem) -> Unit = {},
    onViewChange: (byFolder: Boolean) -> Unit = {},
    onToggleSort: () -> Unit = {},
    onOpenFolder: (String) -> Unit = {},
    onCloseFolder: () -> Unit = {},
    onStartSelection: (PhoneItem) -> Unit = {},
    onToggleSelected: (PhoneItem) -> Unit = {},
    onShareSelected: () -> Unit = {},
    onCancelSelection: () -> Unit = {},
    onRefresh: () -> Unit = {},
    /** Backup status badges; off when no NAS is set up. */
    showStatus: Boolean = true,
    /** Deletes the selected items as one group; no trash can in the selection bar when null. */
    onDeleteSelected: (() -> Unit)? = null,
    /** Leaves the selected items out of the app, once the user confirmed it. */
    onExcludeSelected: () -> Unit = {},
    /** Off while a full-screen viewer covers the gallery: after a recreation the gallery would get Back before the viewer. */
    backEnabled: Boolean = true,
) {
    BackHandler(enabled = backEnabled && state.openFolder != null, onBack = onCloseFolder)
    BackHandler(enabled = backEnabled && state.selection.active, onBack = onCancelSelection)
    val tiles = TileActions(
        selection = state.selection,
        onOpen = { item -> if (state.selection.active) onToggleSelected(item) else onOpen(item) },
        onToggleLock = onToggleLock,
        onSelect = onStartSelection,
        showStatus = showStatus,
    )
    var confirmExclude by rememberSaveable { mutableStateOf(false) }
    // Each view gets a new grid state, so opening a folder or switching views starts at the top; the timeline does not keep its position then.
    val gridState = key(state.byFolder, state.openFolder) { rememberLazyGridState() }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var scrollAfterScan by remember { mutableStateOf(false) }
    var scansSeen by remember { mutableIntStateOf(state.refreshCount) }
    val listShown = state.byFolder && state.openFolder == null
    LaunchedEffect(state.byFolder, state.openFolder, state.selection.active) { scrollAfterScan = false }
    LaunchedEffect(state.refreshCount) {
        if (state.refreshCount != scansSeen) {
            scansSeen = state.refreshCount
            if (scrollAfterScan) {
                scrollAfterScan = false
                scrollToTop(listShown, gridState, listState)
            }
        }
    }
    Column(modifier.fillMaxSize()) {
        if (state.selection.active) {
            SelectionBar(
                state.selection.count, onShareSelected, onCancelSelection, onDelete = onDeleteSelected,
                onExclude = { confirmExclude = true },
            )
        } else {
            ViewModeBar(state.byFolder, onViewChange, state.folderSortDescending, onToggleSort) {
                if (hasMediaPermission && !state.noPermission) {
                    RefreshButton(state.refreshing, "phone", R.string.gallery_phone_refresh) {
                        // Items come first, so the top is scrolled to again once the scan has put them in.
                        scrollAfterScan = true
                        scope.launch { scrollToTop(listShown, gridState, listState) }
                        onRefresh()
                    }
                }
            }
        }
        if (state.hiddenCount > 0) {
            Text(
                pluralStringResource(R.plurals.gallery_excluded_hidden, state.hiddenCount, state.hiddenCount),
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("phoneExcludedHidden"),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        PhoneContent(
            state, hasMediaPermission, onRequestPermission, tiles, onOpenFolder, onCloseFolder,
            Modifier.weight(1f).onUserDrag { scrollAfterScan = false }, gridState, listState,
        )
    }
    if (confirmExclude) {
        ExcludeFromAppDialog(
            onConfirm = {
                confirmExclude = false
                onExcludeSelected()
            },
            onDismiss = { confirmExclude = false },
        )
    }
}

private suspend fun scrollToTop(list: Boolean, grid: LazyGridState, listState: LazyListState) {
    if (list) listState.scrollToItem(0) else grid.scrollToItem(0)
}

/** Calls [onDrag] when the finger moves over the content; only observes, so scrolling is not affected. */
internal fun Modifier.onUserDrag(onDrag: () -> Unit): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            if (event.type == PointerEventType.Move && event.changes.any { it.pressed && it.positionChange() != Offset.Zero }) onDrag()
        }
    }
}

@Composable
internal fun RefreshButton(refreshing: Boolean, tag: String, @StringRes label: Int, onRefresh: () -> Unit) {
    if (refreshing) {
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(24.dp).testTag("${tag}Refreshing"), strokeWidth = 2.dp)
        }
    } else {
        IconButton(onClick = onRefresh, modifier = Modifier.testTag("${tag}Refresh")) {
            Icon(Icons.Default.Refresh, stringResource(label))
        }
    }
}

/** What a tile does on tap and in its long-press menu; a tap toggles the item while selecting. */
private class TileActions(
    val selection: Selection,
    val onOpen: (PhoneItem) -> Unit,
    val onToggleLock: (PhoneItem) -> Unit,
    val onSelect: (PhoneItem) -> Unit,
    val showStatus: Boolean,
)

@Composable
private fun PhoneContent(
    state: PhoneGalleryState,
    hasMediaPermission: Boolean,
    onRequestPermission: () -> Unit,
    tiles: TileActions,
    onOpenFolder: (String) -> Unit,
    onCloseFolder: () -> Unit,
    modifier: Modifier,
    gridState: LazyGridState,
    listState: LazyListState,
) {
    when {
        !hasMediaPermission || state.noPermission -> Column(
            modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.status_permission_needed))
            Button(onClick = onRequestPermission) { Text(stringResource(R.string.status_grant_permission)) }
        }
        state.loading -> Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        state.months.isEmpty() -> Text(
            stringResource(if (state.hiddenCount > 0) R.string.gallery_all_excluded else R.string.gallery_phone_empty),
            modifier.padding(16.dp),
        )
        state.byFolder && state.openFolder == null -> FolderList(state.folders, onOpenFolder, modifier, listState)
        state.byFolder -> Column(modifier) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onCloseFolder, modifier = Modifier.testTag("phoneFolderUp")) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.gallery_nas_up))
                }
                Text(folderName(state.openFolder!!), style = MaterialTheme.typography.titleMedium)
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(96.dp),
                modifier = Modifier.fillMaxSize().testTag("phoneGrid"),
                state = gridState,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(state.shownItems, key = { it.key }) { item -> Tile(item, tiles) }
            }
        }
        else -> LazyVerticalGrid(
            columns = GridCells.Adaptive(96.dp),
            modifier = modifier.fillMaxSize().testTag("phoneGrid"),
            state = gridState,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            state.months.forEach { group ->
                item(key = group.month.toString(), span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        monthTitle(group.month),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
                    )
                }
                items(group.items, key = { it.key }) { item -> Tile(item, tiles) }
            }
        }
    }
}

@Composable
private fun Tile(item: PhoneItem, tiles: TileActions) {
    LockMenuBox(
        locked = item.locked,
        onToggleLock = { tiles.onToggleLock(item) },
        onClick = { tiles.onOpen(item) },
        onSelect = { tiles.onSelect(item) },
        modifier = Modifier.fillMaxWidth().aspectRatio(1f).testTag("tile:${item.key}"),
    ) {
        AsyncImage(
            model = LocalThumbnail(item.uri),
            contentDescription = item.name,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant),
        )
        if (item.kind == MediaKind.VIDEO) {
            Icon(Icons.Default.PlayCircle, null, Modifier.align(Alignment.Center).size(32.dp), tint = Color.White)
        }
        if (tiles.showStatus) StatusBadge(item.status, item.inOtherFolder, Modifier.align(Alignment.BottomEnd).padding(4.dp))
        if (item.locked) LockBadge(Modifier.align(Alignment.TopEnd).padding(4.dp))
        if (tiles.selection.active) SelectionMark(item.key in tiles.selection.keys)
    }
}

@Composable
private fun FolderList(folders: List<PhoneFolder>, onOpenFolder: (String) -> Unit, modifier: Modifier, listState: LazyListState) {
    LazyColumn(modifier.fillMaxSize().testTag("phoneFolders"), state = listState) {
        items(folders, key = { "folder:${it.name}" }) { folder ->
            NasFolderRow(
                name = folderName(folder.name),
                modifier = Modifier.testTag("phoneFolder:${folder.name}"),
                count = folder.items.size,
                onClick = { onOpenFolder(folder.name) },
            )
        }
    }
}

@Composable
private fun folderName(name: String) = name.ifEmpty { stringResource(R.string.gallery_phone_other_folder) }

@Composable
private fun StatusBadge(status: BackupStatus?, inOtherFolder: Boolean, modifier: Modifier) {
    val (icon, tint, label) = when (status) {
        BackupStatus.DONE ->
            if (inOtherFolder) Triple(Icons.Default.CloudOff, Color.Gray, R.string.status_other_folder)
            else Triple(Icons.Default.CloudDone, Color(0xFF2E7D32), R.string.status_done)
        BackupStatus.FAILED -> Triple(Icons.Default.ErrorOutline, MaterialTheme.colorScheme.error, R.string.status_failed)
        BackupStatus.PENDING, null -> Triple(Icons.Default.CloudUpload, Color.Gray, R.string.status_pending)
        BackupStatus.EXCLUDED -> Triple(Icons.Default.CloudOff, Color.Gray, R.string.status_excluded)
        BackupStatus.NAS_GONE, BackupStatus.BOTH_GONE -> Triple(Icons.Default.CloudOff, MaterialTheme.colorScheme.error, R.string.status_nas_gone)
        BackupStatus.PHONE_GONE ->
            if (inOtherFolder) Triple(Icons.Default.CloudOff, Color.Gray, R.string.status_other_folder)
            else Triple(Icons.Default.CloudDone, Color(0xFF2E7D32), R.string.status_phone_gone)
    }
    Icon(
        icon,
        contentDescription = stringResource(label),
        tint = tint,
        modifier = modifier.size(20.dp).background(Color.White.copy(alpha = 0.8f), CircleShape).padding(2.dp),
    )
}

/** E.g. "december 2026" in the phone's language. */
fun monthTitle(month: YearMonth, locale: Locale = Locale.getDefault()): String =
    month.month.getDisplayName(TextStyle.FULL_STANDALONE, locale) + " " + month.year

/** The question, "Media beheren" prompt or one-line message of a grouped delete of the selection. */
@Composable
fun PhoneDeleteDialogs(
    step: PhoneDeleteStep?,
    snackbar: SnackbarHostState,
    onChoose: (PhoneChoice) -> Unit,
    onContinueWithoutManageMedia: () -> Unit,
    onOpenManageMediaSettings: () -> Unit,
    onDismiss: () -> Unit,
    onConfirmOriginals: () -> Unit = {},
) {
    val resources = LocalResources.current
    val message = when (step) {
        is PhoneDeleteStep.NothingToDelete -> batchNothingText(resources, step.summary)
        PhoneDeleteStep.Busy -> stringResource(R.string.delete_batch_busy)
        PhoneDeleteStep.Failed -> stringResource(R.string.delete_batch_failed)
        PhoneDeleteStep.Changed -> stringResource(R.string.missing_block_changed)
        else -> null
    }
    val scope = rememberCoroutineScope()
    LaunchedEffect(step) {
        if (message != null) {
            // Shown outside this effect: ending the step must not cancel the message.
            scope.launch { snackbar.showSnackbar(message, duration = SnackbarDuration.Long) }
            onDismiss()
        }
    }
    when (step) {
        is PhoneDeleteStep.Ask -> BatchChoiceDialog(step.question, onChoose = onChoose, onDismiss = onDismiss)
        is PhoneDeleteStep.ConfirmOriginals -> ChoiceDialog(
            title = stringResource(R.string.nas_original_delete_title),
            message = stringResource(R.string.nas_original_batch_message),
            choices = listOf(DialogChoice(stringResource(R.string.nas_original_delete_confirm), "confirmOriginalBatch", onClick = onConfirmOriginals)),
            onDismiss = onDismiss,
        )
        is PhoneDeleteStep.ManageMedia -> ManageMediaDialog(
            onOpenSettings = {
                onDismiss()
                onOpenManageMediaSettings()
            },
            onContinue = onContinueWithoutManageMedia,
            onDismiss = onDismiss,
        )
        else -> {}
    }
}
