// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.QuestionMark
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import android.text.format.Formatter
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import coil3.compose.AsyncImage
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.core.media.MediaKind
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch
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
data class ViewerRequest(
    val items: List<ViewerItem>,
    val startIndex: Int,
    val lockScope: LockScope = LockScope.PHONE,
    val showNasPresence: Boolean = false,
)

/**
 * Full-screen viewer: swipe up for the next item, down for the previous one; back closes it. Swipe left (or the red
 * button) deletes, swipe right (or the green button) locks; locked items cannot be deleted. [hidden] items are left
 * out at once, e.g. while their deletion can still be undone. A video plays inline after tapping its play button, in
 * [videoPlayer]; it is stopped when another page is shown, the viewer closes or the app is stopped.
 * The caller keeps the shown item ([onShown]) and passes it in [ViewerRequest.startIndex] when the screen is recreated.
 * A photo zooms with two fingers or a double tap; while it is zoomed no swipe deletes, locks or changes the page.
 */
@Composable
fun MediaViewer(
    request: ViewerRequest,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    lookupTakenAt: suspend (ViewerItem) -> LocalDateTime? = { null },
    locked: Set<String> = emptySet(),
    onToggleLock: (ViewerItem) -> Unit = {},
    hidden: Set<String> = emptySet(),
    onDelete: (ViewerItem) -> Unit = {},
    onLock: (ViewerItem) -> Unit = {},
    snackbar: SnackbarHostState = remember { SnackbarHostState() },
    videoPlayer: VideoPlayerContent = { _, _ -> },
    onShare: (ViewerItem) -> Unit = {},
    /** Phone presence of a NAS item with its reason; null shows no phone presence. */
    presenceOf: ((ViewerItem) -> PresenceInfo?)? = null,
    /** Last known NAS presence of a phone item; null shows no NAS presence. */
    nasPresenceOf: ((ViewerItem) -> NasPresence)? = null,
    /** The "Search on phone" that runs now, if any. */
    search: PhoneSearchRun? = null,
    onSearchOnPhone: (ViewerItem) -> Unit = {},
    /** Ends the running search; called when another page is shown and when the viewer closes. */
    onCancelSearch: () -> Unit = {},
    /**
     * Set for one group of the missing-file warning: replaces the delete and lock bar of the shown item. The viewer's own
     * lock, delete, share and search are left out then, so only these actions can change anything.
     */
    groupActions: (@Composable BoxScope.(ViewerItem) -> Unit)? = null,
    /** Shown above the pages while [groupActions] is set, e.g. which group this is. */
    groupBanner: @Composable () -> Unit = {},
    /** The item on screen: the first one, and each other one after paging or after an item was hidden. */
    onShown: (ViewerItem) -> Unit = {},
) {
    BackHandler(onBack = onClose)
    val items = remember(request.items, hidden) { request.items.filter { it.id !in hidden } }
    if (items.isEmpty()) {
        LaunchedEffect(Unit) { onClose() }
        return
    }
    val currentItems by rememberUpdatedState(items)
    // Not in the saved state: a saved page number can be another item once an item is hidden or shown again.
    val pager = remember { PagerState(currentPage = request.startPage(hidden).coerceIn(0, items.size - 1)) { currentItems.size } }
    val scope = rememberCoroutineScope()
    val lockedText = stringResource(R.string.gallery_locked)
    var playing by remember { mutableStateOf<String?>(null) }
    val cancelSearch by rememberUpdatedState(onCancelSearch)
    var shownPage by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(pager.currentPage) {
        playing = null
        // A search is for the item shown when it started.
        if (shownPage != null && shownPage != pager.currentPage) cancelSearch()
        shownPage = pager.currentPage
    }
    val shownItem = items.getOrNull(pager.currentPage)
    LaunchedEffect(shownItem?.id) { shownItem?.let(onShown) }
    DisposableEffect(Unit) { onDispose { cancelSearch() } }
    // Leaving the app (Home, screen lock) stops the video and releases its NAS connection.
    LifecycleStartEffect(Unit) { onStopOrDispose { playing = null } }
    val showLocked: () -> Unit = {
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(lockedText)
        }
    }
    val group = groupActions != null
    val fingers = remember { FingerGuard() }
    // Around everything: a finger on another page or on the action bar is also a second finger. The pages are looked up
    // when needed, because hiding an item or Undo gives an item another page number.
    val twoFingers = Modifier.guardTwoFingers(
        fingers,
        applies = { pager.layoutInfo.visiblePagesInfo.any { currentItems.getOrNull(it.index)?.kind == MediaKind.IMAGE } },
        shownId = { currentItems.getOrNull(pager.currentPage)?.id },
        onTwoFingers = { id ->
            scope.launch {
                val page = currentItems.indexOfFirst { it.id == id }
                if (page >= 0) pager.returnTo(page)
            }
        },
    )
    Column(modifier.fillMaxSize().background(Color.Black).then(twoFingers)) {
        if (group) groupBanner()
        Box(Modifier.weight(1f).fillMaxWidth().let { if (group) it.consumeWindowInsets(WindowInsets.statusBars) else it }) {
            VerticalPager(state = pager, modifier = Modifier.fillMaxSize().testTag("viewer"), key = { items[it].id }) { page ->
                val item = items[page]
                val isLocked = !group && item.id in locked
                val photo = item.kind == MediaKind.IMAGE
                val zoomScope = rememberCoroutineScope()
                val zoom = remember(item.id, item.image) { ZoomState(zoomScope, fingers) }
                DisposableEffect(zoom) {
                    fingers.add(zoom)
                    onDispose { fingers.remove(zoom) }
                }
                val shown = pager.currentPage == page
                LaunchedEffect(shown) { if (!shown) zoom.reset() }
                Box(Modifier.fillMaxSize().let { if (photo) it.zoomGestures(zoom) else it }) {
                    val pageModifier = Modifier.fillMaxSize()
                        .let {
                            if (group) {
                                it
                            } else {
                                it.swipeToAct(
                                    zoom,
                                    onSwipeLeft = { if (isLocked) showLocked() else onDelete(item) },
                                    onSwipeRight = { if (!isLocked) onLock(item) },
                                )
                            }
                        }
                        .testTag("viewerPage:${item.id}")
                    val content: @Composable BoxScope.() -> Unit = {
                        if (photo) {
                            ZoomablePhoto(item, zoom)
                        } else {
                            AsyncImage(
                                model = item.preview,
                                placeholder = null,
                                contentDescription = item.name,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        val video = item.video
                        if (video != null && playing == item.id) {
                            // Keep the player controls clear of the action bar.
                            videoPlayer(video, Modifier.fillMaxSize().navigationBarsPadding().padding(bottom = ACTION_BAR_SPACE))
                        } else if (item.kind == MediaKind.VIDEO) {
                            Icon(
                                Icons.Default.PlayCircle,
                                null,
                                Modifier.align(Alignment.Center).size(72.dp).clickable(enabled = video != null) { playing = item.id }.testTag("viewerPlay"),
                                tint = Color.White,
                            )
                        }
                        InfoHeader(
                            item, lookupTakenAt, isLocked, onShare = if (group) null else ({ onShare(item) }),
                            presence = if (group) null else presenceOf?.invoke(item),
                            nasPresence = if (group) null else nasPresenceOf?.invoke(item),
                            searching = search?.takeIf { it.path == item.id },
                            onSearch = { onSearchOnPhone(item) },
                            onCancelSearch = onCancelSearch,
                        )
                    }
                    if (group) {
                        Box(pageModifier, content = content)
                        groupActions?.invoke(this, item)
                    } else {
                        LockMenuBox(
                            locked = isLocked,
                            onToggleLock = { onToggleLock(item) },
                            modifier = pageModifier,
                            allowMenu = { zoom.allowsLongPress },
                            content = content,
                        )
                        ActionBar(
                            id = item.id,
                            locked = isLocked,
                            onDelete = { onDelete(item) },
                            onLock = { onLock(item) },
                            onLockedTap = showLocked,
                            modifier = Modifier.align(Alignment.BottomCenter),
                        )
                    }
                }
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = ACTION_BAR_SPACE))
        }
    }
}

