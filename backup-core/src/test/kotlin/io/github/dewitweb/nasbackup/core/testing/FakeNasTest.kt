// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.testing

import io.github.dewitweb.nasbackup.core.remote.ChangeRefusedException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
import io.github.dewitweb.nasbackup.core.remote.RemoveRefusedException
import io.github.dewitweb.nasbackup.core.testing.FakeNas.Change
import io.github.dewitweb.nasbackup.core.testing.FakeNas.Fault
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant

/** The fake must answer like the real server in SftpRemoteFsTest. */
class FakeNasTest {
    private val nas = FakeNas()
    private val fs = nas.connect()

    private fun failure(block: () -> Unit) = assertThrows<RemoteFsException> { block() }

    @Test
    fun `links are not followed by lstat, and are followed by the other reads`() {
        nas.put("/p/a.jpg", byteArrayOf(1, 2))
        nas.links["/link"] = "/p"
        nas.links["/p/broken"] = "/none"
        assertEquals(RemoteNodeType.SYMLINK, fs.lstat("/link")!!.type)
        assertEquals(RemoteNodeType.SYMLINK, fs.lstat("/link/broken")!!.type)
        assertEquals(RemoteNodeType.FILE, fs.lstat("/link/a.jpg")!!.type)
        assertEquals(RemoteNodeType.DIRECTORY, fs.lstat("/p")!!.type)
        assertNull(fs.lstat("/none"))
        assertTrue(fs.stat("/link")!!.isDirectory)
        assertNull(fs.stat("/p/broken"))
        assertEquals(setOf("/link/a.jpg", "/link/broken"), fs.list("/link").map { it.path }.toSet())
        assertArrayEquals(byteArrayOf(1, 2), fs.openRead("/link/a.jpg").use { it.readBytes() })
    }

    @Test
    fun `a move keeps the time of the file and changes the time of the folders`() {
        nas.now = Instant.ofEpochSecond(100)
        nas.put("/p/a.jpg", byteArrayOf(1))
        fs.makeDir("/t")
        nas.now = Instant.ofEpochSecond(200)
        fs.moveFile("/p/a.jpg", "/t/a.jpg")
        assertEquals(Instant.ofEpochSecond(100), fs.lstat("/t/a.jpg")!!.modifiedAt)
        assertEquals(Instant.ofEpochSecond(200), fs.lstat("/t")!!.modifiedAt)
        assertEquals(setOf("/t/a.jpg"), nas.files.keys)
    }

    @Test
    fun `a move never overwrites and needs a source and a folder`() {
        nas.put("/p/a.jpg", byteArrayOf(1))
        nas.put("/p/b.jpg", byteArrayOf(2))
        nas.links["/p/broken"] = "/none"
        for (target in listOf("/p/b.jpg", "/p", "/p/broken")) assertTrue(failure { fs.moveFile("/p/a.jpg", target) } is ChangeRefusedException)
        assertFalse(failure { fs.moveFile("/p/none.jpg", "/p/c.jpg") } is ChangeRefusedException)
        assertFalse(failure { fs.moveFile("/p/a.jpg", "/none/a.jpg") } is ChangeRefusedException)
        assertEquals(setOf("/p/a.jpg", "/p/b.jpg"), nas.files.keys)
        assertArrayEquals(byteArrayOf(2), nas.files["/p/b.jpg"])
    }

    @Test
    fun `folders are made one at a time and removed only when empty`() {
        nas.put("/p/a.jpg", byteArrayOf(1))
        nas.links["/link"] = "/p"
        for (path in listOf("/p", "/p/a.jpg", "/none/sub", "/link")) failure { fs.makeDir(path) }
        for (path in listOf("/p", "/p/a.jpg", "/none", "/link")) failure { fs.removeEmptyDir(path) }
        fs.makeDir("/p/new")
        fs.removeEmptyDir("/p/new")
        assertEquals(setOf("/", "/p"), nas.dirs)
        assertEquals(setOf("/p/a.jpg"), nas.files.keys)
    }

    @Test
    fun `a fault hits one change, before or after the NAS made it`() {
        val changes = mapOf<Change, (RemoteFs) -> Unit>(
            Change.MOVE_FILE to { it.moveFile("/p/a.jpg", "/p/b.jpg") },
            Change.MAKE_DIR to { it.makeDir("/p/new") },
            Change.REMOVE_EMPTY_DIR to { it.removeEmptyDir("/p/empty") },
            Change.REMOVE_FILE to { it.removeFile("/p/a.jpg") },
        )
        for ((change, request) in changes) for (fault in Fault.entries) {
            val nas = FakeNas().apply {
                put("/p/a.jpg", byteArrayOf(1))
                dirs += "/p/empty"
            }
            val before = nas.files.keys + nas.dirs
            val connection = nas.connect()
            nas.faults[change] = fault
            val error = failure { request(connection) }
            assertEquals(fault == Fault.REFUSED, error is ChangeRefusedException || error is RemoveRefusedException)
            assertEquals(fault == Fault.LOST_AFTER, nas.files.keys + nas.dirs != before, "$change $fault")
            if (fault == Fault.REFUSED) request(connection) else failure { connection.lstat("/p") }
        }
    }
}
