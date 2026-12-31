// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.remote

import io.github.dewitweb.nasbackup.core.testing.TestSftpServer
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.SFTPClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.io.IOException
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.random.Random

class SftpRemoteFsTest {
    @TempDir
    lateinit var tmp: Path

    private lateinit var root: Path
    private lateinit var server: TestSftpServer
    private lateinit var fs: SftpRemoteFs

    @BeforeEach
    fun setUp() {
        root = tmp.resolve("nas").createDirectories()
        server = TestSftpServer(root, tmp)
        fs = SftpRemoteFs.connect(server.config())
    }

    @AfterEach
    fun tearDown() {
        fs.close()
        server.close()
    }

    private fun write(path: String, data: ByteArray, offset: Long = 0) =
        fs.openWrite(path, offset).use { it.write(data) }

    private fun read(path: String, offset: Long = 0) = fs.openRead(path, offset).use { it.readBytes() }

    // --- connection & host key ---

    @Test
    fun `unknown host key is reported with its fingerprint`() {
        val e = assertThrows<UnknownHostKeyException> { SftpRemoteFs.connect(server.config(fingerprint = null)) }
        assertEquals(server.fingerprint, e.fingerprint)
    }

    @Test
    fun `regression - mismatching host key is refused`() {
        val wrong = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        val e = assertThrows<HostKeyMismatchException> { SftpRemoteFs.connect(server.config(fingerprint = wrong)) }
        assertEquals(wrong, e.expected)
        assertEquals(server.fingerprint, e.actual)
    }

    @Test
    fun `wrong password gives authentication error`() {
        assertThrows<AuthenticationFailedException> { SftpRemoteFs.connect(server.config(password = "wrong")) }
    }

    @Test
    fun `unreachable server gives generic remote error`() {
        val config = server.config()
        server.stop()
        val e = assertThrows<RemoteFsException> { SftpRemoteFs.connect(config) }
        assertFalse(e is UnknownHostKeyException || e is HostKeyMismatchException)
    }

    // --- file operations ---

    @Test
    fun `stat returns null for missing path and entry for existing file`() {
        assertNull(fs.stat("/missing.jpg"))
        Files.write(root.resolve("a.jpg"), byteArrayOf(1, 2, 3))
        val entry = fs.stat("/a.jpg")
        assertNotNull(entry)
        entry!!
        assertEquals("a.jpg", entry.name)
        assertEquals(3, entry.size)
        assertFalse(entry.isDirectory)
        assertNotNull(entry.modifiedAt)
    }

    @Test
    fun `lstat identifies links without following them`() {
        val dir = root.resolve("photos").createDirectories()
        Files.write(dir.resolve("a.jpg"), byteArrayOf(1, 2, 3))
        Files.createSymbolicLink(root.resolve("link"), dir)
        Files.createSymbolicLink(root.resolve("broken"), root.resolve("missing"))

        assertEquals(RemoteNodeType.DIRECTORY, fs.lstat("/photos")!!.type)
        assertEquals(RemoteNodeType.FILE, fs.lstat("/photos/a.jpg")!!.type)
        assertEquals(3L, fs.lstat("/photos/a.jpg")!!.size)
        assertNotNull(fs.lstat("/photos/a.jpg")!!.modifiedAt)
        assertEquals(RemoteNodeType.SYMLINK, fs.lstat("/link")!!.type)
        assertEquals(RemoteNodeType.SYMLINK, fs.lstat("/broken")!!.type)
        assertNull(fs.lstat("/missing"))
    }

    @Test
    fun `list tells links from folders and files`() {
        val dir = root.resolve("photos").createDirectories()
        root.resolve("a.jpg").writeBytes(byteArrayOf(1))
        Files.createSymbolicLink(root.resolve("link"), dir)

        assertEquals(
            mapOf("photos" to (true to false), "a.jpg" to (false to false), "link" to (false to true)),
            fs.list("/").associate { it.name to (it.isDirectory to it.isLink) },
        )
    }

