// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Test

class ZoomTransformTest {
    private val box = Size(1000f, 2000f)

    /** Fits as 1000 x 500 in [box]. */
    private val landscape = Size(400f, 200f)

    @Test
    fun a_photo_is_fitted_to_the_side_that_limits_it() {
        assertEquals(Size(1000f, 500f), fittedSize(landscape, box))
        assertEquals(Size(500f, 2000f), fittedSize(Size(1000f, 4000f), box))
        assertEquals(Size.Zero, fittedSize(Size.Zero, box))
    }

    @Test
    fun the_point_between_the_fingers_stays_under_the_fingers() {
        val square = Size(1000f, 2000f)
        val at = Offset(700f, 800f)
        val zoomed = ZoomTransform().zoomed(2f, at, at, square, box)
        assertEquals(ZoomTransform(2f, Offset(-200f, 200f)), zoomed)
        // Again from a photo that is already moved, while the fingers move too.
        val to = Offset(650f, 900f)
        val again = zoomed.zoomed(1.5f, at, to, square, box)
        val point = (at - Offset(500f, 1000f) - zoomed.offset) / zoomed.scale
        assertEquals(to, Offset(500f, 1000f) + point * again.scale + again.offset)
    }

    @Test
    fun a_drag_stops_at_the_edges_of_the_photo_and_not_of_the_box() {
        val far = Offset(9000f, 9000f)
        // 2000 x 1000: 500 to move sideways, nothing up or down because it is still lower than the box.
        assertEquals(Offset(500f, 0f), ZoomTransform(2f).zoomed(1f, Offset.Zero, far, landscape, box).offset)
        // 5000 x 2500.
        assertEquals(Offset(-2000f, -250f), ZoomTransform(5f).zoomed(1f, far, Offset.Zero, landscape, box).offset)
    }

    @Test
    fun the_scale_stays_within_its_limits() {
        val at = Offset(100f, 100f)
        assertEquals(5f, ZoomTransform(4f).zoomed(3f, at, at, landscape, box).scale)
        val out = ZoomTransform(2f, Offset(500f, 0f)).zoomed(0.1f, at, at, landscape, box)
        assertEquals(1f, out.scale)
        assertEquals(0f, out.offset.getDistance())
        assertEquals(0.7f, ZoomTransform().zoomed(0.1f, at, at, landscape, box, minScale = 0.7f).scale)
    }

    @Test
    fun large_photos_are_halved_until_they_fit_the_memory_limit() {
        assertEquals(3000, sharpEdge(3000))
        assertEquals(4096, sharpEdge(4096))
        assertEquals(4080, sharpEdge(8160))
        assertEquals(2912, sharpEdge(11648))
    }
}