/** The page of the start item without the [hidden] items; when it is hidden itself, the page of the item before it. */
private fun ViewerRequest.startPage(hidden: Set<String>): Int = items.take(startIndex + 1).count { it.id !in hidden } - 1

/** Puts [page] back in place, also when a finger was already dragging it away. */
private suspend fun PagerState.returnTo(page: Int) = scroll(MutatePriority.PreventUserInput) {
    scrollBy((page - currentPage - currentPageOffsetFraction) * (layoutInfo.pageSize + layoutInfo.pageSpacing))
}

/** Horizontal drag that follows the finger and springs back; past [SWIPE_FRACTION] of the width it acts, unless [zoom] forbids it. */
@Composable
private fun Modifier.swipeToAct(zoom: ZoomState, onSwipeLeft: () -> Unit, onSwipeRight: () -> Unit): Modifier {
    var width by remember { mutableIntStateOf(0) }
    val left by rememberUpdatedState(onSwipeLeft)
    val right by rememberUpdatedState(onSwipeRight)
    return onSizeChanged { width = it.width }
        .draggable(
            orientation = Orientation.Horizontal,
            state = rememberDraggableState { if (zoom.allowsSwipe) zoom.swipeOffset += it },
            onDragStopped = {
                val threshold = width * SWIPE_FRACTION
                val offset = zoom.swipeOffset
                when {
                    !zoom.allowsSwipe -> {}
                    offset <= -threshold -> left()
                    offset >= threshold -> right()
                }
                animate(offset, 0f, animationSpec = spring()) { value, _ -> zoom.swipeOffset = value }
            },
        )
        .graphicsLayer { translationX = zoom.swipeOffset }
}

