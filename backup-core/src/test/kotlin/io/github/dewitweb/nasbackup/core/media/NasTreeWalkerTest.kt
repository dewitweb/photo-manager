// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.media

import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NasTreeWalkerTest {
    private val nas = FakeNas()

    init {
        nas.put("/p/Camera/2025/09/c.jpg", byteArrayOf(1))
        nas.put("/p/Camera/2026/12/a.jpg", byteArrayOf(1))
        nas.put("/p/Camera/2026/12/b.jpg", byteArrayOf(1))
        nas.put("/p/WhatsApp/2026/01/w.jpg", byteArrayOf(1))
        nas.put("/p/loose.jpg", byteArrayOf(1))
    }

    @Test
    fun `walks all folders with media in gallery order`() {
        val walker = NasTreeWalker("/p")
        val folders = nas.connect().use { walker.next(it, minMedia = Int.MAX_VALUE) }
        assertEquals(listOf("/p", "/p/Camera/2026/12", "/p/Camera/2025/09", "/p/WhatsApp/2026/01"), folders.map { it.path })
        assertTrue(walker.isDone)
    }

    @Test
    fun `returns the tree in parts while scrolling`() {
        val walker = NasTreeWalker("/p")
        nas.connect().use { remote ->
            assertEquals(listOf("/p", "/p/Camera/2026/12"), walker.next(remote, minMedia = 2).map { it.path })
            assertFalse(walker.isDone)
            assertEquals(listOf("/p/Camera/2025/09", "/p/WhatsApp/2026/01"), walker.next(remote, minMedia = 2).map { it.path })
        }
    }

    @Test
    fun `regression - a failed listing is retried instead of skipping the folder`() {
        val walker = NasTreeWalker("/p")
        val broken = nas.connect().also { it.close() }
        assertTrue(runCatching { walker.next(broken) }.exceptionOrNull() is RemoteFsException)
        val folders = nas.connect().use { walker.next(it, minMedia = Int.MAX_VALUE) }
        assertEquals(4, folders.size)
    }

    @Test
    fun `regression - an unreadable folder is skipped instead of blocking the rest of the walk`() {
        nas.unreadable += "/p/Camera/2026"
        val walker = NasTreeWalker("/p")
        val folders = nas.connect().use { walker.next(it, minMedia = Int.MAX_VALUE) }
        assertEquals(listOf("/p", "/p/Camera/2025/09", "/p/WhatsApp/2026/01"), folders.map { it.path })
        assertEquals(listOf("/p/Camera/2026"), walker.skipped)
        assertTrue(walker.isDone)
    }
}
