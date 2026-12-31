// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.backup

import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteNode
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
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
        val connection = nas.connect()
        val noFollow = object : RemoteFs by connection {
            override fun lstat(path: String): RemoteNode? = connection.stat(path)?.let {
                RemoteNode(if (it.isDirectory) RemoteNodeType.DIRECTORY else RemoteNodeType.FILE, it.size, it.modifiedAt)
            }
        }
        return ProtectedRemoteFs(noFollow) { path, descendants ->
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
    fun `a file time is only set inside the allowed folder and not through a link`() {
        val time = Instant.parse("2026-12-31T22:00:00Z")
        nas.put("/photos/a.jpg", bytes)
        nas.put("/photos/link/b.jpg", bytes)
        nas.put(original, bytes)
        val connection = nas.connect()
        val linked = object : RemoteFs by connection {
            override fun lstat(path: String): RemoteNode? = connection.stat(path)?.let {
                val type = if (it.isDirectory) RemoteNodeType.DIRECTORY else RemoteNodeType.FILE
                RemoteNode(if (path == "/photos/link") RemoteNodeType.SYMLINK else type, it.size, it.modifiedAt)
            }
        }
        ProtectedRemoteFs(linked) { path, _ -> !ProtectedRemoteFs.atOrUnder(path, "/photos") }.use { remote ->
            for (refused in listOf(original, "/photos/../photo/original.jpg", "/photos/link/b.jpg", "/photos/link")) {
                assertThrows<ProtectedOriginalException>(refused) { remote.setModifiedAt(refused, time) }
            }
            remote.setModifiedAt("/photos/a.jpg", time)
        }
        assertEquals(mapOf("/photos/a.jpg" to time), nas.modifiedTimes)
    }

    @Test
    fun `a file time is not set on a protected original or a folder above it`() {
        nas.put(original, bytes)
        guarded().use { remote ->
            assertThrows<ProtectedOriginalException> { remote.setModifiedAt(original, Instant.EPOCH) }
            assertThrows<ProtectedOriginalException> { remote.setModifiedAt("/photo", Instant.EPOCH) }
        }
    }

    @Test
    fun `an obstacle is a link anywhere in the path or a file above its end, and missing folders are none`() {
        nas.put("/photos/a.jpg", bytes)
        nas.put("/photos/link/b.jpg", bytes)
        val connection = nas.connect()
        val linked = object : RemoteFs by connection {
            override fun lstat(path: String): RemoteNode? = connection.stat(path)?.let {
                val type = if (it.isDirectory) RemoteNodeType.DIRECTORY else RemoteNodeType.FILE
                RemoteNode(if (path == "/photos/link") RemoteNodeType.SYMLINK else type, it.size, it.modifiedAt)
            }
        }
        assertEquals(RemoteNodeType.SYMLINK, ProtectedRemoteFs.obstacle(linked, "/photos/link"))
        assertEquals(RemoteNodeType.SYMLINK, ProtectedRemoteFs.obstacle(linked, "/photos/link/2026"))
        assertEquals(RemoteNodeType.FILE, ProtectedRemoteFs.obstacle(linked, "/photos/a.jpg/2026"))
        for (plain in listOf("/photos", "/photos/a.jpg", "/photos/2026/12", "/other")) {
            assertEquals(null, ProtectedRemoteFs.obstacle(linked, plain), plain)
        }
    }
}