@Composable
private fun ActionBar(id: String, locked: Boolean, onDelete: () -> Unit, onLock: () -> Unit, onLockedTap: () -> Unit, modifier: Modifier) {
    Row(
        modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.55f)).navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (locked) {
            Button(onClick = onLockedTap, colors = ButtonDefaults.buttonColors(containerColor = Color.Gray), modifier = Modifier.testTag("viewerDeleteLocked:$id")) {
                Icon(Icons.Default.Lock, stringResource(R.string.gallery_locked))
            }
            Row(
                Modifier.testTag("viewerLocked:$id").padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(Icons.Default.Lock, null, tint = LOCK_GREEN)
                Text(stringResource(R.string.gallery_locked), color = Color.White)
            }
        } else {
            Button(onClick = onDelete, colors = ButtonDefaults.buttonColors(containerColor = DELETE_RED), modifier = Modifier.testTag("viewerDelete:$id")) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, null)
                Icon(Icons.Default.Delete, stringResource(R.string.gallery_delete))
            }
            Button(onClick = onLock, colors = ButtonDefaults.buttonColors(containerColor = LOCK_GREEN), modifier = Modifier.testTag("viewerLock:$id")) {
                Icon(Icons.Default.Lock, stringResource(R.string.gallery_lock))
                Icon(Icons.AutoMirrored.Filled.ArrowForward, null)
            }
        }
    }
}

private const val SWIPE_FRACTION = 0.3f
private val ACTION_BAR_SPACE = 72.dp
private val DELETE_RED = Color(0xFFC62828)
private val LOCK_GREEN = Color(0xFF2E7D32)

