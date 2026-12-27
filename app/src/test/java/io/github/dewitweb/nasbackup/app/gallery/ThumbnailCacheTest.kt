// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import io.github.dewitweb.nasbackup.core.media.MediaKind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ThumbnailCacheTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val photo = NasThumbnail("/p/a.jpg", size = 100, modifiedAtMillis = 1, kind = MediaKind.IMAGE)

    @Test
    fun `stores and returns a thumbnail`() {
        val cache = ThumbnailCache(tmp.newFolder())
        cache.put(photo, byteArrayOf(1, 2))
        assertArrayEquals(byteArrayOf(1, 2), cache.get(photo)!!.readBytes())
    }

    @Test
    fun `regression - a changed file on the NAS does not reuse the old thumbnail`() {
        val cache = ThumbnailCache(tmp.newFolder())
        cache.put(photo, byteArrayOf(1))
        assertNull(cache.get(photo.copy(size = 101)))
        assertNull(cache.get(photo.copy(modifiedAtMillis = 2)))
    }

    @Test
    fun `removes the least recently used thumbnails when full`() {
        val cache = ThumbnailCache(tmp.newFolder(), maxBytes = 10)
        val old = photo.copy(path = "/p/old.jpg")
        cache.put(old, ByteArray(6)).setLastModified(1_000)
        cache.put(photo, ByteArray(6))
        assertNull(cache.get(old))
        assertNotNull(cache.get(photo))
    }
}
