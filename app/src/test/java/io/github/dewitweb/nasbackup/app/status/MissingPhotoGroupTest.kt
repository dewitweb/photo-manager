// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class MissingPhotoGroupTest {

    private fun row(
        key: String,
        status: BackupStatus = BackupStatus.PHONE_GONE,
        source: String = MediaStoreScanner.SOURCE,
        remotePath: String? = "/nas/$key.jpg",
    ) = BackupFileEntity(
        key = key, source = source, uri = "content://media/$key", name = "$key.jpg", relativePath = "DCIM",
        size = 1L, modifiedAt = 1L, capturedAt = 1L, status = status, remotePath = remotePath,
    )

    private fun group(vararg keys: String): MissingPhotoGroup =
        requireNotNull(MissingPhotoGroup.of(MissingPhotoGroupKind.PHONE_GONE, keys.map { row(it) }))

    @Test
    fun `snapshot ignores later rows and navigation stays bounded`() {
        val rows = mutableListOf(row("a"), row("b"), row("c"))
        val snapshot = requireNotNull(MissingPhotoGroup.of(MissingPhotoGroupKind.PHONE_GONE, rows))
        rows.add(row("d"))

        val last = snapshot.select("c")
        assertEquals(3, last.total)
        assertSame(last, last.moveNext())
        assertEquals("c", last.current.key)
        assertSame(snapshot, snapshot.movePrevious())
        assertEquals("a", snapshot.current.key)
    }

    @Test
    fun `select ignores keys outside the group`() {
        val snapshot = group("a", "b")

        assertSame(snapshot, snapshot.select("zz"))
        assertEquals("b", snapshot.moveNext().current.key)
    }

    @Test
    fun `only rows of the requested kind form the group`() {
        val rows = listOf(row("a"), row("n", status = BackupStatus.NAS_GONE), row("f", source = "other"))

        assertEquals(1, MissingPhotoGroup.of(MissingPhotoGroupKind.PHONE_GONE, rows)!!.total)
        assertNull(MissingPhotoGroup.of(MissingPhotoGroupKind.PHONE_GONE, listOf(row("n", BackupStatus.NAS_GONE))))
    }

    @Test
    fun `confirming other rows keeps the current item`() {
        val snapshot = group("a", "b", "c").select("c")

        val after = requireNotNull(snapshot.confirmResolved(setOf("a", "zz")))
        assertEquals("c", after.current.key)
        assertEquals(2, after.total)
        assertEquals(2, after.position)
        assertEquals(after.total, requireNotNull(after.confirmResolved(setOf("a", "zz"))).total)
    }

    @Test
    fun `confirming the current item moves to the next remaining item, else the previous`() {
        val snapshot = group("a", "b", "c").select("b")

        val next = requireNotNull(snapshot.confirmResolved(setOf("b")))
        assertEquals("c", next.current.key)
        val previous = requireNotNull(next.confirmResolved(setOf("c")))
        assertEquals("a", previous.current.key)
    }

    @Test
    fun `group becomes null after the last confirmed item`() {
        val snapshot = group("a", "b")

        assertNull(snapshot.confirmResolved(setOf("a", "b")))
    }
}
