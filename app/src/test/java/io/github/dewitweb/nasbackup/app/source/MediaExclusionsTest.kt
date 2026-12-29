// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.source

import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.ScannedFile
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
    fun `rules never apply to files of an extra chosen folder`() {
        val inFolder = file("folder:tree:1", "DCIM/Camera/a.jpg").copy(source = "folder:tree")
        val rules = MediaExclusions(folders = setOf("DCIM"), apps = setOf("Camera"), photos = setOf(ExcludedPhoto.of(inFolder)))
        assertFalse(rules.excludes(inFolder))
        assertTrue(rules.excludes(inFolder.copy(source = "media")))
    }

    private val photo = file("media:12", "DCIM/Camera/a.jpg")
    private val single = MediaExclusions(photos = setOf(ExcludedPhoto.of(photo)))

    @Test
    fun `a single photo is excluded by its own key only, as scanned and as recorded`() {
        assertTrue(single.excludes(photo))
        assertTrue(single.excludes(BackupFileEntity(photo.key, "media", "u", photo.name, photo.relativePath, 10, 20, 30)))
        assertFalse(single.excludes(photo.copy(key = "media:1")))
    }

    @Test
    fun `a single photo stays excluded when edited in place or moved unchanged`() {
        assertTrue(single.excludes(photo.copy(size = 11, modifiedAt = 21)))
        assertTrue(single.excludes(photo.copy(relativePath = "Pictures/Album/a.jpg")))
    }

    @Test
    fun `regression - a photo without a capture date stays excluded when edited in place`() {
        val undated = photo.copy(modifiedAt = 20, capturedAt = 20)
        val rules = MediaExclusions(photos = setOf(ExcludedPhoto.of(undated)))
        assertTrue(rules.excludes(undated.copy(size = 11, modifiedAt = 25, capturedAt = 25)))
        assertFalse(rules.excludes(undated.copy(size = 11, modifiedAt = 25, capturedAt = 24)))
        assertFalse(rules.excludes(file("media:12", "DCIM/Camera/b.jpg").copy(modifiedAt = 25, capturedAt = 25)))
    }

    @Test
    fun `a damaged photo entry keeps out only the photo with its key`() {
        val rules = MediaExclusions(damagedPhotos = setOf("media:12"))
        assertFalse(rules.isEmpty)
        assertTrue(rules.excludes(photo))
        assertFalse(rules.excludes(photo.copy(key = "media:1")))
        assertFalse(rules.excludes(photo.copy(source = "folder:x")))
    }

    @Test
    fun `a key that MediaStore gave to another file does not exclude that file`() {
        assertFalse(single.excludes(file("media:12", "DCIM/Camera/b.jpg")))
        assertFalse(single.excludes(photo.copy(capturedAt = 31)))
        assertFalse(single.excludes(photo.copy(relativePath = "Pictures/a.jpg", size = 11)))
        assertFalse(single.excludes(photo.copy(relativePath = "Pictures/a.jpg", modifiedAt = 21)))
    }

    private fun file(key: String, path: String) =
        ScannedFile(key, "media", "u", path.substringAfterLast('/'), path, size = 10, modifiedAt = 20, capturedAt = 30)

    private fun MediaExclusions.excludes(key: String, path: String) = excludes(file(key, path))
}
