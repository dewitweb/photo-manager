// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.media

import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.remote.RemoveRefusedException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NasDeleterTest {
    private val nas = FakeNas()

    @Test
    fun `deletes the file and its Synology thumbnails, nothing else`() {
        nas.put("/p/2026/12/a.jpg", byteArrayOf(1))
        nas.put("/p/2026/12/@eaDir/a.jpg/SYNOPHOTO_THUMB_M.jpg", byteArrayOf(2))
        nas.put("/p/2026/12/b.jpg", byteArrayOf(3))
        nas.put("/p/2026/12/@eaDir/b.jpg/SYNOPHOTO_THUMB_M.jpg", byteArrayOf(4))

        assertTrue(nas.connect().use { NasDeleter().delete(it, "/p/2026/12/a.jpg") })

        assertEquals(setOf("/p/2026/12/b.jpg", "/p/2026/12/@eaDir/b.jpg/SYNOPHOTO_THUMB_M.jpg"), nas.files.keys)
        assertFalse("/p/2026/12/@eaDir/a.jpg" in nas.dirs)
        assertTrue("/p/2026/12" in nas.dirs)
    }

    @Test
    fun `a file that is already gone is reported`() {
        assertFalse(nas.connect().use { NasDeleter().delete(it, "/p/gone.jpg") })
    }

    @Test
    fun `regression - refuses to delete a folder`() {
        nas.put("/p/2026/12/a.jpg", byteArrayOf(1))
        assertThrows(IllegalArgumentException::class.java) { nas.connect().use { NasDeleter().delete(it, "/p/2026/12") } }
        assertTrue("/p/2026/12/a.jpg" in nas.files)
    }

    @Test
    fun `regression - a thumbnail folder that cannot be deleted does not fail the delete`() {
        nas.put("/p/2026/12/a.jpg", byteArrayOf(1))
        nas.put("/p/2026/12/@eaDir/a.jpg/SYNOPHOTO_THUMB_M.jpg", byteArrayOf(2))
        val deleted = nas.connect().use { base ->
            val noEaDirAccess = object : RemoteFs by base {
                override fun delete(path: String) = if ("@eaDir" in path) throw RemoteFsException("permission denied") else base.delete(path)
            }
            NasDeleter().delete(noEaDirAccess, "/p/2026/12/a.jpg")
        }
        assertTrue(deleted)
        assertFalse("/p/2026/12/a.jpg" in nas.files)
    }

    @Test
    fun `a failed remove has an unknown result, a failed check before it does not`() {
        nas.put("/p/a.jpg", byteArrayOf(1))
        val dropped = RemoteFsException("connection dropped")
        nas.connect().use { base ->
            val lostAnswer = object : RemoteFs by base {
                override fun removeFile(path: String) {
                    base.removeFile(path)
                    throw dropped
                }
            }
            val unknown = assertThrows(RemoveResultUnknown::class.java) { NasDeleter().delete(lostAnswer, "/p/a.jpg") }
            assertSame(dropped, unknown.cause)

            val offline = object : RemoteFs by base {
                override fun stat(path: String) = throw dropped
            }
            assertSame(dropped, assertThrows(RemoteFsException::class.java) { NasDeleter().delete(offline, "/p/a.jpg") })
        }
    }

    @Test
    fun `regression - a refused remove is told apart from an unknown one`() {
        nas.put("/p/a.jpg", byteArrayOf(1))
        nas.connect().use { base ->
            val refused = object : RemoteFs by base {
                override fun removeFile(path: String) = throw RemoveRefusedException("permission denied")
            }
            assertThrows(RemoveRefusedException::class.java) { NasDeleter().delete(refused, "/p/a.jpg") }
            assertThrows(RemoveRefusedException::class.java) { NasDeleter().deleteSoleCopy(refused, "/p/a.jpg") {} }
        }
    }

    @Test
    fun `regression - nothing is sent when the step before the remove fails, and a file already gone needs no step`() {
        nas.put("/p/a.jpg", byteArrayOf(1))
        val notRecorded = IllegalStateException("not recorded")
        nas.connect().use { remote ->
            assertSame(notRecorded, assertThrows(IllegalStateException::class.java) { NasDeleter().delete(remote, "/p/a.jpg") { throw notRecorded } })
            assertSame(
                notRecorded,
                assertThrows(IllegalStateException::class.java) { NasDeleter().deleteSoleCopy(remote, "/p/a.jpg", { throw notRecorded }) {} },
            )
            assertTrue("/p/a.jpg" in nas.files)
            assertFalse(NasDeleter().delete(remote, "/p/gone.jpg") { throw notRecorded })
        }
    }

    @Test
    fun `an unexpected error in the thumbnail cleanup does not hide that the file was removed`() {
        nas.put("/p/a.jpg", byteArrayOf(1))
        nas.put("/p/@eaDir/a.jpg/SYNOPHOTO_THUMB_M.jpg", byteArrayOf(2))
        val deleted = nas.connect().use { base ->
            val badList = object : RemoteFs by base {
                override fun list(path: String) = throw IllegalStateException("bad answer")
            }
            NasDeleter().delete(badList, "/p/a.jpg")
        }
        assertTrue(deleted)
    }

    @Test
    fun `the delete of a last copy is true only on the NAS answer and reports a failed thumbnail cleanup`() {
        nas.put("/p/2026/12/a.jpg", byteArrayOf(1))
        nas.put("/p/2026/12/@eaDir/a.jpg/SYNOPHOTO_THUMB_M.jpg", byteArrayOf(2))
        val cleanupFailures = mutableListOf<Exception>()
        val deleted = nas.connect().use { base ->
            val noEaDirAccess = object : RemoteFs by base {
                override fun delete(path: String) = throw RemoteFsException("permission denied")
            }
            NasDeleter().deleteSoleCopy(noEaDirAccess, "/p/2026/12/a.jpg") { cleanupFailures += it }
        }
        assertTrue(deleted)
        assertFalse("/p/2026/12/a.jpg" in nas.files)
        assertEquals(1, cleanupFailures.size)
        assertTrue(cleanupFailures.single() is RemoteFsException)

        // Already gone or a folder: never taken as deleted.
        assertThrows(RemoveResultUnknown::class.java) {
            nas.connect().use { NasDeleter().deleteSoleCopy(it, "/p/2026/12/a.jpg") { cleanupFailures += it } }
        }
        assertThrows(RemoveResultUnknown::class.java) {
            nas.connect().use { NasDeleter().deleteSoleCopy(it, "/p/2026/12") { cleanupFailures += it } }
        }
        assertEquals(1, cleanupFailures.size)
    }
}
