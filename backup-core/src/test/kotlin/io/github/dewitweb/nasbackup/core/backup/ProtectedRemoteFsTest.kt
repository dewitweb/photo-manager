// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.backup

import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import io.github.dewitweb.nasbackup.core.testing.TestFile
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant

class ProtectedRemoteFsTest {
    private val nas = FakeNas()
    private val original = "/photo/original.jpg"
    private val bytes = byteArrayOf(1, 2, 3)

    private fun guarded(): RemoteFs {
        return ProtectedRemoteFs(nas.connect()) { path, descendants ->
            ProtectedRemoteFs.atOrUnder(path, original) ||
                descendants && ProtectedRemoteFs.atOrUnder(original, path)
        }
    }

    @Test
    fun `original cannot move but managed sibling can`() {
        nas.put(original, bytes)
        nas.put("/photo/managed.jpg", byteArrayOf(4))
        guarded().use { remote ->
            assertThrows<ProtectedOriginalException> { Relocator().move(remote, original, "/photo/new/original.jpg") }
            assertEquals("/photo/new/managed.jpg", Relocator().move(remote, "/photo/managed.jpg", "/photo/new/managed.jpg"))
            assertThrows<ProtectedOriginalException> { remote.delete("/photo") }
        }
        assertArrayEquals(bytes, nas.files[original])
        assertNotNull(nas.files["/photo/new/managed.jpg"])
    }

    @Test
    fun `overlapping replace fails without touching the original`() {
        nas.put(original, bytes)
        val file = TestFile("original.jpg", byteArrayOf(8, 9), capturedAt = Instant.EPOCH)
        val plan = TargetPlan(original, ConflictPolicy.REPLACE, false, OwnCopy(original, Sha256.of(bytes)) { true })
        guarded().use { remote ->
            assertThrows<ProtectedOriginalException> { UploadEngine().upload(remote, file, plan) }
        }
        assertArrayEquals(bytes, nas.files[original])
    }

    @Test
    fun `keep both chooses a different path and preserves the original`() {
        nas.put(original, bytes)
        val file = TestFile("original.jpg", byteArrayOf(8, 9), capturedAt = Instant.EPOCH)
        val plan = TargetPlan(original, ConflictPolicy.KEEP_BOTH, false)
        guarded().use { remote ->
            assertEquals("/photo/original (1).jpg", UploadEngine().upload(remote, file, plan).remotePath)
        }
        assertArrayEquals(bytes, nas.files[original])
    }

    @Test
    fun `segment boundaries do not block a similarly named sibling`() {
        nas.put(original, bytes)
        nas.put("/photo/original.jpg2", byteArrayOf(7))
        guarded().use { remote -> remote.delete("/photo/original.jpg2") }
        assertArrayEquals(bytes, nas.files[original])
    }

    @Test
    fun `move, new folder and folder remove never touch a protected path`() {
        nas.put(original, bytes)
        nas.put("/photo/managed.jpg", byteArrayOf(4))
        nas.dirs += "/photo/empty"
        nas.links["/alias"] = "/photo"
        val before = nas.files.keys.toSet() to nas.dirs.toSet()
        guarded().use { remote ->
            assertThrows<ProtectedOriginalException> { remote.moveFile(original, "/photo/b.jpg") }
            assertThrows<ProtectedOriginalException> { remote.moveFile("/photo/managed.jpg", original) }
            assertThrows<ProtectedOriginalException> { remote.moveFile("/photo", "/moved") }
            assertThrows<ProtectedOriginalException> { remote.moveFile("/alias/managed.jpg", "/photo/b.jpg") }
            assertThrows<ProtectedOriginalException> { remote.moveFile("/photo/managed.jpg", "/alias/b.jpg") }
            assertThrows<ProtectedOriginalException> { remote.moveFile("/photo/../photo/managed.jpg", "/photo/b.jpg") }
            assertThrows<ProtectedOriginalException> { remote.makeDir("$original/sub") }
            assertThrows<ProtectedOriginalException> { remote.makeDir("/alias/new") }
            assertThrows<ProtectedOriginalException> { remote.removeEmptyDir("/photo") }
            assertThrows<ProtectedOriginalException> { remote.removeEmptyDir("/alias/empty") }
            assertEquals(before, nas.files.keys.toSet() to nas.dirs.toSet())

            remote.makeDir("/photo/new")
            remote.moveFile("/photo/managed.jpg", "/photo/new/managed.jpg")
            remote.removeEmptyDir("/photo/empty")
        }
        assertEquals(setOf(original, "/photo/new/managed.jpg"), nas.files.keys)
        assertEquals(setOf("/", "/photo", "/photo/new"), nas.dirs)
    }
}
