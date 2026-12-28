// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.indexing

import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteNode
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.util.concurrent.CancellationException

class NasIndexScanTest {
    private val time = Instant.ofEpochSecond(1)
    private val dir = RemoteNode(RemoteNodeType.DIRECTORY, 0, time)
    private val file = RemoteNode(RemoteNodeType.FILE, 3, time)
    private val binding = NasIndexBinding("pinned scope", "/photos", "/photos/album", 1)
    private val nodes = mutableMapOf("/" to dir, "/photos" to dir, "/photos/album" to dir, "/photos/album/a.jpg" to file)
    private var valid = true
    private var reads = 0
    private var closed = false
    private var onRead: () -> Unit = {}
    private var onList: () -> Unit = {}

    private val remote = object : RemoteFs {
        override fun lstat(path: String) = nodes[path]
        override fun stat(path: String): RemoteEntry? = error("stat must not be used")
        override fun list(path: String): List<RemoteEntry> {
            onList()
            return nodes.keys.filter { it.substringBeforeLast('/', "") == path }.map {
                RemoteEntry(it, it.substringAfterLast('/'), 0, false, time)
            }
        }
        override fun openRead(path: String, offset: Long): InputStream {
            reads++
            onRead()
            return object : ByteArrayInputStream("abc".toByteArray()) {
                override fun close() { closed = true; super.close() }
            }
        }
        override fun mkdirs(path: String): Unit = error("read only")
        override fun openWrite(path: String, offset: Long): OutputStream = error("read only")
        override fun rename(from: String, to: String): Unit = error("read only")
        override fun delete(path: String): Unit = error("read only")
        override fun close() = Unit
    }

    private fun scanner(check: () -> Unit = {}, progress: (Long, Long) -> Unit = { _, _ -> }) =
        NasIndexScan(remote, binding, { valid }, check, progress)

    @Test
    fun `lists arbitrary nested folders and hashes file bytes`() {
        nodes["/photos/album/nested"] = dir
        val folder = scanner().listFolder(binding.selectedRoot) as NasIndexResult.Done<NasIndexFolder>
        assertEquals(listOf("/photos/album/nested"), folder.value.folders)
        assertEquals(listOf("/photos/album/a.jpg"), folder.value.files)
        val hashed = scanner().hashFile("/photos/album/a.jpg") as NasIndexResult.Done<NasIndexFile>
        assertEquals(Sha256.of("abc".toByteArray()), hashed.value.sha256)
        assertTrue(closed)
    }

    @Test
    fun `hidden paths cannot be directly hashed or selected`() {
        nodes["/photos/album/.secret.jpg"] = file
        assertEquals(NasIndexProblem.INVALID_PATH, (scanner().hashFile("/photos/album/.secret.jpg") as NasIndexResult.Incomplete).problem)
        assertEquals(NasIndexProblem.INVALID_PATH, (scanner().listFolder("/photos/album/@eaDir") as NasIndexResult.Incomplete).problem)
        assertEquals(0, reads)
    }

    @Test
    fun `refuses escapes, links, unknown components and missing metadata`() {
        assertEquals(NasIndexProblem.INVALID_PATH, (scanner().listFolder("/photos/albums") as NasIndexResult.Incomplete).problem)
        assertEquals(NasIndexProblem.INVALID_PATH, (scanner().hashFile("/photos/album/../a.jpg") as NasIndexResult.Incomplete).problem)
        for (type in listOf(RemoteNodeType.SYMLINK, RemoteNodeType.UNKNOWN, RemoteNodeType.OTHER)) {
            nodes["/photos"] = dir.copy(type = type)
            assertEquals(NasIndexProblem.UNSUPPORTED, (scanner().hashFile("/photos/album/a.jpg") as NasIndexResult.Incomplete).problem)
        }
        nodes["/photos"] = dir
        nodes["/photos/album/a.jpg"] = file.copy(modifiedAt = null)
        assertEquals(NasIndexProblem.UNSUPPORTED, (scanner().hashFile("/photos/album/a.jpg") as NasIndexResult.Incomplete).problem)
        assertEquals(0, reads)
    }

    @Test
    fun `link in listing makes whole folder incomplete`() {
        nodes["/photos/album/link"] = dir.copy(type = RemoteNodeType.SYMLINK)
        assertEquals(NasIndexProblem.UNSUPPORTED, (scanner().listFolder(binding.selectedRoot) as NasIndexResult.Incomplete).problem)
    }

    @Test
    fun `changed parent or file discards hash`() {
        onRead = { nodes["/photos/album"] = dir.copy(modifiedAt = time.plusSeconds(1)) }
        assertEquals(NasIndexProblem.CHANGED, (scanner().hashFile("/photos/album/a.jpg") as NasIndexResult.Incomplete).problem)
        assertTrue(closed)
    }

    @Test
    fun `different content length or changed binding discards hash`() {
        nodes["/photos/album/a.jpg"] = file.copy(size = 4)
        assertEquals(NasIndexProblem.CHANGED, (scanner().hashFile("/photos/album/a.jpg") as NasIndexResult.Incomplete).problem)
        nodes["/photos/album/a.jpg"] = file.copy(size = 2)
        assertEquals(NasIndexProblem.CHANGED, (scanner().hashFile("/photos/album/a.jpg") as NasIndexResult.Incomplete).problem)
        nodes["/photos/album/a.jpg"] = file
        onRead = { valid = false }
        assertEquals(NasIndexProblem.BINDING_CHANGED, (scanner().hashFile("/photos/album/a.jpg") as NasIndexResult.Incomplete).problem)
        assertTrue(closed)
    }

    @Test
    fun `changed directory and revoked binding cannot publish a listing`() {
        onList = { nodes["/photos/album"] = dir.copy(modifiedAt = time.plusSeconds(1)) }
        assertEquals(NasIndexProblem.CHANGED, (scanner().listFolder(binding.selectedRoot) as NasIndexResult.Incomplete).problem)
        onList = { valid = false }
        assertEquals(NasIndexProblem.BINDING_CHANGED, (scanner().listFolder(binding.selectedRoot) as NasIndexResult.Incomplete).problem)
    }

    @Test
    fun `io errors and missing no-follow support are incomplete`() {
        onList = { throw IOException("permission denied") }
        assertEquals(NasIndexProblem.UNREADABLE, (scanner().listFolder(binding.selectedRoot) as NasIndexResult.Incomplete).problem)
        onList = { throw SecurityException("permission revoked") }
        assertEquals(NasIndexProblem.UNREADABLE, (scanner().listFolder(binding.selectedRoot) as NasIndexResult.Incomplete).problem)
        onList = { throw UnsupportedOperationException() }
        assertEquals(NasIndexProblem.UNSUPPORTED, (scanner().listFolder(binding.selectedRoot) as NasIndexResult.Incomplete).problem)
    }

    @Test
    fun `cancellation closes stream and does not publish hash`() {
        var cancelled = false
        val scan = scanner(check = { if (cancelled) throw CancellationException() }, progress = { _, _ -> cancelled = true })
        try {
            scan.hashFile("/photos/album/a.jpg")
            throw AssertionError("Cancellation not propagated")
        } catch (_: CancellationException) {
            assertTrue(closed)
        }
    }
}