    @Test
    fun `mkdirs creates nested directories and is idempotent`() {
        fs.mkdirs("/photo/2026/03")
        fs.mkdirs("/photo/2026/03")
        assertTrue(fs.stat("/photo/2026/03")!!.isDirectory)
    }

    @Test
    fun `list returns children without dot entries`() {
        fs.mkdirs("/d/sub")
        write("/d/x.jpg", byteArrayOf(1))
        val names = fs.list("/d").map { it.name }.sorted()
        assertEquals(listOf("sub", "x.jpg"), names)
        assertTrue(fs.list("/d").first { it.name == "sub" }.isDirectory)
    }

    @Test
    fun `list translates SSHJ self suppression of an IO abort and leaves other errors alone`() {
        val field = SftpRemoteFs::class.java.getDeclaredField("sftp").apply { isAccessible = true }
        val connected = field.get(fs) as SFTPClient
        fun listing(error: Exception): SftpRemoteFs {
            val client = object : SFTPClient(connected.sftpEngine) {
                override fun ls(path: String): List<net.schmizz.sshj.sftp.RemoteResourceInfo> = throw error
            }
            return SftpRemoteFs(SSHClient(), client)
        }
        val abort = IOException("SSH connection aborted")
        val wrapper = IllegalArgumentException("Self-suppression not permitted", abort)
        val translated = assertThrows<RemoteFsException> { listing(wrapper).list("/") }
        assertSame(wrapper, translated.cause)
        assertSame(abort, translated.cause!!.cause)
        val unrelated = IllegalArgumentException("bad path", abort)
        assertSame(unrelated, assertThrows<IllegalArgumentException> { listing(unrelated).list("/") })
        val unrelatedCause = IllegalArgumentException("Self-suppression not permitted", IllegalStateException())
        assertSame(unrelatedCause, assertThrows<IllegalArgumentException> { listing(unrelatedCause).list("/") })
        val plainIo = IOException("connection lost")
        assertSame(plainIo, assertThrows<RemoteFsException> { listing(plainIo).list("/") }.cause)
    }

    @Test
    fun `regression - a single large write does not stall the channel`() {
        // One 3 MB write() call used to be sent as one SFTP packet and time out on window expansion.
        val data = Random(42).nextBytes(3 * 1024 * 1024 + 17)
        write("/big.mp4", data)
        assertArrayEquals(data, root.resolve("big.mp4").readBytes())
        assertArrayEquals(data, read("/big.mp4"))
    }

    @Test
    fun `regression - stream errors after a dropped connection are RemoteFsException`() {
        val out = fs.openWrite("/drop.mp4")
        server.stop()
        assertThrows<RemoteFsException> {
            out.use { it.write(ByteArray(256 * 1024)) }
        }
    }

    @Test
    fun `regression - writing at offset resumes a partial file`() {
        write("/v.mp4.part", "hello".toByteArray())
        write("/v.mp4.part", " world".toByteArray(), offset = 5)
        assertEquals("hello world", String(read("/v.mp4.part")))
    }

    @Test
    fun `writing at offset zero truncates existing content`() {
        root.resolve("t.jpg").writeBytes(ByteArray(100) { 7 })
        write("/t.jpg", byteArrayOf(1, 2))
        assertArrayEquals(byteArrayOf(1, 2), root.resolve("t.jpg").readBytes())
    }

    @Test
    fun `read at offset skips leading bytes`() {
        write("/r.txt", "hello world".toByteArray())
        assertEquals("world", String(read("/r.txt", offset = 6)))
    }

    @Test
    fun `rename moves file`() {
        write("/a.part", byteArrayOf(9))
        fs.rename("/a.part", "/a.jpg")
        assertNull(fs.stat("/a.part"))
        assertEquals(1, fs.stat("/a.jpg")!!.size)
    }

