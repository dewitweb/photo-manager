package io.github.dewitweb.nasbackup.app.gallery

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import coil3.compose.AsyncImage
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.core.media.MediaKind
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * One photo/video in the full-screen viewer. [image] is the Coil model of the full picture, [preview] the thumbnail
 * shown while it loads (and for videos until playback starts).
 */
data class ViewerItem(
    val id: String,
    val name: String,
    val kind: MediaKind,
    val image: Any,
    val preview: Any,
    /** Folder shown above the name, e.g. `DCIM / Camera` or `Camera / 2026 / 12`. */
    val folder: String = "",
    /** Capture time when known up front (phone); NAS photos look it up from EXIF. */
    val takenAt: LocalDateTime? = null,
    /** Shown when no capture time is known, e.g. the month of a NAS `yyyy/MM` folder. */
    val fallbackMonth: YearMonth? = null,
    /** Where to play a video from; null for photos. */
    val video: VideoSource? = null,
)

/** [lockScope] tells which locks apply: phone photos and NAS files are locked separately. */
data class ViewerRequest(val items: List<ViewerItem>, val startIndex: Int, val lockScope: LockScope = LockScope.PHONE)

/**
 * Full-screen viewer: swipe up for the next item, down for the previous one; back closes it. A video plays inline
 * after tapping its play button, in [videoPlayer]; it is stopped when another page is shown, the viewer closes or
 * the app is stopped.
 */
@Composable
fun MediaViewer(
    request: ViewerRequest,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    lookupTakenAt: suspend (ViewerItem) -> LocalDateTime? = { null },
    locked: Set<String> = emptySet(),
    onToggleLock: (ViewerItem) -> Unit = {},
    videoPlayer: VideoPlayerContent = { _, _ -> },
) {
    BackHandler(onBack = onClose)
    val pager = rememberPagerState(initialPage = request.startIndex.coerceIn(0, (request.items.size - 1).coerceAtLeast(0))) {
        request.items.size
    }
    var playing by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(pager.currentPage) { playing = null }
    // Leaving the app (Home, screen lock) stops the video and releases its NAS connection.
    LifecycleStartEffect(Unit) { onStopOrDispose { playing = null } }
    VerticalPager(state = pager, modifier = modifier.fillMaxSize().background(Color.Black).testTag("viewer"), key = { request.items[it].id }) { page ->
        val item = request.items[page]
        LockMenuBox(
            locked = item.id in locked,
            onToggleLock = { onToggleLock(item) },
            modifier = Modifier.fillMaxSize().testTag("viewerPage:${item.id}"),
        ) {
            AsyncImage(
                model = if (item.kind == MediaKind.IMAGE) item.image else item.preview,
                placeholder = null,
                contentDescription = item.name,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
            val video = item.video
            if (video != null && playing == item.id) {
                videoPlayer(video, Modifier.fillMaxSize())
            } else if (item.kind == MediaKind.VIDEO) {
                Icon(
                    Icons.Default.PlayCircle,
                    null,
                    Modifier.align(Alignment.Center).size(72.dp).clickable(enabled = video != null) { playing = item.id }.testTag("viewerPlay"),
                    tint = Color.White,
                )
            }
            InfoHeader(item, lookupTakenAt, item.id in locked)
        }
    }
}

@Composable
private fun InfoHeader(item: ViewerItem, lookupTakenAt: suspend (ViewerItem) -> LocalDateTime?, locked: Boolean) {
    val takenAt by produceState(item.takenAt, item.id) {
        if (value == null) value = runCatching { lookupTakenAt(item) }.getOrNull()
    }
    val date = takenAt?.let(::formatTakenAt) ?: item.fallbackMonth?.let { monthTitle(it) }
    Column(
        Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.55f)).statusBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp)
            .testTag("viewerHeader"),
    ) {
        if (item.folder.isNotEmpty()) Text(item.folder, color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.labelLarge)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(item.name, color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            if (locked) LockBadge()
        }
        date?.let { Text(it, color = Color.White, style = MaterialTheme.typography.bodyMedium) }
    }
}

/** E.g. "za 24 december 2026, 14:32" in the phone's language. */
fun formatTakenAt(at: LocalDateTime, locale: Locale = Locale.getDefault()): String =
    at.format(DateTimeFormatter.ofPattern("EEE d MMMM yyyy, HH:mm", locale))
