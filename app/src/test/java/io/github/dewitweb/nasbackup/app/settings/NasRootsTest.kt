// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NasRootsTest {
    private val settings = NasSettings(photoBaseDir = "/home/A", folderBaseDir = "/home/F")

    @Test
    fun `a copy counts only strictly below the folder of its own source`() {
        assertTrue(settings.isInNasRoot("media", "/home/A/2026/12/a.jpg"))
        assertTrue(settings.isInNasRoot("folder:x", "/home/F/Docs/a.pdf"))
        assertFalse(settings.isInNasRoot("media", "/home/F/Docs/a.jpg"))
        assertFalse(settings.isInNasRoot("folder:x", "/home/A/2026/12/a.pdf"))
        listOf(null, "", "/home/A", "/home/A/", "/home", "home/A/a.jpg", "/home/A/../B/a.jpg").forEach {
            assertFalse("$it", settings.isInNasRoot("media", it))
        }
    }

    @Test
    fun `a folder whose name only starts the same, or that matches as a pattern, is another folder`() {
        assertFalse(settings.isInNasRoot("media", "/home/AB/a.jpg"))
        assertFalse(settings.isInNasRoot("media", "/home/a/a.jpg"))
        val patterns = settings.copy(photoBaseDir = "/home/my_100%")
        assertTrue(patterns.isInNasRoot("media", "/home/my_100%/a_%.jpg"))
        assertFalse(patterns.isInNasRoot("media", "/home/myX100%/a.jpg"))
        assertFalse(patterns.isInNasRoot("media", "/home/my_100 photos/a.jpg"))
    }

    @Test
    fun `the configured folder is normalized, and a blank or invalid one holds nothing`() {
        assertTrue(settings.copy(photoBaseDir = "//home//A/").isInNasRoot("media", "/home/A/a.jpg"))
        listOf("", " ", "/", "//", "home/A", "/home/../A").forEach {
            assertNull(it, settings.copy(photoBaseDir = it).nasRootOf("media"))
            assertFalse(it, settings.copy(photoBaseDir = it).isInNasRoot("media", "/home/A/a.jpg"))
        }
        assertEquals("/home/F", settings.copy(photoBaseDir = "").nasRootOf("folder:x"))
    }

    @Test
    fun `a copy at or below a shared folder inside a backup folder never counts, the rest does`() {
        val inside = settings.copy(sharedDir = "/home/A/Family")
        listOf("/home/A/Family", "/home/A/Family/2026/a.jpg", "/home/A//family/a.jpg").forEach { assertFalse(it, inside.isInNasRoot("media", it)) }
        assertTrue(inside.isInNasRoot("media", "/home/A/2026/12/a.jpg"))
        assertTrue(inside.isInNasRoot("media", "/home/A/Family2/a.jpg"))
        assertTrue(inside.isInNasRoot("folder:x", "/home/F/Docs/a.pdf"))
        val accented = settings.copy(sharedDir = "/home/A/caf\u00e9")
        assertFalse(accented.isInNasRoot("media", "/home/A/cafe\u0301/a.jpg"))
    }

    @Test
    fun `no copy counts when the shared folder equals or contains the backup folder`() {
        listOf("/home/A", "/home/a/", "/home").forEach {
            assertFalse(it, settings.copy(sharedDir = it).isInNasRoot("media", "/home/A/2026/12/a.jpg"))
        }
        assertTrue(settings.copy(sharedDir = "/home/A").isInNasRoot("folder:x", "/home/F/Docs/a.pdf"))
    }

    @Test
    fun `a separate shared folder changes nothing and an invalid one makes no copy count`() {
        assertTrue(settings.copy(sharedDir = "/photos").isInNasRoot("media", "/home/A/a.jpg"))
        listOf("/", "photos", "/photos/../home", "/a\\b").forEach {
            assertFalse(it, settings.copy(sharedDir = it).isInNasRoot("media", "/home/A/a.jpg"))
        }
    }
}
