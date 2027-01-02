// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.restore

import io.github.dewitweb.nasbackup.core.backup.LocalFileException
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.backup.VerificationFailedException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.SftpRemoteFs
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import io.github.dewitweb.nasbackup.core.testing.OldAndroidInputStream
import io.github.dewitweb.nasbackup.core.testing.TestSftpServer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.random.Random

class RestoreEngineTest {
    @TempDir
    lateinit var tmp: Path

    private val nas = FakeNas()
    private val engine = RestoreEngine()
    private val remotePath = "/photo/2026/03/VID.mp4"
    private val data = Random(11).nextBytes(300_000)

    private fun target() = FileRestoreTarget(tmp.resolve("restored/VID.mp4"))

    private fun restore(target: RestoreTarget, expected: String? = null, fs: RemoteFs = nas.connect(), progress: (Long, Long) -> Unit = { _, _ -> }) =
        fs.use { engine.restore(it, remotePath, target, expected, progress = progress) }

    @Test
    fun `restores a file and verifies it`() {
        nas.put(remotePath, data)
        val target = target()
        val result = restore(target)

        assertArrayEquals(data, target.destination.readBytes())
        assertEquals(Sha256.of(data), result.sha256)
        assertEquals(0L, result.resumedFrom)
    }

    @Test
    fun `regression - resumes an interrupted restore`() {
        nas.put(remotePath, data)
        val target = target()
        assertThrows<IllegalStateException> { restore(target) { received, _ -> check(received < 100_000) { "abort" } } }
        assertFalse(target.destination.exists())

        val result = restore(target(), expected = Sha256.of(data))

        assertTrue(result.resumedFrom > 0)
        assertEquals(data.size - result.resumedFrom, result.bytesReceived)
        assertArrayEquals(data, target.destination.readBytes())
    }

    @Test
    fun `regression - resumes on an Android version without the newer methods of InputStream`() {
        nas.put(remotePath, data)
        assertThrows<IllegalStateException> { restore(target()) { received, _ -> check(received < 100_000) { "abort" } } }
        val real = target()
        val target = object : RestoreTarget by real {
            override fun openRead(): InputStream = OldAndroidInputStream(real.openRead())
        }
        val base = nas.connect()
        val old = object : RemoteFs by base {
            override fun openRead(path: String, offset: Long): InputStream = OldAndroidInputStream(base.openRead(path, offset))
        }

        val result = restore(target, expected = Sha256.of(data), fs = old)

        assertTrue(result.resumedFrom > 0)
        assertArrayEquals(data, real.destination.readBytes())
    }

    @Test
    fun `resumed restore without known hash is verified against the NAS`() {
        nas.put(remotePath, data)
        assertThrows<IllegalStateException> { restore(target()) { received, _ -> check(received < 100_000) { "abort" } } }
        val result = restore(target())
        assertTrue(result.resumedFrom > 0)
        assertArrayEquals(data, target().destination.readBytes())
    }

    @Test
    fun `regression - inconsistent partial data is discarded and restored from scratch`() {
        nas.put(remotePath, data)
        val target = target()
        target.openWrite(0).use { it.write(Random(99).nextBytes(100_000)) }

        val result = restore(target)

        assertEquals(0L, result.resumedFrom)
        assertArrayEquals(data, target.destination.readBytes())
    }

    @Test
    fun `regression - mismatch with the expected hash is rejected and nothing is committed`() {
        nas.put(remotePath, data)
        val target = target()
        assertThrows<VerificationFailedException> { restore(target, expected = Sha256.of(byteArrayOf(1))) }
        assertFalse(target.destination.exists())
        assertEquals(0, target.partialSize())
    }

    @Test
    fun `without commit the verified data stays pending until the caller commits it`() {
        nas.put(remotePath, data)
        val target = target()
        val result = nas.connect().use { engine.restore(it, remotePath, target, commit = false) }

        assertEquals(Sha256.of(data), result.sha256)
        assertFalse(target.destination.exists())
        assertEquals(data.size.toLong(), target.partialSize())
        target.commit()
        assertArrayEquals(data, target.destination.readBytes())
    }

    @Test
    fun `corruption while writing locally is detected`() {
        nas.put(remotePath, data)
        val real = target()
        val corrupting = object : RestoreTarget by real {
            override fun openWrite(offset: Long): OutputStream {
                val out = real.openWrite(offset)
                return object : OutputStream() {
                    override fun write(b: Int) = out.write(b)
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        b[off] = (b[off] + 1).toByte()
                        out.write(b, off, len)
                    }
                    override fun close() = out.close()
                }
            }
        }
        assertThrows<VerificationFailedException> { restore(corrupting) }
        assertFalse(real.destination.exists())
    }

    @Test
    fun `missing remote file is reported`() {
        assertThrows<RemoteFileNotFoundException> { restore(target()) }
    }

    @Test
    fun `local write errors become LocalFileException`() {
        nas.put(remotePath, data)
        val failing = object : RestoreTarget by target() {
            override fun openWrite(offset: Long): OutputStream = throw IOException("disk full")
            override fun openRead(): InputStream = throw IOException("disk full")
            override fun partialSize() = 0L
        }
        assertThrows<LocalFileException> { restore(failing) }
    }

    @Test
    fun `restores over real SFTP`() {
        val root = tmp.resolve("nas").createDirectories()
        root.resolve("photo/2026/03").createDirectories().resolve("VID.mp4").writeBytes(data)
        TestSftpServer(root, tmp).use { server ->
            val target = target()
            restore(target, fs = SftpRemoteFs.connect(server.config()))
            assertArrayEquals(data, target.destination.readBytes())
        }
    }
}