    @Test
    fun `regression - rename never overwrites an existing file`() {
        write("/a.part", byteArrayOf(1))
        write("/a.jpg", byteArrayOf(2, 2))
        assertThrows<RemoteFsException> { fs.rename("/a.part", "/a.jpg") }
        assertArrayEquals(byteArrayOf(2, 2), root.resolve("a.jpg").readBytes())
    }

    @Test
    fun `delete removes files and empty directories and ignores missing paths`() {
        write("/del.jpg", byteArrayOf(1))
        fs.mkdirs("/emptydir")
        fs.delete("/del.jpg")
        fs.delete("/emptydir")
        fs.delete("/does-not-exist")
        assertFalse(root.resolve("del.jpg").exists())
        assertFalse(root.resolve("emptydir").exists())
    }

    @Test
    fun `regression - only no permission and not supported prove that a remove was refused`() {
        write("/a.jpg", byteArrayOf(1))
        // 2 no such file, 3 permission denied, 4 failure, 5 bad message, 6 no connection, 7 connection lost, 8 not supported, 99 unknown.
        val refused = listOf(2, 3, 4, 5, 6, 7, 8, 99).filter { status ->
            server.removeStatus = status
            assertThrows<RemoteFsException> { fs.removeFile("/a.jpg") } is RemoveRefusedException
        }
        assertEquals(listOf(3, 8), refused)
        server.removeStatus = null
        fs.removeFile("/a.jpg")
        assertFalse(root.resolve("a.jpg").exists())
        // Really gone now, so not refused.
        assertFalse(assertThrows<RemoteFsException> { fs.removeFile("/a.jpg") } is RemoveRefusedException)
    }

    @Test
    fun `reading a missing file raises RemoteFsException`() {
        assertThrows<RemoteFsException> { fs.openRead("/nope.jpg") }
    }

    @Test
    fun `regression - keep-alive keeps an idle connection open`() {
        TestSftpServer(root, tmp, idleTimeout = Duration.ofSeconds(2)).use { strict ->
            SftpRemoteFs.connect(strict.config(keepAliveSeconds = 1)).use { idle ->
                Thread.sleep(3_500)
                assertTrue(idle.list("/").isEmpty())
            }
        }
    }

    @Test
    fun `operations fail cleanly after the connection drops`() {
        server.stop()
        assertThrows<RemoteFsException> { fs.list("/") }
    }

    @Test
    fun `setModifiedAt sets only the time, in whole seconds`() {
        write("/a.jpg", byteArrayOf(1, 2, 3))
        val permissions = Files.getPosixFilePermissions(root.resolve("a.jpg"))
        // 2040 does not fit in signed 32-bit seconds. The test server stores it, but fails when it has to report it.
        for (time in listOf("1970-01-01T00:00:00Z", "2019-05-04T10:20:30Z", "2040-01-01T00:00:00Z").map(Instant::parse)) {
            fs.setModifiedAt("/a.jpg", time.plusMillis(900))
            assertEquals(time, Files.getLastModifiedTime(root.resolve("a.jpg")).toInstant())
            if (time.epochSecond <= Int.MAX_VALUE) assertEquals(time, fs.lstat("/a.jpg")!!.modifiedAt)
        }
        assertArrayEquals(byteArrayOf(1, 2, 3), root.resolve("a.jpg").readBytes())
        assertEquals(permissions, Files.getPosixFilePermissions(root.resolve("a.jpg")))
    }

    @Test
    fun `setModifiedAt refuses a time that SFTP cannot store and a missing file`() {
        write("/a.jpg", byteArrayOf(1))
        val before = Files.getLastModifiedTime(root.resolve("a.jpg"))
        for (time in listOf(Instant.ofEpochMilli(-1), Instant.ofEpochSecond(0x1_0000_0000L), Instant.MIN, Instant.MAX)) {
            assertThrows<RemoteFsException>("$time") { fs.setModifiedAt("/a.jpg", time) }
        }
        assertEquals(before, Files.getLastModifiedTime(root.resolve("a.jpg")))
        assertThrows<RemoteFsException> { fs.setModifiedAt("/missing.jpg", Instant.EPOCH) }
    }
}
