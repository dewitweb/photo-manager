package io.github.dewitweb.nasbackup.app.gallery

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.core.media.MediaKind
import java.time.YearMonth
import java.time.format.TextStyle
import java.util.Locale

@Composable
fun PhoneGalleryScreen(
    state: PhoneGalleryState,
    hasMediaPermission: Boolean,
    onRequestPermission: () -> Unit,
    onOpen: (PhoneItem) -> Unit,
    modifier: Modifier = Modifier,
    onToggleLock: (PhoneItem) -> Unit = {},
    onViewChange: (byFolder: Boolean) -> Unit = {},
    onOpenFolder: (String) -> Unit = {},
    onCloseFolder: () -> Unit = {},
) {
    BackHandler(enabled = state.openFolder != null, onBack = onCloseFolder)
    Column(modifier.fillMaxSize()) {
        ViewModeToggle(state.byFolder, onViewChange)
        PhoneContent(state, hasMediaPermission, onRequestPermission, onOpen, onToggleLock, onOpenFolder, onCloseFolder, Modifier.weight(1f))
    }
}

@Composable
private fun PhoneContent(
    state: PhoneGalleryState,
    hasMediaPermission: Boolean,
    onRequestPermission: () -> Unit,
    onOpen: (PhoneItem) -> Unit,
    onToggleLock: (PhoneItem) -> Unit,
    onOpenFolder: (String) -> Unit,
    onCloseFolder: () -> Unit,
    modifier: Modifier,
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
        state.months.isEmpty() -> Text(stringResource(R.string.gallery_phone_empty), modifier.padding(16.dp))
        state.byFolder && state.openFolder == null -> FolderList(state.folders, onOpenFolder, modifier)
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
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(state.shownItems, key = { it.key }) { item -> Tile(item, onOpen, onToggleLock) }
            }
        }
        else -> LazyVerticalGrid(
            columns = GridCells.Adaptive(96.dp),
            modifier = modifier.fillMaxSize().testTag("phoneGrid"),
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
                items(group.items, key = { it.key }) { item -> Tile(item, onOpen, onToggleLock) }
            }
        }
    }
}

@Composable
private fun Tile(item: PhoneItem, onOpen: (PhoneItem) -> Unit, onToggleLock: (PhoneItem) -> Unit) {
    LockMenuBox(
        locked = item.locked,
        onToggleLock = { onToggleLock(item) },
        onClick = { onOpen(item) },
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
        StatusBadge(item.status, Modifier.align(Alignment.BottomEnd).padding(4.dp))
        if (item.locked) LockBadge(Modifier.align(Alignment.TopEnd).padding(4.dp))
    }
}

@Composable
private fun FolderList(folders: List<PhoneFolder>, onOpenFolder: (String) -> Unit, modifier: Modifier) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(150.dp),
        modifier = modifier.fillMaxSize().padding(horizontal = 8.dp).testTag("phoneFolders"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(folders, key = { "folder:${it.name}" }) { folder ->
            Column(Modifier.clickable { onOpenFolder(folder.name) }.testTag("phoneFolder:${folder.name}")) {
                AsyncImage(
                    model = LocalThumbnail(folder.cover.uri),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().aspectRatio(1f).background(MaterialTheme.colorScheme.surfaceVariant),
                )
                Text(folderName(folder.name), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 4.dp))
                Text(folder.items.size.toString(), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun folderName(name: String) = name.ifEmpty { stringResource(R.string.gallery_phone_other_folder) }

@Composable
private fun StatusBadge(status: BackupStatus?, modifier: Modifier) {
    val (icon, tint, label) = when (status) {
        BackupStatus.DONE -> Triple(Icons.Default.CloudDone, Color(0xFF2E7D32), R.string.status_done)
        BackupStatus.FAILED -> Triple(Icons.Default.ErrorOutline, MaterialTheme.colorScheme.error, R.string.status_failed)
        BackupStatus.PENDING, null -> Triple(Icons.Default.CloudUpload, Color.Gray, R.string.status_pending)
        BackupStatus.EXCLUDED -> Triple(Icons.Default.CloudOff, Color.Gray, R.string.status_excluded)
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
