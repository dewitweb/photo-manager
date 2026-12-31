// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.backup

import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import io.github.dewitweb.nasbackup.core.testing.TestFile
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import java.io.OutputStream
import java.time.Instant
import kotlin.random.Random

/** Uploads into a folder that other phones write to as well, with the optional fields of [TargetPlan]. */
class UploadEngineSharedCopyTest {
    private val nas = FakeNas()
    private val recorded = mutableListOf<String>()
    private val known = mutableListOf<String>()
    private val index = object : UploadIndex {
        override fun findPath(sha256: String) = known.firstOrNull()
        override fun record(sha256: String, remotePath: String, size: Long, capturedAt: Long?) {
            recorded += remotePath
        }
    }
    private val engine = UploadEngine(index)
    private val file = TestFile("IMG_1.jpg", Random(1).nextBytes(300_000))
    private val sha = Sha256.of(file.data)
    private val dir = "/photos/2026/20261231"
    private val target = "$dir/IMG_1.jpg"
    private val previous = "$dir/.nas-backup-old-${Sha256.of(target.toByteArray()).take(16)}"
    private val taken = Instant.parse("2026-12-31T22:00:00Z")

    private val backupPlan = TargetPlan(target, ConflictPolicy.KEEP_BOTH, dedupeByContent = false)

    private fun sharePlan(partId: String = "phone-a") =
        backupPlan.copy(modifiedAt = taken, expectedSha256 = sha, partId = partId, recoverReplace = false)

    private fun part(id: String) = "$dir/.nas-backup-$id.part"

    private fun upload(plan: TargetPlan, fs: RemoteFs = nas.connect()) = fs.use { engine.upload(it, file, plan) }

    private fun modifiedAt(path: String) = nas.connect().use { it.stat(path)!!.modifiedAt }

    @Test
    fun `without the optional fields the time is not touched and the part is named after the content`() {
        nas.modifiedAtFailure = IllegalStateException("must not be called")
        nas.put(part("phone-a"), byteArrayOf(1))
        nas.dropAfterBytes = 100_000
        assertThrows<RemoteFsException> { upload(backupPlan) }
        assertEquals(setOf(part("phone-a"), part(sha.take(16))), nas.files.keys)

        val result = upload(backupPlan) as UploadResult.Uploaded

        assertEquals(100_000L, result.resumedFrom)
        assertNull(result.modifiedAtProblem)
        assertEquals(Instant.EPOCH, modifiedAt(target))
        assertTrue(upload(backupPlan) is UploadResult.AlreadyPresent)
        assertEquals(setOf(part("phone-a"), target), nas.files.keys)
    }

    // --- expectedSha256 ---

    @Test
    fun `other content than expected leaves no folder and no file, also when it is known elsewhere`() {
        val changed = Sha256.of(byteArrayOf(9))
        known += "/backup/IMG_1.jpg"
        nas.put(known.single(), file.data.copyOf())
        val dirs = nas.dirs.toSet()
        for (dedupe in listOf(false, true)) {
            assertThrows<UnexpectedContentException> { upload(sharePlan().copy(expectedSha256 = changed, dedupeByContent = dedupe)) }
        }
        assertEquals(dirs, nas.dirs)
        assertEquals(known.toSet(), nas.files.keys)
        assertTrue(recorded.isEmpty())
    }

    @Test
    fun `the expected content may be written in upper case`() {
        assertEquals(target, upload(sharePlan().copy(expectedSha256 = sha.uppercase())).remotePath)
        assertArrayEquals(file.data, nas.files[target])
    }

    @Test
    fun `regression - other content of the same size during the upload is refused without the remote hash check too`() {
        val changing = object : LocalFile by file {
            var opens = 0
            override fun open() = (if (opens++ == 0) file.data else Random(2).nextBytes(file.data.size)).inputStream()
        }
        assertThrows<VerificationFailedException> {
            nas.connect().use { UploadEngine(index, verifyRemoteHash = false).upload(it, changing, sharePlan()) }
        }
        assertTrue(nas.files.isEmpty())
    }

    @Test
    fun `regression - other content than expected removes only the own leftover part`() {
        nas.put(part("phone-a"), file.data.copyOf(1000))
        nas.put(part("phone-b"), file.data.copyOf(1000))
        nas.put(part(sha.take(16)), file.data.copyOf(1000))
        val dirs = nas.dirs.toSet()

        assertThrows<UnexpectedContentException> { upload(sharePlan().copy(expectedSha256 = Sha256.of(byteArrayOf(9)))) }

        assertEquals(setOf(part("phone-b"), part(sha.take(16))), nas.files.keys)
        assertEquals(dirs, nas.dirs)
    }

    @Test
    fun `failing to remove the own leftover part does not hide the unexpected content`() {
        nas.put(part("phone-a"), file.data.copyOf(1000))
        val failures = listOf(RemoteFsException("refused"), ProtectedOriginalException(part("phone-a")), IllegalStateException("closed"))
        for (error in failures) {
            val inner = nas.connect()
            val refusing = object : RemoteFs by inner {
                override fun delete(path: String) = throw error
            }
            val thrown = assertThrows<UnexpectedContentException> {
                upload(sharePlan().copy(expectedSha256 = Sha256.of(byteArrayOf(9))), refusing)
            }
            assertEquals(listOf<Throwable>(error), thrown.suppressed.toList())
        }
    }

