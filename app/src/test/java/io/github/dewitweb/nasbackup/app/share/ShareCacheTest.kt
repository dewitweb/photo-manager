// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ShareCacheTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private var now = 10 * ShareCache.DAY_MILLIS
    private val cache by lazy { ShareCache(File(tmp.root, "share"), clock = { now }) }

    @Test
    fun `files keep their name, a duplicate gets a number and unsafe characters are replaced`() {
        val folder = cache.newFolder()
        val first = cache.target(folder, "IMG_1.jpg").apply { writeText("x") }
        assertEquals("IMG_1.jpg", first.name)
        assertEquals("IMG_1 (2).jpg", cache.target(folder, "IMG_1.jpg").name)
        assertEquals("a_b.jpg", cache.target(folder, "a/b.jpg").name)
        assertEquals("bestand", cache.target(folder, "..").name)
        assertEquals(folder, first.parentFile)
    }

    @Test
    fun `cleanup removes shares older than a day and keeps newer ones`() {
        val old = cache.newFolder()
        cache.target(old, "a.jpg").writeText("x")
        val recent = cache.newFolder()
        cache.target(recent, "b.jpg").writeText("x")
        old.setLastModified(now - ShareCache.DAY_MILLIS - 1)
        recent.setLastModified(now - ShareCache.DAY_MILLIS + 60_000)

        cache.cleanup()

        assertFalse(old.exists())
        assertTrue(File(recent, "b.jpg").exists())
    }

    @Test
    fun `cleanup without a share folder does nothing`() {
        cache.cleanup()
        assertFalse(cache.dir.exists())
    }
}
