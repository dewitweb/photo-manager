// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.backup

import io.github.dewitweb.nasbackup.core.testing.FakeNas
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RelocatorTest {
    private val nas = FakeNas()
    private val relocator = Relocator()

    @Test
    fun `moves a file into the new folder layout`() {
        nas.put("/b/2026/12/a.jpg", byteArrayOf(1, 2))
        val result = nas.connect().use { relocator.move(it, "/b/2026/12/a.jpg", "/b/Camera/2026/12/a.jpg") }
        assertEquals("/b/Camera/2026/12/a.jpg", result)
        assertArrayEquals(byteArrayOf(1, 2), nas.files["/b/Camera/2026/12/a.jpg"])
        assertNull(nas.files["/b/2026/12/a.jpg"])
    }

    @Test
    fun `regression - never overwrites a different file at the target`() {
        nas.put("/b/2026/12/a.jpg", byteArrayOf(1))
        nas.put("/b/Camera/2026/12/a.jpg", byteArrayOf(9))
        val result = nas.connect().use { relocator.move(it, "/b/2026/12/a.jpg", "/b/Camera/2026/12/a.jpg") }
        assertEquals("/b/Camera/2026/12/a (1).jpg", result)
        assertArrayEquals(byteArrayOf(9), nas.files["/b/Camera/2026/12/a.jpg"])
        assertArrayEquals(byteArrayOf(1), nas.files["/b/Camera/2026/12/a (1).jpg"])
    }

    @Test
    fun `missing source is reported so the file can be backed up again`() {
        assertNull(nas.connect().use { relocator.move(it, "/b/2026/12/gone.jpg", "/b/Camera/2026/12/gone.jpg") })
        assertNull(nas.connect().use { relocator.move(it, "/b/x.jpg", "/b/x.jpg") })
    }

    @Test
    fun `same path is left alone`() {
        nas.put("/b/Camera/2026/12/a.jpg", byteArrayOf(1))
        assertEquals("/b/Camera/2026/12/a.jpg", nas.connect().use { relocator.move(it, "/b/Camera/2026/12/a.jpg", "/b/Camera/2026/12/a.jpg") })
        assertEquals(0L, nas.bytesWritten)
    }

    @Test
    fun `removes emptied folders up to but not including the base`() {
        nas.put("/b/2026/11/keep.jpg", byteArrayOf(1))
        nas.connect().use { it.mkdirs("/b/2026/12") }
        nas.connect().use { relocator.removeEmptyDirs(it, "/b/2026/12", "/b") }
        assertFalse("/b/2026/12" in nas.dirs)
        assertTrue("/b/2026" in nas.dirs, "not empty: still holds 11/")
        assertTrue("/b" in nas.dirs)

        nas.files.clear()
        nas.connect().use { relocator.removeEmptyDirs(it, "/b/2026/11", "/b") }
        assertFalse("/b/2026" in nas.dirs)
        assertTrue("/b" in nas.dirs)
    }

    @Test
    fun `a folder with only Synology thumbnails counts as empty`() {
        nas.put("/b/2026/12/@eaDir/a.jpg/SYNOPHOTO_THUMB_M.jpg", byteArrayOf(1))
        nas.connect().use { relocator.removeEmptyDirs(it, "/b/2026/12", "/b") }
        assertTrue(nas.files.isEmpty())
        assertFalse("/b/2026" in nas.dirs)
        assertTrue("/b" in nas.dirs)
    }

    @Test
    fun `regression - a folder with real files next to thumbnails is kept`() {
        nas.put("/b/2026/12/@eaDir/a.jpg/SYNOPHOTO_THUMB_M.jpg", byteArrayOf(1))
        nas.put("/b/2026/12/b.jpg", byteArrayOf(2))
        nas.connect().use { relocator.removeEmptyDirs(it, "/b/2026/12", "/b") }
        assertEquals(2, nas.files.size)
    }

    @Test
    fun `does not remove folders outside the base`() {
        nas.connect().use { it.mkdirs("/other/empty") }
        nas.connect().use { relocator.removeEmptyDirs(it, "/other/empty", "/b") }
        assertTrue("/other/empty" in nas.dirs)
    }
}
