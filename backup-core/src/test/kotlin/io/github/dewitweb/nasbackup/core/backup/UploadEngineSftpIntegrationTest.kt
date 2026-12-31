// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.backup

import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.remote.SftpRemoteFs
import io.github.dewitweb.nasbackup.core.testing.TestFile
import io.github.dewitweb.nasbackup.core.testing.TestSftpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import kotlin.io.path.createDirectories
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.random.Random

/** End-to-end uploads over real SFTP against the embedded server. */
class UploadEngineSftpIntegrationTest {
    @TempDir
    lateinit var tmp: Path
    private lateinit var root: Path
    private lateinit var server: TestSftpServer
    private val engine = UploadEngine()
    private val photos = DateTargetStrategy("/photo", ZoneId.of("UTC"))

    @BeforeEach
    fun setUp() {
        root = tmp.resolve("nas").createDirectories()
        server = TestSftpServer(root, tmp)
    }

    @AfterEach
    fun tearDown() = server.close()

    private fun connect() = SftpRemoteFs.connect(server.config())

    @Test
    fun `uploads a video over SFTP and verifies it`() {
        val file = TestFile("VID.mp4", Random(3).nextBytes(2 * 1024 * 1024 + 123))
        val result = connect().use { engine.upload(it, file, photos.plan(file)) }
        assertEquals("/photo/2026/03/VID.mp4", result.remotePath)
        assertArrayEquals(file.data, root.resolve("photo/2026/03/VID.mp4").readBytes())
    }

    @Test
    fun `regression - resumes over SFTP after the upload was aborted`() {
        val file = TestFile("VID.mp4", Random(4).nextBytes(1024 * 1024))
        assertThrows<IllegalStateException> {
            connect().use { fs -> engine.upload(fs, file, photos.plan(file)) { sent, _ -> check(sent < 400_000) { "simulated abort" } } }
        }
        val partial = Files.list(root.resolve("photo/2026/03")).use { it.toList() }.single()
        assertTrue(partial.fileName.toString().endsWith(".part"))

        val result = connect().use { engine.upload(it, file, photos.plan(file)) } as UploadResult.Uploaded

        assertTrue(result.resumedFrom > 0, "expected resume, got ${result.resumedFrom}")
        assertArrayEquals(file.data, root.resolve("photo/2026/03/VID.mp4").readBytes())
    }

    @Test
    fun `replaces a newer version of a document over SFTP`() {
        val docs = MirrorTargetStrategy("/backup", "Docs")
        root.resolve("backup/Docs").createDirectories().resolve("notes.txt").writeBytes("old".toByteArray())
        val file = TestFile("notes.txt", "new content".toByteArray())

        val own = OwnCopy("/backup/Docs/notes.txt", Sha256.of("old".toByteArray())) { true }
        val plan = docs.plan(file).copy(conflictPolicy = ConflictPolicy.REPLACE, ownCopy = own)
        val result = connect().use { engine.upload(it, file, plan) } as UploadResult.Uploaded

        assertTrue(result.replacedPrevious)
        assertEquals("new content", String(root.resolve("backup/Docs/notes.txt").readBytes()))
        assertEquals(listOf("notes.txt"), Files.list(root.resolve("backup/Docs")).use { s -> s.map { it.fileName.toString() }.toList() })
    }

    @Test
    fun `server going away mid-upload surfaces as RemoteFsException`() {
        val file = TestFile("VID.mp4", Random(5).nextBytes(1024 * 1024))
        assertThrows<RemoteFsException> {
            connect().use { fs -> engine.upload(fs, file, photos.plan(file)) { sent, _ -> if (sent > 300_000) server.stop() } }
        }
    }

    @Test
    fun `writes a shared copy with its own part and time over guarded SFTP`() {
        val file = TestFile("IMG.jpg", Random(6).nextBytes(1024 * 1024))
        val taken = Instant.parse("2019-05-04T10:20:30Z")
        val plan = TargetPlan(
            "/photos/2019/20190504/IMG.jpg", ConflictPolicy.KEEP_BOTH, dedupeByContent = false,
            modifiedAt = taken, expectedSha256 = Sha256.of(file.data), partId = "share-1", recoverReplace = false,
        )
        root.resolve("photos").createDirectories()
        val folder = root.resolve("photos/2019/20190504")
        fun guarded() = ProtectedRemoteFs(connect()) { path, _ -> !ProtectedRemoteFs.atOrUnder(path, "/photos") }
        assertThrows<IllegalStateException> {
            guarded().use { fs -> engine.upload(fs, file, plan) { sent, _ -> check(sent < 400_000) { "simulated abort" } } }
        }
        assertEquals(listOf(".nas-backup-share-1.part"), Files.list(folder).use { s -> s.map { it.fileName.toString() }.toList() })

        val result = guarded().use { engine.upload(it, file, plan) } as UploadResult.Uploaded

        assertTrue(result.resumedFrom > 0)
        assertEquals(null, result.modifiedAtProblem)
        assertEquals(taken, Files.getLastModifiedTime(folder.resolve("IMG.jpg")).toInstant())
        assertArrayEquals(file.data, folder.resolve("IMG.jpg").readBytes())
        assertEquals(listOf("IMG.jpg"), Files.list(folder).use { s -> s.map { it.fileName.toString() }.toList() })
    }
}
