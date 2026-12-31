// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.backup

import io.github.dewitweb.nasbackup.core.remote.ReadOnlyRemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.remote.RemoteNode
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
import io.github.dewitweb.nasbackup.core.remote.SftpRemoteFs
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import io.github.dewitweb.nasbackup.core.testing.TestSftpServer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.random.Random

/** A backup on the NAS as the source of an upload to another folder there. */
class RemoteLocalFileTest {
    private val nas = FakeNas()
    private val data = Random(1).nextBytes(300_000)
    private val source = "/photo/2026/12/IMG_1.jpg"
    private val dir = "/photos/2026/20261231"
    private val target = "$dir/IMG_1.jpg"
    private val part = "$dir/.nas-backup-phone-a.part"
    private val engine = UploadEngine()
    private val plan = TargetPlan(
        target, ConflictPolicy.KEEP_BOTH, dedupeByContent = false, expectedSha256 = Sha256.of(data), partId = "phone-a", recoverReplace = false,
    )

    /** A connection that only reads and is lost once [dropAfter] bytes were read over it. */
    private inner class Source(private val dropAfter: Long = Long.MAX_VALUE) {
        private val base = nas.connect()
        var bytesRead = 0L
        val fs: RemoteFs = object : RemoteFs by ReadOnlyRemoteFs(base) {
            override fun lstat(path: String) = base.stat(path)?.let {
                RemoteNode(if (it.isDirectory) RemoteNodeType.DIRECTORY else RemoteNodeType.FILE, it.size, it.modifiedAt)
            }

            override fun openRead(path: String, offset: Long): InputStream = object : FilterInputStream(base.openRead(path, offset)) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (bytesRead >= dropAfter) {
                        base.close()
                        throw RemoteFsException("connection reset")
                    }
                    return super.read(b, off, len).also { if (it > 0) bytesRead += it }
                }
            }
        }
    }

    private fun file(source: Source = Source(), size: Long = data.size.toLong()) = RemoteLocalFile(source.fs, this.source, size, Instant.EPOCH)

    private fun upload(file: LocalFile) = nas.connect().use { engine.upload(it, file, plan) }

    @Test
    fun `a backup is copied over a second connection and stays as it is`() {
        nas.put(source, data)
        val result = upload(file()) as UploadResult.Uploaded
        assertEquals(target to data.size.toLong(), result.remotePath to result.bytesSent)
        assertArrayEquals(data, nas.files[target])
        assertEquals(setOf(source, target), nas.files.keys)
    }

    @Test
    fun `a source lost at any point is told apart, and the next attempt goes on from the part`() {
        // While the content is checked, at its end, and at several points of the copy.
        for (offset in listOf(0L, 1L, 150_000L, 300_000L, 300_001L, 400_000L, 599_999L)) {
            nas.files.clear()
            nas.dirs.retainAll(setOf("/"))
            nas.put(source, data)

            assertThrows<SourceLostException>("$offset") { upload(file(Source(offset))) }

            assertFalse(target in nas.files, "$offset")
            if (offset < data.size) assertTrue(nas.dirs.none { it.startsWith("/photos") }, "no folder before the content is checked")
            val onNas = nas.files[part]?.size ?: 0
            val again = Source()
            val result = upload(file(again)) as UploadResult.Uploaded
            assertEquals(onNas.toLong(), result.resumedFrom, "$offset")
            assertArrayEquals(data, nas.files[target])
            assertEquals(setOf(source, target), nas.files.keys)
            // The check reads all once; the resumed copy opens the file at the part and does not read what is there again.
            assertTrue(again.bytesRead <= 2 * data.size - onNas + minOf(onNas, 65_536), "$offset: ${again.bytesRead}")
        }
    }

    @Test
    fun `another or missing source leaves no folder and no file`() {
        nas.put(source, Random(2).nextBytes(data.size))
        assertThrows<UnexpectedContentException> { upload(file()) }
        nas.put(source, data.copyOf(1000))
        assertThrows<UnexpectedContentException>("another size is not read") { upload(file()) }
        nas.files.remove(source)
        val missing = assertThrows<LocalFileException> { upload(file()) }
        assertTrue(missing.cause is FileNotFoundException)
        assertTrue(nas.files.isEmpty())
        assertTrue(nas.dirs.none { it.startsWith("/photos") })
    }

    @Test
    fun `a source that changes after its check is never published`() {
        nas.put(source, data)
        val changing = object : LocalFile by file() {
            var opens = 0
            override fun open(): InputStream {
                if (opens++ == 1) nas.put(source, Random(2).nextBytes(data.size))
                return file().open()
            }
        }
        assertThrows<VerificationFailedException> { upload(changing) }
        assertEquals(setOf(source), nas.files.keys)
    }

    @Test
    fun `a file that cannot be read over a good connection is no lost connection, and a lost target is no source error`() {
        nas.put(source, data)
        val refused = object : RemoteFs by Source().fs {
            override fun openRead(path: String, offset: Long) = throw RemoteFsException("permission denied")
        }
        val error = assertThrows<LocalFileException> { upload(RemoteLocalFile(refused, source, data.size.toLong(), Instant.EPOCH)) }
        assertFalse(error is SourceLostException)

        nas.dropAfterBytes = nas.bytesWritten + 100_000
        assertThrows<RemoteFsException> { upload(file()) }
        assertEquals(100_000L, (upload(file()) as UploadResult.Uploaded).resumedFrom)
    }

    @Test
    fun `a read only connection passes on no change`() {
        nas.put(source, data)
        val fs = ReadOnlyRemoteFs(nas.connect())
        val changes = listOf<(RemoteFs) -> Unit>(
            { it.mkdirs("/x") }, { it.openWrite(source) }, { it.rename(source, "/x") }, { it.delete(source) }, { it.removeFile(source) },
            { it.setModifiedAt(source, Instant.now()) },
        )
        changes.forEach { change -> assertThrows<UnsupportedOperationException> { change(fs) } }
        assertEquals(setOf(source), nas.files.keys)
        assertArrayEquals(data, nas.files[source])
        assertTrue(nas.modifiedTimes.isEmpty() && "/x" !in nas.dirs)
        fs.close()
        assertEquals(data.size.toLong(), fs.stat(source)!!.size)
    }

    @Test
    fun `copies over real SFTP, resumes after the source was lost and follows no link`(@TempDir tmp: Path) {
        val root = tmp.resolve("nas").createDirectories()
        val backup = root.resolve("photo/2026/12").createDirectories().resolve("IMG_1.jpg").apply { writeBytes(data) }
        root.resolve("photos").createDirectories()
        TestSftpServer(root, tmp).use { server ->
            fun connect() = SftpRemoteFs.connect(server.config())
            val lost = connect()
            assertThrows<SourceLostException> {
                connect().use { to ->
                    engine.upload(to, RemoteLocalFile(lost, source, data.size.toLong(), Instant.EPOCH), plan) { sent, _ -> if (sent > 100_000) lost.close() }
                }
            }
            val sent = Files.size(root.resolve(part.drop(1)))
            assertTrue(sent > 0)
            val result = connect().use { from ->
                connect().use { to -> engine.upload(to, RemoteLocalFile(from, source, data.size.toLong(), Instant.EPOCH), plan) }
            } as UploadResult.Uploaded
            assertEquals(sent, result.resumedFrom)
            assertArrayEquals(data, root.resolve(target.drop(1)).readBytes())
            assertArrayEquals(data, backup.readBytes())
            assertEquals(1, Files.list(root.resolve(dir.drop(1))).use { it.count() })

            root.resolve("photo/link.jpg").createSymbolicLinkPointingTo(backup)
            connect().use { from ->
                val link = RemoteLocalFile(from, "/photo/link.jpg", data.size.toLong(), Instant.EPOCH)
                val error = assertThrows<LocalFileException> { link.open() }
                assertFalse(error is SourceLostException || error is UnexpectedContentException)
            }
        }
    }
}
