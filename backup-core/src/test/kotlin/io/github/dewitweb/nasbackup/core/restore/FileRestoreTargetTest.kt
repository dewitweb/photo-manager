// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.restore

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

class FileRestoreTargetTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `data only appears at the destination after commit`() {
        val target = FileRestoreTarget(tmp.resolve("sub/a.jpg"))
        target.openWrite(0).use { it.write(byteArrayOf(1, 2, 3)) }
        assertFalse(target.destination.exists())
        assertEquals(3, target.partialSize())

        target.commit()

        assertArrayEquals(byteArrayOf(1, 2, 3), target.destination.readBytes())
        assertEquals(0, target.partialSize())
    }

    @Test
    fun `writing at offset appends and truncates anything beyond it`() {
        val target = FileRestoreTarget(tmp.resolve("a.jpg"))
        target.openWrite(0).use { it.write(byteArrayOf(1, 2, 3, 4)) }
        target.openWrite(2).use { it.write(byteArrayOf(9)) }
        assertArrayEquals(byteArrayOf(1, 2, 9), target.openRead().use { it.readBytes() })
    }

    @Test
    fun `regression - commit never overwrites an existing file`() {
        val dest = tmp.resolve("a.jpg").apply { writeBytes(byteArrayOf(7)) }
        val target = FileRestoreTarget(dest)
        target.openWrite(0).use { it.write(byteArrayOf(1)) }
        assertThrows<FileAlreadyExistsException> { target.commit() }
        assertArrayEquals(byteArrayOf(7), dest.readBytes())
    }

    @Test
    fun `discard removes pending data`() {
        val target = FileRestoreTarget(tmp.resolve("a.jpg"))
        target.openWrite(0).use { it.write(byteArrayOf(1)) }
        target.discard()
        assertEquals(0, target.partialSize())
        assertTrue(tmp.listDirectoryEntries().isEmpty())
    }
}