    @Test
    fun `other content than expected makes no remote call without a part id`() {
        val closed = nas.connect().apply { close() }
        val thrown = assertThrows<UnexpectedContentException> {
            engine.upload(closed, file, backupPlan.copy(expectedSha256 = Sha256.of(byteArrayOf(9))))
        }
        assertTrue(thrown.suppressed.isEmpty())
    }

    // --- partId ---

    @Test
    fun `an upload with a part id resumes after a dropped connection`() {
        nas.dropAfterBytes = 100_000
        assertThrows<RemoteFsException> { upload(sharePlan()) }
        assertEquals(setOf(part("phone-a")), nas.files.keys)

        val result = upload(sharePlan()) as UploadResult.Uploaded

        assertEquals(100_000L, result.resumedFrom)
        assertEquals(200_000L, result.bytesSent)
        assertEquals(setOf(target), nas.files.keys)
        assertArrayEquals(file.data, nas.files[target])
    }

    @Test
    fun `a corrupt own part is never published`() {
        nas.put(part("phone-a"), Random(9).nextBytes(100_000))
        assertEquals(0L, (upload(sharePlan()) as UploadResult.Uploaded).resumedFrom)
        assertArrayEquals(file.data, nas.files[target])

        // Damage before the part of the file that is compared on resume shows up in the verification.
        nas.files.clear()
        nas.put(part("phone-a"), file.data.copyOf(200_000).also { it[0]++ })
        assertThrows<VerificationFailedException> { upload(sharePlan()) }
        assertTrue(nas.files.isEmpty())
        upload(sharePlan())
        assertArrayEquals(file.data, nas.files[target])
    }

    @Test
    fun `part ids that are not a plain short name are rejected`() {
        for (id in listOf("", "a/b", "..", "a.b", "a b", "a\n", "é", "a".repeat(65))) {
            assertThrows<IllegalArgumentException>("'$id'") { sharePlan(id) }
        }
        for (id in listOf("a", "a".repeat(64), "0f8fad5b-d9cb-469f-A165-70867728950e")) {
            assertDoesNotThrow { sharePlan(id) }
        }
    }

    @Test
    fun `own leftover part is removed when the content is already there and other parts stay`() {
        nas.put(target, file.data.copyOf())
        nas.put(part("phone-a"), file.data.copyOf(1000))
        nas.put(part("phone-b"), file.data.copyOf(1000))
        nas.put(part(sha.take(16)), file.data.copyOf(1000))

        assertEquals(UploadResult.AlreadyPresent(target, sha), upload(sharePlan()))

        assertEquals(setOf(target, part("phone-b"), part(sha.take(16))), nas.files.keys)
    }

    @Test
    fun `failing to remove the own leftover part does not fail the share`() {
        nas.put(target, file.data.copyOf())
        nas.put(part("phone-a"), file.data.copyOf(1000))
        for (error in listOf(RemoteFsException("refused"), ProtectedOriginalException(part("phone-a")))) {
            val inner = nas.connect()
            val refusing = object : RemoteFs by inner {
                override fun delete(path: String) = throw error
            }
            assertEquals(UploadResult.AlreadyPresent(target, sha), upload(sharePlan(), refusing))
        }
    }

    // --- two phones sharing the same content ---

    private class Race(val firstResult: UploadResult, val targetAfterFirst: ByteArray, val secondError: RemoteFsException)

    /**
     * Phone B has decided to start a new part and opens it after phone A verified its part but before A renames it. A
     * finishes, then B writes on, until its connection drops when [secondDrops].
     */
    private fun race(planA: TargetPlan, planB: TargetPlan, secondDrops: Boolean): Race {
        var firstResult: UploadResult? = null
        var targetAfterFirst: ByteArray? = null
        val connectionB = nas.connect()
        val phoneB = object : RemoteFs by connectionB {
            override fun openWrite(path: String, offset: Long): OutputStream {
                assertEquals(0L, offset)
                var opened: OutputStream? = null
                val connectionA = nas.connect()
                val phoneA = object : RemoteFs by connectionA {
                    override fun rename(from: String, to: String) {
                        opened = connectionB.openWrite(path, offset)
                        connectionA.rename(from, to)
                    }
                }
                firstResult = upload(planA, phoneA)
                targetAfterFirst = nas.files.getValue(target).copyOf()
                if (secondDrops) nas.dropAfterBytes = nas.bytesWritten + 100_000
                return requireNotNull(opened)
            }
        }
        val error = assertThrows<RemoteFsException> { upload(planB, phoneB) }
        return Race(firstResult!!, targetAfterFirst!!, error)
    }

