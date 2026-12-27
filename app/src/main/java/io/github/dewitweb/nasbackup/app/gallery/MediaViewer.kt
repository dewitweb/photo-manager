package io.github.dewitweb.nasbackup.app.gallery

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import io.github.dewitweb.nasbackup.core.media.MediaKind

/**
 * One photo/video in the full-screen viewer. [image] is the Coil model of the full picture, [preview] the thumbnail
 * shown while it loads (and for videos until playback starts).
 */
data class ViewerItem(val id: String, val name: String, val kind: MediaKind, val image: Any, val preview: Any)

data class ViewerRequest(val items: List<ViewerItem>, val startIndex: Int)

/** Full-screen viewer: swipe up for the next item, down for the previous one; back closes it. */
@Composable
fun MediaViewer(request: ViewerRequest, onClose: () -> Unit, modifier: Modifier = Modifier) {
    BackHandler(onBack = onClose)
    val pager = rememberPagerState(initialPage = request.startIndex.coerceIn(0, (request.items.size - 1).coerceAtLeast(0))) {
        request.items.size
    }
    VerticalPager(state = pager, modifier = modifier.fillMaxSize().background(Color.Black).testTag("viewer"), key = { request.items[it].id }) { page ->
        val item = request.items[page]
        Box(Modifier.fillMaxSize().testTag("viewerPage:${item.id}")) {
            AsyncImage(
                model = if (item.kind == MediaKind.IMAGE) item.image else item.preview,
                placeholder = null,
                contentDescription = item.name,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
            if (item.kind == MediaKind.VIDEO) {
                Icon(Icons.Default.PlayCircle, null, Modifier.align(Alignment.Center).size(72.dp), tint = Color.White)
            }
            Text(
                item.name,
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.fillMaxWidth().statusBarsPadding().background(Color.Black.copy(alpha = 0.4f)).padding(12.dp),
            )
        }
    }
}
