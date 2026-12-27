// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.media

import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.YearMonth

class NasMonthWalkerTest {
    private val nas = FakeNas()

    init {
        nas.put("/p/Camera/2025/09/c.jpg", byteArrayOf(1))
        nas.put("/p/Camera/2026/12/a.jpg", byteArrayOf(1))
        nas.put("/p/WhatsApp/Video's/2026/12/w.mp4", byteArrayOf(1))
        nas.put("/p/2026/12/legacy.jpg", byteArrayOf(1))
        nas.put("/p/2026/01/january.jpg", byteArrayOf(1))
    }

    private fun walkAll(walker: NasMonthWalker = NasMonthWalker("/p")) = nas.connect().use { walker.next(it, minMedia = Int.MAX_VALUE) }

    private fun List<NasMonth>.summary() = map { group -> group.month to group.media.map { it.name }.sorted() }

    @Test
    fun `merges categories and the legacy year folders per month, newest month first`() {
        assertEquals(
            listOf(
                YearMonth.of(2026, 12) to listOf("a.jpg", "legacy.jpg", "w.mp4"),
                YearMonth.of(2026, 1) to listOf("january.jpg"),
                YearMonth.of(2025, 9) to listOf("c.jpg"),
            ),
            walkAll().summary(),
        )
    }

    @Test
    fun `media outside year and month folders comes last as one group`() {
        nas.put("/p/loose.jpg", byteArrayOf(1))
        nas.put("/p/Camera/in-category.jpg", byteArrayOf(1))
        nas.put("/p/Camera/2026/in-year.jpg", byteArrayOf(1))
        nas.put("/p/Camera/2026/13/bad-month.jpg", byteArrayOf(1))
        nas.put("/p/Camera/2026/12/sub/deeper.jpg", byteArrayOf(1))

        val groups = walkAll()

        assertEquals(null to listOf("bad-month.jpg", "deeper.jpg", "in-category.jpg", "in-year.jpg", "loose.jpg"), groups.summary().last())
        assertEquals(listOf("a.jpg", "legacy.jpg", "w.mp4"), groups.first().media.map { it.name }.sorted())
    }

    @Test
    fun `returns whole months in parts while scrolling`() {
        val walker = NasMonthWalker("/p")
        nas.connect().use { remote ->
            assertEquals(listOf(YearMonth.of(2026, 12)), walker.next(remote, minMedia = 2).map { it.month })
            assertFalse(walker.isDone)
            assertEquals(listOf(YearMonth.of(2026, 1), YearMonth.of(2025, 9)), walker.next(remote, minMedia = 2).map { it.month })
            assertEquals(emptyList<NasMonth>(), walker.next(remote))
            assertTrue(walker.isDone)
        }
    }

    @Test
    fun `regression - a connection failure in the middle of a month is retried without losing files`() {
        val walker = NasMonthWalker("/p")
        val remote = nas.connect()
        var down = false
        val flaky = object : RemoteFs by remote {
            override fun list(path: String): List<RemoteEntry> {
                if (path == "/p/WhatsApp/Video's/2026/12") down = true
                if (down) throw RemoteFsException("connection dropped")
                return remote.list(path)
            }

            override fun stat(path: String): RemoteEntry? = if (down) throw RemoteFsException("connection dropped") else remote.stat(path)
        }
        assertTrue(runCatching { walker.next(flaky) }.exceptionOrNull() is RemoteFsException)

        assertEquals(YearMonth.of(2026, 12) to listOf("a.jpg", "legacy.jpg", "w.mp4"), walkAll(walker).summary().first())
    }

    @Test
    fun `regression - a connection failure after some months returns those months and retries the rest`() {
        val walker = NasMonthWalker("/p")
        val remote = nas.connect()
        val first = walker.next(remote, minMedia = 3)
        assertEquals(listOf(YearMonth.of(2026, 12)), first.map { it.month })
        remote.close()
        assertTrue(runCatching { walker.next(remote) }.isFailure)
        assertEquals(listOf(YearMonth.of(2026, 1), YearMonth.of(2025, 9)), walkAll(walker).map { it.month })
    }

    @Test
    fun `regression - an unreadable folder is skipped instead of blocking the rest of the walk`() {
        nas.unreadable += "/p/Camera/2026/12"
        val walker = NasMonthWalker("/p")
        assertEquals(
            listOf(
                YearMonth.of(2026, 12) to listOf("legacy.jpg", "w.mp4"),
                YearMonth.of(2026, 1) to listOf("january.jpg"),
                YearMonth.of(2025, 9) to listOf("c.jpg"),
            ),
            walkAll(walker).summary(),
        )
        assertEquals(listOf("/p/Camera/2026/12"), walker.skipped)
        assertTrue(walker.isDone)
    }
}