    @Test
    fun `two part ids with the same content do not affect each other`() {
        for (secondDrops in listOf(false, true)) {
            nas.files.clear()

            val race = race(sharePlan("phone-a"), sharePlan("phone-b"), secondDrops)

            assertTrue(race.firstResult is UploadResult.Uploaded)
            assertArrayEquals(file.data, race.targetAfterFirst)
            assertArrayEquals(file.data, nas.files[target])
            assertEquals(taken, modifiedAt(target))
            assertEquals(setOf(target, part("phone-b")), nas.files.keys)

            assertEquals(UploadResult.AlreadyPresent(target, sha), upload(sharePlan("phone-b")))
            assertEquals(setOf(target), nas.files.keys)
        }
    }

    @Test
    fun `the same race with the part named after the content damages the target, so sharing needs a part id`() {
        val shared = sharePlan().copy(partId = null)

        val race = race(shared, shared, secondDrops = true)

        assertTrue(race.firstResult is UploadResult.Uploaded)
        assertEquals(0, race.targetAfterFirst.size)
        // The open handle of phone B follows the renamed file.
        assertEquals(100_000, nas.files.getValue(target).size)
    }

    // --- recoverReplace ---

    @Test
    fun `an interrupted replace of another phone is left alone`() {
        val old = byteArrayOf(1, 2, 3)
        nas.put(previous, old)

        assertEquals(target, upload(sharePlan()).remotePath)
        assertEquals(setOf(target, previous), nas.files.keys)
        assertArrayEquals(old, nas.files[previous])

        nas.files.remove(target)
        upload(backupPlan)
        assertFalse(previous in nas.files, "a normal backup still recovers it")
    }

    @Test
    fun `a replace cannot skip the recovery`() {
        val own = OwnCopy(target, sha) { true }
        assertThrows<IllegalArgumentException> { TargetPlan(target, ConflictPolicy.REPLACE, false, own, recoverReplace = false) }
    }

    // --- backup index ---

    @Test
    fun `content that is already in the backup is still copied and the copy is not recorded`() {
        known += "/backup/IMG_1.jpg"
        nas.put(known.single(), file.data.copyOf())

        assertTrue(upload(sharePlan()) is UploadResult.Uploaded)
        assertTrue(upload(sharePlan()) is UploadResult.AlreadyPresent)

        assertArrayEquals(file.data, nas.files[target])
        assertTrue(recorded.isEmpty())
    }

    // --- modifiedAt ---

    @Test
    fun `the time is set on the verified part before the rename`() {
        val steps = mutableListOf<String>()
        val inner = nas.connect()
        val recording = object : RemoteFs by inner {
            override fun openRead(path: String, offset: Long) = inner.openRead(path, offset).also { steps += "read $path" }
            override fun setModifiedAt(path: String, instant: Instant) = inner.setModifiedAt(path, instant).also { steps += "time $path" }
            override fun rename(from: String, to: String) = inner.rename(from, to).also { steps += "rename $from" }
        }

        val result = upload(sharePlan(), recording) as UploadResult.Uploaded

        assertEquals(listOf("read", "time", "rename").map { "$it ${part("phone-a")}" }, steps)
        assertNull(result.modifiedAtProblem)
        assertEquals(taken, modifiedAt(target))
    }

    @Test
    fun `a time that cannot be set is reported and the copy is made`() {
        for (failure in listOf(RemoteFsException("permission denied"), UnsupportedOperationException("not supported"), UnsupportedOperationException())) {
            nas.files.clear()
            nas.modifiedAtFailure = failure

            val result = upload(sharePlan()) as UploadResult.Uploaded

            assertNotNull(result.modifiedAtProblem)
            failure.message?.let { assertEquals(it, result.modifiedAtProblem) }
            assertArrayEquals(file.data, nas.files[target])
        }
    }

    @Test
    fun `a time refused by the guard stops the upload`() {
        nas.modifiedAtFailure = ProtectedOriginalException(part("phone-a"))
        assertThrows<ProtectedOriginalException> { upload(sharePlan()) }
        assertFalse(target in nas.files)
    }

    @Test
    fun `an existing file keeps its time`() {
        val before = Instant.parse("2020-01-01T00:00:00Z")
        nas.put(target, file.data.copyOf())
        nas.modifiedTimes[target] = before
        assertTrue(upload(sharePlan()) is UploadResult.AlreadyPresent)
        assertEquals(before, modifiedAt(target))

        nas.put(target, byteArrayOf(1))
        nas.modifiedTimes[target] = before
        assertEquals("$dir/IMG_1 (1).jpg", upload(sharePlan()).remotePath)
        assertEquals(before, modifiedAt(target))
        assertEquals(taken, modifiedAt("$dir/IMG_1 (1).jpg"))
    }

    @Test
    fun `a replaced file gets the time as well`() {
        val old = byteArrayOf(1, 2, 3)
        nas.put(target, old)
        val plan = TargetPlan(target, ConflictPolicy.REPLACE, false, OwnCopy(target, Sha256.of(old)) { true }, modifiedAt = taken)
        assertTrue((upload(plan) as UploadResult.Uploaded).replacedPrevious)
        assertEquals(taken, modifiedAt(target))
    }
}
