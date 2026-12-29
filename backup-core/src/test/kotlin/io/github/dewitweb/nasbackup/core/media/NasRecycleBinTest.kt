// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.media

import io.github.dewitweb.nasbackup.core.testing.FakeNas
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class NasRecycleBinTest {
    private val nas = FakeNas()

    private fun find(path: String) = nas.connect().use { NasRecycleBin(it).find(path) }

    @Test
    fun `finds the recycle bin of the shared folder`() {
        nas.dirs += "/home/#recycle"
        assertEquals(RecycleBin.FOUND, find("/home/Photos/2026/12/a.jpg"))
        assertEquals(RecycleBin.NOT_FOUND, find("/photo/2026/12/a.jpg"))
    }

    @Test
    fun `a file directly in a shared folder uses that folder`() {
        nas.dirs += "/photo/#recycle"
        assertEquals(RecycleBin.FOUND, find("/photo/a.jpg"))
    }

    @Test
    fun `a file in homes uses only the folder of its own user`() {
        nas.dirs += listOf("/homes/#recycle", "/homes/other/#recycle")
        assertEquals(RecycleBin.NOT_FOUND, find("/homes/user/Photos/a.jpg"))
        assertEquals(RecycleBin.NOT_FOUND, find("/homes/user/a.jpg"))
        nas.dirs += "/homes/user/#recycle"
        assertEquals(RecycleBin.FOUND, find("/homes/user/Photos/a.jpg"))
        assertEquals(RecycleBin.FOUND, find("/homes/user/a.jpg"))
    }

    @Test
    fun `a recycle folder in an ordinary subfolder is not the recycle bin`() {
        nas.dirs += listOf("/home/Photos/#recycle", "/home/Photos/2026/#recycle")
        assertEquals(RecycleBin.NOT_FOUND, find("/home/Photos/2026/a.jpg"))
    }

    @Test
    fun `a file with the name of the recycle bin is no recycle bin`() {
        nas.put("/home/#recycle", byteArrayOf(1))
        assertEquals(RecycleBin.NOT_FOUND, find("/home/Photos/a.jpg"))
    }

    @Test
    fun `an error or a refused access is unknown`() {
        nas.dirs += "/home/#recycle"
        nas.statErrors += "/home/#recycle"
        assertEquals(RecycleBin.UNKNOWN, find("/home/Photos/a.jpg"))
    }

    @Test
    fun `a path outside a shared folder is unknown`() {
        nas.dirs += listOf("/#recycle", "/home/#recycle")
        listOf("/a.jpg", "home/a.jpg", "/home/../photo/a.jpg", "").forEach { assertEquals(RecycleBin.UNKNOWN, find(it), it) }
    }

    @Test
    fun `the search changes nothing on the NAS`() {
        nas.put("/home/Photos/a.jpg", byteArrayOf(1))
        nas.put("/home/#recycle/b.jpg", byteArrayOf(2))
        val before = nas.files.keys.toSet() to nas.dirs.toSet()
        find("/home/Photos/a.jpg")
        find("/photo/a.jpg")
        assertEquals(before, nas.files.keys.toSet() to nas.dirs.toSet())
    }
}
