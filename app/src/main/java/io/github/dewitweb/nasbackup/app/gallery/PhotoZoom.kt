// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import androidx.compose.animation.core.animate
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.center
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.util.lerp
import coil3.compose.AsyncImage
import io.github.dewitweb.nasbackup.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Counts the fingers on the whole viewer for all its [pages], as two fingers can be on two pages. */
class FingerGuard {
    private val pages = mutableListOf<ZoomState>()

    /** The running gesture has or had two fingers. */
    var two = false
        private set

    fun add(page: ZoomState) {
        pages += page
    }

    fun remove(page: ZoomState) {
        pages -= page
    }

    internal fun start() {
        two = false
        pages.forEach { it.start() }
    }

    internal fun guard() {
        two = true
        pages.forEach { it.guard() }
    }

    /** Android took the gesture away, for example to rotate the screen: a half swipe does nothing. */
    internal fun cancel() = pages.forEach { it.guard() }

    internal fun end() = pages.forEach { it.end() }
}

/** Zoom of one page of the viewer, and whether the running gesture belongs to the zoom instead of the page. */
@Stable
class ZoomState(private val scope: CoroutineScope, internal val fingers: FingerGuard) {
    var transform by mutableStateOf(ZoomTransform())
        private set
    val isZoomed by derivedStateOf { transform.scale != 1f }
    val canZoomIn by derivedStateOf { image != null && transform.scale < ZoomTransform.MAX_SCALE }

    /** How far the page is swiped sideways, see `swipeToAct`. */
    var swipeOffset by mutableFloatStateOf(0f)

    /** The photo could not be loaded, so there is none to show. */
    var failed by mutableStateOf(false)
        private set

    /** Size of the loaded photo (only its shape matters); null while there is nothing to zoom. */
    private var image by mutableStateOf<Size?>(null)
    private var box = Size.Zero
    private var animation: Job? = null

    /** The last gesture started zoomed or had two fingers. Kept until the next one, as a swipe reports its end late. */
    private var guarded = false
    private var touching = false

    /** While false, a swipe may not delete or lock. */
    val allowsSwipe get() = !guarded && !isZoomed

    /** While false, a long press may not open the lock menu. */
    val allowsLongPress get() = !isZoomed && !(guarded && touching)

    fun onLoading() {
        failed = false
    }

    fun onLoaded(size: Size) {
        failed = false
        image = size
        transform = transform.clamped(size, box)
    }

    fun onFailed() {
        failed = true
        image = null
        reset()
    }

    fun onBox(size: IntSize) {
        val rotated = size.width.toFloat() != box.width
        box = size.toSize()
        if (rotated) reset() else image?.let { transform = transform.clamped(it, box) }
    }

    fun reset() {
        animation?.cancel()
        transform = ZoomTransform()
    }

    fun toggle(at: Offset) = zoomTo(if (isZoomed) 1f else ZoomTransform.DOUBLE_TAP_SCALE, at)

    /** Doubles or halves the zoom around the centre. */
    fun step(zoomIn: Boolean) = zoomTo(transform.scale * if (zoomIn) 2f else 0.5f, box.center)

    private fun zoomTo(scale: Float, at: Offset) {
        val from = transform
        val target = from.zoomed(scale / from.scale, at, at, image ?: return, box)
        animation?.cancel()
        animation = scope.launch {
            animate(0f, 1f) { value, _ ->
                transform = if (value == 1f) target else ZoomTransform(lerp(from.scale, target.scale, value), lerp(from.offset, target.offset, value))
            }
        }
    }

    internal fun start() {
        animation?.cancel()
        guarded = isZoomed
        touching = true
    }

    /** From now on until all fingers are up the page gets nothing; a swipe that was already under way is undone. */
    internal fun guard() {
        guarded = true
        swipeOffset = 0f
    }

    internal fun move(factor: Float, from: Offset, to: Offset) {
        transform = transform.zoomed(factor, from, to, image ?: return, box, minScale = MIN_PINCH_SCALE)
    }

    internal fun end() {
        touching = false
        // Hardly zoomed looks like not zoomed, but would block the swipes.
        if (isZoomed && transform.scale < SNAP_SCALE) zoomTo(1f, box.center)
    }

    private companion object {
        const val MIN_PINCH_SCALE = 0.7f
        const val SNAP_SCALE = 1.05f
    }
}

/**
 * Takes every gesture that had two fingers from all pages, so none can delete, lock or change; goes around the pager, as
 * it must see each event first. [applies] is asked when the second finger comes down. [onTwoFingers] then gets the
 * [shownId] of the moment the gesture began.
 */
