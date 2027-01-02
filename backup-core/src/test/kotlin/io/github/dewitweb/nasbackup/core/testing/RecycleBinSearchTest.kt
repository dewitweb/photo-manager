// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.testing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class RecycleBinSearchTest {
    private val nas = FakeNas().apply { put("/share/test/old/abc.bin", byteArrayOf(1)) }

    private fun search(maxFolders: Int = 1_000, maxDepth: Int = 12) =
        RecycleBinSearch(nas.connect(), "/share/test", maxFolders = maxFolders, maxDepth = maxDepth).search(listOf("/share/test/old/abc.bin"))

    private fun result(bins: Int, found: Boolean, usual: Boolean, complete: Boolean) =
        RecycleBinSearch.Result(bins, found, usual, complete)

    @Test
    fun `no recycle bin, or one without the name`() {
        assertEquals(result(0, found = false, usual = false, complete = true), search())
        nas.put("/share/#recycle/other.bin", byteArrayOf(1))
        nas.put("/share/test/.recycle/x/other.bin", byteArrayOf(1))
        assertEquals(result(2, found = false, usual = false, complete = true), search())
    }

    @Test
    fun `finds the name with the old folder path and anywhere else`() {
        nas.put("/share/#recycle/user/x/abc (1).bin", byteArrayOf(1))
        assertEquals(result(1, found = true, usual = false, complete = true), search())
        nas.put("/share/#recycle/test/old/abc.bin", byteArrayOf(1))
        assertEquals(result(1, found = true, usual = true, complete = true), search())
    }

    @Test
    fun `a limit or a link is never a complete search`() {
        nas.put("/share/#recycle/a/b/c/abc.bin", byteArrayOf(1))
        assertEquals(result(1, found = false, usual = false, complete = false), search(maxFolders = 2))
        assertEquals(result(1, found = false, usual = false, complete = false), search(maxDepth = 2))
        nas.links["/.recycle"] = "/share"
        assertEquals(result(2, found = true, usual = false, complete = false), search())
    }
}
