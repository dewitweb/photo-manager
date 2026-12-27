// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaCategoryTest {
    @Test
    fun `standard folders use their app subfolder`() {
        assertEquals("Camera", MediaCategory.of("DCIM/Camera/IMG_1.jpg"))
        assertEquals("Screenshots", MediaCategory.of("Pictures/Screenshots/s.png"))
        assertEquals("Signal", MediaCategory.of("Pictures/Signal/a.jpg"))
        assertEquals("WhatsApp", MediaCategory.of("Movies/WhatsApp/v.mp4"))
    }

    @Test
    fun `app media folders use the app's own folder, not the nested media type`() {
        assertEquals("WhatsApp", MediaCategory.of("Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/a.jpg"))
        assertEquals("WhatsApp", MediaCategory.of("Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Video/Sent/v.mp4"))
        assertEquals("com.example", MediaCategory.of("Android/media/com.example/a.jpg"))
    }

    @Test
    fun `files directly in a standard or other folder use that folder`() {
        assertEquals("Pictures", MediaCategory.of("Pictures/a.jpg"))
        assertEquals("Tapo", MediaCategory.of("Tapo/clips/a.mp4"))
    }

    @Test
    fun `files in the storage root have no category`() {
        assertNull(MediaCategory.of("a.jpg"))
    }
}