fun Modifier.guardTwoFingers(fingers: FingerGuard, applies: () -> Boolean, shownId: () -> String?, onTwoFingers: (String?) -> Unit): Modifier =
    pointerInput(fingers) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            fingers.start()
            val id = shownId()
            var event = currentEvent
            while (event.changes.any { it.pressed }) {
                if (!fingers.two && event.changes.count { it.pressed } > 1 && applies()) {
                    fingers.guard()
                    onTwoFingers(id)
                }
                if (fingers.two) event.changes.forEach { it.consume() }
                event = awaitPointerEvent(PointerEventPass.Initial)
            }
            // Nothing takes an event before this, so an end that is already consumed is a cancelled gesture.
            if (!fingers.two && event.changes.all { it.isConsumed }) fingers.cancel()
            if (fingers.two) event.changes.forEach { it.consume() }
            fingers.end()
        }
    }

/**
 * Pinch and drag for [zoom], inside [guardTwoFingers]. Goes around the page's own gestures and takes the moves of a
 * zoomed photo from them. One finger on a photo that is not zoomed is left alone.
 */
fun Modifier.zoomGestures(zoom: ZoomState): Modifier = pointerInput(zoom) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        var dragging = false
        var event = currentEvent
        while (event.changes.any { it.pressed }) {
            // A tap on a button in the page still works while zoomed: only a real drag is taken.
            if (!dragging && zoom.isZoomed) {
                dragging = event.changes.any { it.id == down.id && (it.position - down.position).getDistance() >= viewConfiguration.touchSlop }
            }
            if (zoom.fingers.two || dragging) {
                val from = event.calculateCentroid(useCurrent = false)
                val to = event.calculateCentroid(useCurrent = true)
                if (from.isSpecified && to.isSpecified) zoom.move(event.calculateZoom(), from, to)
                event.changes.forEach { it.consume() }
            }
            event = awaitPointerEvent(PointerEventPass.Initial)
        }
        if (dragging) event.changes.forEach { it.consume() }
    }
}

/** Double tap for [zoom]. Consumes nothing, so a tap and a long press of the page stay as they are. */
private fun Modifier.doubleTapZoom(zoom: ZoomState): Modifier = pointerInput(zoom) {
    var last: PointerInputChange? = null
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) { awaitTap(down) }
        val first = last
        last = up
        if (up != null && first != null && down.uptimeMillis - first.uptimeMillis <= viewConfiguration.doubleTapTimeoutMillis &&
            (down.position - first.position).getDistance() <= DOUBLE_TAP_DISTANCE.toPx()
        ) {
            last = null
            zoom.toggle(up.position)
        }
    }
}

/** The end of a tap that began with [down], or null when it became something else. */
private suspend fun AwaitPointerEventScope.awaitTap(down: PointerInputChange): PointerInputChange? {
    while (true) {
        val change = awaitPointerEvent().changes.singleOrNull() ?: return null
        if (change.isConsumed || (change.position - down.position).getDistance() > viewConfiguration.touchSlop) return null
        if (change.changedToUpIgnoreConsumed()) return change
    }
}

/** The photo of [item], drawn with [zoom]. A sharper version comes over it while zoomed; until then, or if it fails, this one stays. Tells when there is no photo to show. */
@Composable
fun ZoomablePhoto(item: ViewerItem, zoom: ZoomState) {
    val zoomIn = stringResource(R.string.viewer_zoom_in)
    val zoomOut = stringResource(R.string.viewer_zoom_out)
    Box(
        Modifier.fillMaxSize().onSizeChanged(zoom::onBox).doubleTapZoom(zoom).graphicsLayer {
            val t = zoom.transform
            scaleX = t.scale
            scaleY = t.scale
            translationX = t.offset.x
            translationY = t.offset.y
        },
    ) {
        AsyncImage(
            model = item.image,
            placeholder = null,
            contentDescription = item.name,
            contentScale = ContentScale.Fit,
            onLoading = { zoom.onLoading() },
            onError = { zoom.onFailed() },
            onSuccess = { zoom.onLoaded(Size(it.result.image.width.toFloat(), it.result.image.height.toFloat())) },
            modifier = Modifier.fillMaxSize().semantics {
                customActions = listOfNotNull(
                    CustomAccessibilityAction(zoomIn) { zoom.step(zoomIn = true); true }.takeIf { zoom.canZoomIn },
                    CustomAccessibilityAction(zoomOut) { zoom.step(zoomIn = false); true }.takeIf { zoom.isZoomed },
                )
            },
        )
        if (zoom.isZoomed) {
            val context = LocalContext.current
            AsyncImage(
                model = remember(item.image) { sharpRequest(context, item.image) },
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
    if (zoom.failed && item.image != NoNasPreview) {
        Box(Modifier.fillMaxSize().padding(horizontal = 32.dp), contentAlignment = Alignment.Center) {
            Text(
                stringResource(R.string.viewer_photo_failed),
                color = Color.White,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag("viewerFailed:${item.id}"),
            )
        }
    }
}

private val DOUBLE_TAP_DISTANCE = 100.dp
