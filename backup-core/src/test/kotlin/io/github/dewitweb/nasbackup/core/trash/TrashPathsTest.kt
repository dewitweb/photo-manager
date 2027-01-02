// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.trash

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TrashPathsTest {
    private val id = "0a1b2c3d-0000-4000-8000-123456789abc"
    private val roots = listOf("/home/photos", "/home/photos/extra")

    private fun place(root: String = "/home/photos", id: String = this.id, path: String = "/home/photos/2026/a.jpg", name: String = "a.jpg") =
        TrashPaths.place(roots, root, id, path, name)

    @Test
    fun `the place follows from the record`() {
        assertEquals("/home/photos/.photo-manager-trash/$id/a.jpg", place()!!.file)
        assertEquals("/home/photos/.photo-manager-trash/$id", place()!!.folder)
    }

    @Test
    fun `a changed record never gives a place`() {
        for (root in listOf("/home", "/home/photos/", "/home/photos/2026", "/", "", "home/photos")) assertNull(place(root = root), root)
        for (bad in listOf("", "..", ".", "2026", "$id/..", "../$id", id.uppercase(), "$id ", "$id\n", id.dropLast(1))) assertNull(place(id = bad), bad)
        for (name in listOf("", ".", "..", "b.jpg", "x/a.jpg", "2026/a.jpg", "..\\a.jpg")) assertNull(place(name = name), name)
        for (path in listOf("/home/other/a.jpg", "/home/photos2/a.jpg", "/home/photos/../a.jpg", "/home/photos//a.jpg", "/home/photos", "a.jpg")) {
            assertNull(place(path = path), path)
        }
        assertNull(place(path = "/home/photos/x/..", name = ".."))
        assertNull(place(path = "/home/photos/x\\a.jpg", name = "x\\a.jpg"))
    }

    @Test
    fun `nothing in a trash or a folder of the NAS gets a place`() {
        for (dir in listOf(TrashPaths.DIR, ".recycle", "#recycle", "@eaDir", "#Recycle")) {
            assertNull(place(path = "/home/photos/$dir/sub/a.jpg"), dir)
            assertTrue(TrashPaths.isReserved("/home/$dir"))
        }
        assertFalse(TrashPaths.isReserved("/home/photos/recycle/#1.jpg"))
        assertNotNull(place(path = "/home/photos/#1.jpg", name = "#1.jpg"))
    }

    @Test
    fun `the deepest backup folder counts`() {
        assertEquals("/home/photos", TrashPaths.rootFor(roots, "/home/photos/2026/a.jpg"))
        assertEquals("/home/photos/extra", TrashPaths.rootFor(roots, "/home/photos/extra/a.jpg"))
        assertEquals("/home/photos", TrashPaths.rootFor(roots, "/home/photos/extra2/a.jpg"))
        assertNull(TrashPaths.rootFor(roots, "/home/a.jpg"))
        assertNull(TrashPaths.rootFor(roots, "/home/photos"))
    }
}
