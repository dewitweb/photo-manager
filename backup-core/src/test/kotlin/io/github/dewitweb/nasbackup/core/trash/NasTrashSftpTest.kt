// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.trash

import io.github.dewitweb.nasbackup.core.remote.SftpRemoteFs
import io.github.dewitweb.nasbackup.core.testing.TestSftpServer
import io.github.dewitweb.nasbackup.core.trash.TrashResult.Done
import io.github.dewitweb.nasbackup.core.trash.TrashResult.Kept
import io.github.dewitweb.nasbackup.core.trash.TrashResult.Unknown
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

/** [NasTrash] on a real SFTP server. */
class NasTrashSftpTest {
    @TempDir
    lateinit var tmp: Path

    private lateinit var photos: Path
    private lateinit var server: TestSftpServer
    private val id = UUID.randomUUID().toString()
    private val bytes = byteArrayOf(1, 2, 3)

    @BeforeEach
    fun setUp() {
        photos = tmp.resolve("nas/photos").createDirectories()
        photos.resolve("a.jpg").writeBytes(bytes)
        server = TestSftpServer(tmp.resolve("nas"), tmp)
    }

    @AfterEach
    fun tearDown() = server.close()

    private fun <T> trash(block: (NasTrash) -> T): T =
        SftpRemoteFs.connect(server.config()).use { block(NasTrash(it, listOf("/photos"))) }

    private fun move() = trash { (it.move("/photos/a.jpg", id) {} as Done).value.record }

    @Test
    fun `move, restore, move again and remove for good`() = trash { trash ->
        val first = (trash.move("/photos/a.jpg", id) {} as Done).value
        assertNotNull(first.folderTime)
        assertFalse(photos.resolve("a.jpg").exists())
        assertEquals(Done("/photos/a.jpg"), trash.restore(first.record) {})
        assertTrue(trash.removeFolder(first.record))
        assertArrayEquals(bytes, photos.resolve("a.jpg").readBytes())

        val second = (trash.move("/photos/a.jpg", id) {} as Done).value.record
        val record = second.copy(sha256 = (trash.hash(second) as Done).value)
        val proof = (trash.verify(record) as Done).value
        assertEquals(Done(Unit), trash.remove(proof, record) {})
        assertEquals(RemoveCheck.REMOVED, trash.checkRemove(record))
        assertTrue(trash.removeFolder(record))
        assertNotNull(trash.readClock("/photos"))
        assertEquals(emptyList<String>(), photos.resolve(TrashPaths.DIR).toFile().list()!!.toList())
    }

    @Test
    fun `regression - a move that the NAS answers with FAILURE is reported as not moved`() {
        server.moveStatus = 4
        val result = trash { it.move("/photos/a.jpg", id) {} }
        assertEquals(KeptReason.REFUSED, (result as Kept).reason)
        assertArrayEquals(bytes, photos.resolve("a.jpg").readBytes())
        assertFalse(photos.resolve("${TrashPaths.DIR}/$id").exists())
    }

    @Test
    fun `a lost connection during the move is unknown until a later look`() {
        for ((drop, expected) in mapOf(TestSftpServer.Drop.BEFORE to MoveCheck.NOT_MOVED, TestSftpServer.Drop.AFTER to MoveCheck.MOVED)) {
            lateinit var record: TrashRecord
            val newId = UUID.randomUUID().toString()
            val result = trash {
                it.move("/photos/a.jpg", newId) { stored ->
                    record = stored
                    server.dropOnChange = drop
                }
            }
            server.dropOnChange = null
            assertEquals(MoveCheck.WAIT, (result as Unknown).seen)
            assertEquals(expected, trash { it.checkMove(record) })
        }
    }

    @Test
    fun `a restore next to a new file with the old name`() {
        val record = move()
        photos.resolve("a.jpg").writeBytes(byteArrayOf(9))
        assertEquals(Done("/photos/a (1).jpg"), trash { it.restore(record) {} })
        assertArrayEquals(byteArrayOf(9), photos.resolve("a.jpg").readBytes())
        assertArrayEquals(bytes, photos.resolve("a (1).jpg").readBytes())
    }
}
