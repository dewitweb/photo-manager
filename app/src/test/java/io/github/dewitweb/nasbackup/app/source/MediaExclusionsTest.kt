// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.source

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaExclusionsTest {
    @Test
    fun `empty rules exclude nothing`() {
        val rules = MediaExclusions()
        assertFalse(rules.excludes("media:1", "DCIM/Camera/a.jpg"))
        assertFalse(rules.excludes("media:2", "a.jpg"))
    }

    @Test
    fun `folder excludes its files and all subfolders`() {
        val rules = MediaExclusions(folders = setOf("DCIM/Camera"))
        assertTrue(rules.excludes("media:1", "DCIM/Camera/a.jpg"))
        assertTrue(rules.excludes("media:2", "DCIM/Camera/sub/deeper/b.mp4"))
    }

    @Test
    fun `folder does not exclude its parent or sibling folders`() {
        val rules = MediaExclusions(folders = setOf("DCIM/Camera"))
        assertFalse(rules.excludes("media:1", "DCIM/a.jpg"))
        assertFalse(rules.excludes("media:2", "DCIM/Screenshots/b.png"))
    }

    @Test
    fun `folder matches whole path segments only`() {
        val rules = MediaExclusions(folders = setOf("DCIM/Cam"))
        assertFalse(rules.excludes("media:1", "DCIM/Camera/a.jpg"))
        assertTrue(rules.excludes("media:2", "DCIM/Cam/a.jpg"))
    }

    @Test
    fun `folder rule never matches a file name`() {
        val rules = MediaExclusions(folders = setOf("DCIM/a.jpg", "b.jpg"))
        assertFalse(rules.excludes("media:1", "DCIM/a.jpg"))
        assertFalse(rules.excludes("media:2", "b.jpg"))
    }

    @Test
    fun `folder ignores case and leading or trailing slashes`() {
        val rules = MediaExclusions(folders = setOf("/dcim/camera/"))
        assertTrue(rules.excludes("media:1", "DCIM/Camera/a.jpg"))
    }

    @Test
    fun `blank folder excludes nothing`() {
        val rules = MediaExclusions(folders = setOf("", "  ", "/"))
        assertFalse(rules.excludes("media:1", "DCIM/Camera/a.jpg"))
        assertFalse(rules.excludes("media:2", "a.jpg"))
    }

    @Test
    fun `app excludes files of that category ignoring case`() {
        val rules = MediaExclusions(apps = setOf("whatsapp"))
        assertTrue(rules.excludes("media:1", "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/a.jpg"))
        assertTrue(rules.excludes("media:2", "Movies/WhatsApp/v.mp4"))
        assertFalse(rules.excludes("media:3", "DCIM/Camera/a.jpg"))
    }

    @Test
    fun `app does not exclude files without a category`() {
        val rules = MediaExclusions(apps = setOf("a.jpg", "Camera"))
        assertFalse(rules.excludes("media:1", "a.jpg"))
    }

    @Test
    fun `key matches exactly`() {
        val rules = MediaExclusions(keys = setOf("media:12"))
        assertTrue(rules.excludes("media:12", "DCIM/Camera/a.jpg"))
        assertFalse(rules.excludes("media:1", "DCIM/Camera/a.jpg"))
        assertFalse(rules.excludes("MEDIA:12", "DCIM/Camera/a.jpg"))
    }
}