@Composable
private fun InfoHeader(
    item: ViewerItem,
    lookupTakenAt: suspend (ViewerItem) -> LocalDateTime?,
    locked: Boolean,
    /** Null leaves the share button out. */
    onShare: (() -> Unit)?,
    presence: PresenceInfo? = null,
    nasPresence: NasPresence? = null,
    searching: PhoneSearchRun? = null,
    onSearch: () -> Unit = {},
    onCancelSearch: () -> Unit = {},
) {
    val takenAt by produceState(item.takenAt, item.id) {
        if (value == null) value = runCatching { lookupTakenAt(item) }.getOrNull()
    }
    val date = takenAt?.let(::formatTakenAt) ?: item.fallbackMonth?.let { monthTitle(it) }
    Row(
        Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.55f)).statusBarsPadding().padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp)
            .testTag("viewerHeader"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            if (item.folder.isNotEmpty()) Text(item.folder, color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.labelLarge)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(item.name, color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                if (locked) LockBadge()
            }
            date?.let { Text(it, color = Color.White, style = MaterialTheme.typography.bodyMedium) }
            if (presence != null) PresenceLine(item.id, presence, searching, onSearch, onCancelSearch)
            if (nasPresence != null) NasPresenceLine(item.id, nasPresence)
        }
        if (onShare != null) {
            IconButton(onClick = onShare, modifier = Modifier.testTag("viewerShare:${item.id}")) {
                Icon(Icons.Default.Share, stringResource(R.string.gallery_share), tint = Color.White)
            }
        }
    }
}

@Composable
private fun NasPresenceLine(id: String, presence: NasPresence) {
    val (icon, text) = when (presence) {
        NasPresence.PRESENT -> Icons.Default.CloudDone to R.string.presence_on_nas
        NasPresence.ABSENT -> Icons.Default.CloudOff to R.string.presence_not_on_nas
        NasPresence.OTHER_FOLDER -> Icons.Default.CloudOff to R.string.status_other_folder
        NasPresence.UNKNOWN -> Icons.Default.QuestionMark to R.string.presence_nas_unknown
    }
    Row(
        Modifier.testTag("viewerNasPresence:$id"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            icon,
            contentDescription = stringResource(text),
            tint = Color.White,
            modifier = Modifier.size(20.dp).background(Color.Black.copy(alpha = 0.55f), CircleShape).padding(3.dp),
        )
        Text(stringResource(text), color = Color.White, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f, fill = false))
    }
}

/** Whether the phone has the item and why; for an unknown presence, a button to search the phone for it. */
@Composable
private fun PresenceLine(id: String, presence: PresenceInfo, searching: PhoneSearchRun?, onSearch: () -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    Row(
        Modifier.testTag("viewerPresence:$id"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        PhonePresenceBadge(presence)
        if (searching != null) {
            val progress = searching.progress
            Text(
                if (progress == null) {
                    stringResource(R.string.presence_search_started)
                } else {
                    stringResource(
                        R.string.presence_searching,
                        Formatter.formatShortFileSize(context, progress.doneBytes),
                        Formatter.formatShortFileSize(context, progress.totalBytes),
                    )
                },
                color = Color.White,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f, fill = false).testTag("viewerSearchProgress:$id"),
            )
            TextButton(onClick = onCancel, modifier = Modifier.testTag("viewerSearchCancel:$id")) {
                Text(stringResource(R.string.cancel))
            }
        } else {
            Text(
                stringResource(presenceText(presence)),
                color = Color.White,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (presence.presence == PhonePresence.UNKNOWN) {
                TextButton(onClick = onSearch, modifier = Modifier.testTag("viewerSearch:$id")) {
                    Text(stringResource(R.string.presence_search))
                }
            }
        }
    }
}

/** E.g. "za 24 december 2026, 14:32" in the phone's language. */
fun formatTakenAt(at: LocalDateTime, locale: Locale = Locale.getDefault()): String =
    at.format(DateTimeFormatter.ofPattern("EEE d MMMM yyyy, HH:mm", locale))
