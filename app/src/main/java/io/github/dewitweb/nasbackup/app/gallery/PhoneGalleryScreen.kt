package io.github.dewitweb.nasbackup.app.gallery

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
private fun StatusBadge(status: BackupStatus?, modifier: Modifier) {
    val (icon, tint, label) = when (status) {
        BackupStatus.DONE -> Triple(Icons.Default.CloudDone, Color(0xFF2E7D32), R.string.status_done)
        BackupStatus.FAILED -> Triple(Icons.Default.ErrorOutline, MaterialTheme.colorScheme.error, R.string.status_failed)
        BackupStatus.PENDING, null -> Triple(Icons.Default.CloudUpload, Color.Gray, R.string.status_pending)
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
