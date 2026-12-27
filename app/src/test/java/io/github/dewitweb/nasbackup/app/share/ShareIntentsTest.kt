// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.share

import android.content.Intent
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.core.media.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShareIntentsTest {
    private val a = Uri.parse("content://media/external/images/media/1")
    private val b = Uri.parse("content://media/external/video/media/2")

    @Test
    fun `one item is sent with its own type and read access`() {
        val intent = ShareIntents.send(listOf(a), listOf("image/jpeg"))
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals("image/jpeg", intent.type)
        @Suppress("DEPRECATION")
        assertEquals(a, intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        assertEquals(a, intent.clipData!!.getItemAt(0).uri)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }

    @Test
    fun `several items are sent together, every URI in the clip data`() {
        val intent = ShareIntents.send(listOf(a, b), listOf("image/jpeg", "video/mp4"))
        assertEquals(Intent.ACTION_SEND_MULTIPLE, intent.action)
        @Suppress("DEPRECATION")
        assertEquals(listOf(a, b), intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM))
        assertEquals(listOf(a, b), (0 until intent.clipData!!.itemCount).map { intent.clipData!!.getItemAt(it).uri })
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }

    @Test
    fun `mixed types share one family wildcard or any type`() {
        assertEquals("image/jpeg", ShareMime.common(listOf("image/jpeg", "image/jpeg")))
        assertEquals("image/*", ShareMime.common(listOf("image/jpeg", "image/png")))
        assertEquals("*/*", ShareMime.common(listOf("image/jpeg", "video/mp4")))
        assertEquals("*/*", ShareIntents.send(listOf(a, b), listOf("image/png", "video/mp4")).type)
    }

    @Test
    fun `types come from the extension, unknown ones from the kind`() {
        assertEquals("image/jpeg", ShareMime.forName("IMG_1.JPG"))
        assertEquals("video/quicktime", ShareMime.forName("clip.mov"))
        assertEquals("video/*", ShareMime.forName("clip.xyz", MediaKind.VIDEO))
        assertEquals("*/*", ShareMime.forName("noext"))
    }

    @Test
    fun `phone Files URIs are shared as Images or Video URIs`() {
        assertEquals("content://media/external/images/media/7", ShareIntents.phoneUri("content://media/external/file/7", MediaKind.IMAGE))
        assertEquals("content://media/external/video/media/8", ShareIntents.phoneUri("content://media/external/file/8", MediaKind.VIDEO))
        assertEquals("content://media/external/images/media/9", ShareIntents.phoneUri("content://media/external/images/media/9", MediaKind.IMAGE))
    }
}
