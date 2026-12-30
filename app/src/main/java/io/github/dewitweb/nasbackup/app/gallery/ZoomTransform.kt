// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.center

/** How a photo is drawn in its box: scaled around the box centre, then moved by [offset] pixels. */
data class ZoomTransform(val scale: Float = 1f, val offset: Offset = Offset.Zero) {
    /**
     * Scales by [factor] and keeps the photo point that was at [from] at [to] (box coordinates), as far as the edges of
     * the photo allow. The scale stays between [minScale] and [MAX_SCALE].
     */
    fun zoomed(factor: Float, from: Offset, to: Offset, image: Size, box: Size, minScale: Float = 1f): ZoomTransform {
        val next = (scale * factor).coerceIn(minScale, MAX_SCALE)
        val moved = (to - box.center) - (from - box.center - offset) * (next / scale)
        return ZoomTransform(next, moved).clamped(image, box)
    }

    /** Keeps the photo edges outside the box, and the photo centred in a direction where it is smaller than the box. */
    fun clamped(image: Size, box: Size): ZoomTransform {
        val fitted = fittedSize(image, box)
        val x = ((fitted.width * scale - box.width) / 2).coerceAtLeast(0f)
        val y = ((fitted.height * scale - box.height) / 2).coerceAtLeast(0f)
        return copy(offset = Offset(offset.x.coerceIn(-x, x), offset.y.coerceIn(-y, y)))
    }

    companion object {
        const val MAX_SCALE = 5f
        const val DOUBLE_TAP_SCALE = 2.5f
    }
}

/** Size of an [image] that is shown whole and as large as possible in [box]. */
fun fittedSize(image: Size, box: Size): Size {
    if (image.width <= 0f || image.height <= 0f) return Size.Zero
    return image * minOf(box.width / image.width, box.height / image.height)
}

/**
 * Longest edge at which to decode a photo of [longestEdge] pixels for zooming: at most [MAX_SHARP_EDGE], so at most
 * 64 MB. Only halved sizes, because decoders then never make a full-size bitmap on the way: 8160 to 4096 would first
 * decode all 50 MP (200 MB), 8160 to 4080 does not.
 */
fun sharpEdge(longestEdge: Int): Int {
    var edge = longestEdge
    while (edge > MAX_SHARP_EDGE) edge /= 2
    return edge
}

private const val MAX_SHARP_EDGE = 4096
