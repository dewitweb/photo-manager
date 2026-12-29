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
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.time.Instant
import java.time.ZoneId
import kotlin.random.Random

class UploadEngineTest {
    @Test
    fun `stale first candidate does not hide a matching second candidate`() {
        val nas = FakeNas()
        val file = TestFile("new.jpg", byteArrayOf(1, 2, 3))
        nas.put("/photo/valid.jpg", file.data.copyOf())
        val index = object : UploadIndex {
            override fun findPath(sha256: String) = "/photo/stale.jpg"
            override fun candidates(sha256: String) = listOf("/photo/stale.jpg", "/photo/valid.jpg")
            override fun record(sha256: String, remotePath: String, size: Long, capturedAt: Long?) = Unit
        }
        val result = nas.connect().use {
            UploadEngine(index).upload(it, file, TargetPlan("/photo/new.jpg", ConflictPolicy.KEEP_BOTH, true))
        }
        assertEquals("/photo/valid.jpg", result.remotePath)
        assertEquals(0L, nas.bytesWritten)
    }

    private val nas = FakeNas()
    private val index = InMemoryUploadIndex()
    private val engine = UploadEngine(index)
    private val photos = DateTargetStrategy("/photo/Phone", ZoneId.of("UTC"))
    private val docs = MirrorTargetStrategy("/backup", "Docs")
    private val dir = "/photo/Phone/2026/03"

    private fun bytes(n: Int, seed: Int = 1) = Random(seed).nextBytes(n)

    private fun tempFiles() = nas.files.keys.filter { it.substringAfterLast('/').startsWith(".nas-backup") }

    private fun uploadPhoto(file: LocalFile, fs: RemoteFs = nas.connect()) = fs.use { engine.upload(it, file, photos.plan(file)) }

    private fun uploadDoc(file: LocalFile, fs: RemoteFs = nas.connect()) = fs.use { engine.upload(it, file, docs.plan(file)) }

    @Nested
    inner class Photos {
        @Test
        fun `uploads new file to year month folder without leftovers`() {
            val file = TestFile("IMG_1.jpg", bytes(200_000))
            val result = uploadPhoto(file)

            assertTrue(result is UploadResult.Uploaded)
            assertEquals("$dir/IMG_1.jpg", result.remotePath)
            assertArrayEquals(file.data, nas.files["$dir/IMG_1.jpg"])
            assertEquals(Sha256.of(file.data), result.sha256)
            assertTrue(tempFiles().isEmpty())
        }

        @Test
        fun `reports progress up to the full size`() {
            val file = TestFile("p.jpg", bytes(150_000))
            val seen = mutableListOf<Long>()
            nas.connect().use { fs -> engine.upload(fs, file, photos.plan(file)) { sent, total -> assertEquals(150_000, total); seen += sent } }
            assertEquals(0L, seen.first())
            assertEquals(150_000L, seen.last())
        }

        @Test
        fun `skips upload when identical file with same name exists`() {
            val file = TestFile("IMG_1.jpg", bytes(1000))
            nas.put("$dir/IMG_1.jpg", file.data.copyOf())
            assertEquals(UploadResult.AlreadyPresent("$dir/IMG_1.jpg", Sha256.of(file.data)), uploadPhoto(file))
            assertEquals(0L, nas.bytesWritten)
        }

        @Test
        fun `regression - same name with different content is never overwritten`() {
            val existing = bytes(1000, seed = 7)
            nas.put("$dir/IMG_1.jpg", existing)
            val file = TestFile("IMG_1.jpg", bytes(1000, seed = 8))

            val result = uploadPhoto(file)

            assertEquals("$dir/IMG_1 (1).jpg", result.remotePath)
            assertArrayEquals(existing, nas.files["$dir/IMG_1.jpg"])
            assertArrayEquals(file.data, nas.files["$dir/IMG_1 (1).jpg"])
        }

        @Test
        fun `detects identical content under a conflict-suffixed name`() {
            val file = TestFile("IMG_1.jpg", bytes(1000, seed = 2))
            nas.put("$dir/IMG_1.jpg", bytes(1000, seed = 3))
            nas.put("$dir/IMG_1 (1).jpg", file.data.copyOf())
            assertEquals(UploadResult.AlreadyPresent("$dir/IMG_1 (1).jpg", Sha256.of(file.data)), uploadPhoto(file))
        }

        @Test
        fun `skips upload when index knows the content elsewhere on the NAS`() {
            val file = TestFile("renamed.jpg", bytes(5000))
            nas.put("/photo/Phone/2020/01/original.jpg", file.data.copyOf())
            index.record(Sha256.of(file.data), "/photo/Phone/2020/01/original.jpg", 5000, null)

            val result = uploadPhoto(file)

            assertEquals(UploadResult.AlreadyPresent("/photo/Phone/2020/01/original.jpg", Sha256.of(file.data)), result)
            assertEquals(0L, nas.bytesWritten)
        }

        @Test
        fun `records the capture date of uploaded and already present photos in the index`() {
            val taken = Instant.parse("2026-03-15T10:00:00Z")
            val uploaded = TestFile("a.jpg", bytes(5000, seed = 1), capturedAt = taken)
            uploadPhoto(uploaded)
            assertEquals(taken.toEpochMilli(), index.capturedAt(Sha256.of(uploaded.data)))

            val known = TestFile("b.jpg", bytes(5000, seed = 2), capturedAt = taken)
            nas.put("/photo/Phone/2020/01/b.jpg", known.data.copyOf())
            index.record(Sha256.of(known.data), "/photo/Phone/2020/01/b.jpg", 5000, null)
            assertTrue(uploadPhoto(known) is UploadResult.AlreadyPresent)
            assertEquals(taken.toEpochMilli(), index.capturedAt(Sha256.of(known.data)))
        }

        @Test
        fun `regression - an already present photo keeps the capture date the index knows`() {
            val known = TestFile("b.jpg", bytes(5000, seed = 3), capturedAt = Instant.parse("2027-01-05T10:00:00Z"))
            nas.put("/photo/Phone/2020/01/b.jpg", known.data.copyOf())
            index.record(Sha256.of(known.data), "/photo/Phone/2020/01/b.jpg", 5000, 7_000)

            assertTrue(uploadPhoto(known) is UploadResult.AlreadyPresent)
            assertEquals(7_000L, index.capturedAt(Sha256.of(known.data)))
        }

        @Test
        fun `regression - indexed path with different content of the same size is not trusted`() {
            val file = TestFile("a.jpg", bytes(5000, seed = 1))
            nas.put("/photo/Phone/2020/01/other.jpg", bytes(5000, seed = 2))
            index.record(Sha256.of(file.data), "/photo/Phone/2020/01/other.jpg", 5000, null)

            val result = uploadPhoto(file)

            assertTrue(result is UploadResult.Uploaded)
            assertArrayEquals(file.data, nas.files["$dir/a.jpg"])
        }

        @Test
        fun `uploads again when the indexed copy was removed from the NAS`() {
            val file = TestFile("a.jpg", bytes(5000))
            index.record(Sha256.of(file.data), "/photo/Phone/2020/01/gone.jpg", 5000, null)
            assertTrue(uploadPhoto(file) is UploadResult.Uploaded)
            assertEquals("$dir/a.jpg", index.findPath(Sha256.of(file.data)))
        }

        @Test
        fun `empty file is uploaded`() {
            val file = TestFile("empty.jpg", ByteArray(0))
            assertTrue(uploadPhoto(file) is UploadResult.Uploaded)
            assertEquals(0, nas.files["$dir/empty.jpg"]!!.size)
        }
    }

    @Nested
    inner class ChosenFolders {
        private val target = "/backup/Docs/Work/report.pdf"

        private fun doc(data: ByteArray) = TestFile("report.pdf", data, relativePath = "Work/report.pdf")

        @Test
        fun `uploads into mirrored folder structure`() {
            val file = doc(bytes(3000))
            val result = uploadDoc(file)
            assertEquals(target, result.remotePath)
            assertArrayEquals(file.data, nas.files[target])
        }

        /** Uploads as a changed file whose older copy has the content [old]. */
        private fun replaceDoc(file: LocalFile, old: ByteArray, fs: RemoteFs = nas.connect(), at: String = target, onlyUser: () -> Boolean = { true }) =
            fs.use {
                val plan = docs.plan(file).copy(conflictPolicy = ConflictPolicy.REPLACE, ownCopy = OwnCopy(at, Sha256.of(old), onlyUser))
                engine.upload(it, file, plan)
            }

        private val previous = "/backup/Docs/Work/.nas-backup-old-${Sha256.of(target.toByteArray()).take(16)}"
        private val variant = "/backup/Docs/Work/report (1).pdf"

        @Test
        fun `replaces older version with newer content and leaves no temporary files`() {
            val old = bytes(3000, seed = 1)
            nas.put(target, old)
            val file = doc(bytes(4000, seed = 2))

            val result = replaceDoc(file, old) as UploadResult.Uploaded

            assertTrue(result.replacedPrevious)
            assertArrayEquals(file.data, nas.files[target])
            assertEquals(setOf(target), nas.files.keys)
        }

        @Test
        fun `regression - without a known older copy another file at the target is kept`() {
            val other = bytes(3000, seed = 1)
            nas.put(target, other)
            val file = doc(bytes(4000, seed = 2))

            assertEquals(variant, uploadDoc(file).remotePath)

            assertArrayEquals(other, nas.files[target])
            assertArrayEquals(file.data, nas.files[variant])
        }

        @Test
        fun `regression - a NAS file that is not proven to be the own older copy is kept`() {
            val old = bytes(3000, seed = 1)
            val file = doc(bytes(3000, seed = 2))
            val edited = bytes(3000, seed = 3)

            nas.put(target, edited)
            assertEquals(variant, replaceDoc(file, old).remotePath)
            assertArrayEquals(edited, nas.files[target])
            assertArrayEquals(file.data, nas.files[variant])
            assertTrue(tempFiles().isEmpty())

            nas.files.clear()
            nas.put(target, old)
            assertEquals(variant, replaceDoc(file, old, onlyUser = { false }).remotePath)
            assertArrayEquals(old, nas.files[target])
            assertTrue(tempFiles().isEmpty())
        }

        @Test
        fun `the own older copy is checked after the upload, right before the replace`() {
            val old = bytes(3000, seed = 1)
            val edited = bytes(3000, seed = 3)
            nas.put(target, old)
            val inner = nas.connect()
            val editedMeanwhile = object : RemoteFs by inner {
                override fun openWrite(path: String, offset: Long) = inner.openWrite(path, offset).also { nas.put(target, edited) }
            }

            assertEquals(variant, replaceDoc(doc(bytes(3000, seed = 2)), old, editedMeanwhile).remotePath)

            assertArrayEquals(edited, nas.files[target])
        }

        @Test
        fun `an own copy with a conflict name is replaced there, and a missing one is stored at the planned path`() {
            val other = bytes(3000, seed = 9)
            val old = bytes(3000, seed = 1)
            nas.put(target, other)
            nas.put(variant, old)
            val file = doc(bytes(3000, seed = 2))

            assertEquals(variant, replaceDoc(file, old, at = variant).remotePath)
            assertArrayEquals(other, nas.files[target])
            assertArrayEquals(file.data, nas.files[variant])

            nas.files.clear()
            assertEquals(target, replaceDoc(file, old, at = variant).remotePath)
            assertEquals(setOf(target), nas.files.keys)
        }

        @Test
        fun `content already stored next to another file is not stored twice when nothing may be replaced`() {
            val file = doc(bytes(3000, seed = 2))
            nas.put(target, bytes(3000, seed = 3))
            nas.put(variant, file.data.copyOf())

            assertEquals(UploadResult.AlreadyPresent(variant, Sha256.of(file.data)), replaceDoc(file, bytes(3000, seed = 1)))

            assertEquals(setOf(target, variant), nas.files.keys)
        }

        @Test
        fun `unchanged file is not uploaded again`() {
            val file = doc(bytes(3000))
            nas.put(target, file.data.copyOf())
            assertTrue(uploadDoc(file) is UploadResult.AlreadyPresent)
            assertEquals(0L, nas.bytesWritten)
        }

        @Test
        fun `is not deduplicated against identical content elsewhere`() {
            val file = doc(bytes(3000))
            nas.put("/photo/Phone/2020/01/same.pdf", file.data.copyOf())
            index.record(Sha256.of(file.data), "/photo/Phone/2020/01/same.pdf", 3000, null)
            assertEquals(target, uploadDoc(file).remotePath)
            assertArrayEquals(file.data, nas.files[target])
        }

        @Test
        fun `regression - interrupted replace restores the previous version before retrying`() {
            val old = bytes(3000, seed = 1)
            val file = doc(bytes(3000, seed = 2))
            nas.put(target, old)
            val inner = nas.connect()
            val failingRename = object : RemoteFs by inner {
                override fun rename(from: String, to: String) {
                    if (from.endsWith(".part")) throw RemoteFsException("connection dropped during rename")
                    inner.rename(from, to)
                }
            }

            assertThrows<RemoteFsException> { replaceDoc(file, old, failingRename) }
            assertArrayEquals(old, nas.files[target], "old version must be put back")

            replaceDoc(file, old)
            assertArrayEquals(file.data, nas.files[target])
            assertTrue(tempFiles().isEmpty())
        }

        /** Every rename and delete from the [step]th on fails, as when the app is killed there. */
        private fun crashingAt(step: Int): RemoteFs {
            val inner = nas.connect()
            var steps = 0
            fun next() { if (++steps >= step) throw RemoteFsException("killed") }
            return object : RemoteFs by inner {
                override fun rename(from: String, to: String) = next().let { inner.rename(from, to) }
                override fun delete(path: String) = next().let { inner.delete(path) }
            }
        }

        @Test
        fun `a replace killed at any step loses nothing and the next backup leaves one file`() {
            val old = bytes(3000, seed = 1)
            val file = doc(bytes(3000, seed = 2))
            for (step in 1..3) {
                nas.files.clear()
                nas.put(target, old)

                assertThrows<RemoteFsException> { replaceDoc(file, old, crashingAt(step)) }
                assertTrue(nas.files.values.any { it.contentEquals(old) }, "step $step")
                assertTrue(nas.files.values.any { it.contentEquals(file.data) }, "step $step")

                assertEquals(target, replaceDoc(file, old).remotePath)
                assertEquals(setOf(target), nas.files.keys, "step $step")
                assertArrayEquals(file.data, nas.files[target])
            }
        }

        @Test
        fun `a leftover own copy goes only when the new version is safe`() {
            val old = bytes(3000, seed = 1)
            val other = bytes(3000, seed = 3)
            nas.put(previous, old)
            nas.put(target, other)
            val file = doc(bytes(200_000, seed = 2))
            nas.dropAfterBytes = 100_000

            assertThrows<RemoteFsException> { replaceDoc(file, old) }
            assertArrayEquals(old, nas.files[previous])

            assertEquals(variant, replaceDoc(file, old).remotePath)
            assertEquals(setOf(target, variant), nas.files.keys)
            assertArrayEquals(other, nas.files[target])
        }

        @Test
        fun `regression - a leftover that is not the known older copy is never deleted`() {
            val left = bytes(3000, seed = 7)
            val old = bytes(3000, seed = 1)
            val file = doc(bytes(3000, seed = 2))
            val uploads = listOf<() -> UploadResult>(
                { uploadDoc(file) }, { replaceDoc(file, old) }, { replaceDoc(file, left, onlyUser = { false }) },
            )
            for (upload in uploads) {
                nas.files.clear()
                nas.put(previous, left)
                nas.put(target, old)

                val stored = upload().remotePath

                assertArrayEquals(file.data, nas.files[stored])
                assertArrayEquals(left, nas.files[variant])
                assertTrue(tempFiles().isEmpty())
            }
        }

        @Test
        fun `regression - leftover previous version from a crash is recovered, also when it is not known`() {
            val old = bytes(3000, seed = 1)
            nas.put(previous, old)
            assertTrue(uploadDoc(doc(old.copyOf())) is UploadResult.AlreadyPresent)
            assertArrayEquals(old, nas.files[target])
            assertNull(nas.files[previous])

            nas.files.clear()
            nas.put(previous, old)
            val file = doc(bytes(3000, seed = 2))
            assertEquals(variant, uploadDoc(file).remotePath)
            assertArrayEquals(old, nas.files[target])
            assertTrue(tempFiles().isEmpty())
        }

        @Test
        fun `a directory at the target is never replaced`() {
            nas.dirs += target
            val file = doc(bytes(10))
            assertEquals(variant, replaceDoc(file, bytes(10, seed = 5)).remotePath)
            assertTrue(target in nas.dirs)
        }
    }

    @Nested
    inner class Robustness {
        @Test
        fun `regression - resumes after connection drop without resending data`() {
            val file = TestFile("VID_1.mp4", bytes(500_000))
            nas.dropAfterBytes = 200_000
            assertThrows<RemoteFsException> { uploadPhoto(file) }
            assertEquals(1, tempFiles().size)

            val result = uploadPhoto(file) as UploadResult.Uploaded

            assertEquals(200_000L, result.resumedFrom)
            assertEquals(300_000L, result.bytesSent)
            assertArrayEquals(file.data, nas.files["$dir/VID_1.mp4"])
            assertTrue(tempFiles().isEmpty())
        }

        @Test
        fun `regression - corrupt partial upload is discarded and restarted`() {
            val file = TestFile("VID_2.mp4", bytes(300_000))
            nas.put("$dir/.nas-backup-${Sha256.of(file.data).take(16)}.part", bytes(100_000, seed = 99))

            val result = uploadPhoto(file) as UploadResult.Uploaded

            assertEquals(0L, result.resumedFrom)
            assertArrayEquals(file.data, nas.files["$dir/VID_2.mp4"])
        }

        @Test
        fun `regression - partial upload larger than the file is discarded`() {
            val file = TestFile("x.jpg", bytes(1000))
            nas.put("$dir/.nas-backup-${Sha256.of(file.data).take(16)}.part", ByteArray(5000))
            val result = uploadPhoto(file) as UploadResult.Uploaded
            assertEquals(0L, result.resumedFrom)
            assertArrayEquals(file.data, nas.files["$dir/x.jpg"])
        }

        @Test
        fun `regression - remote corruption is detected and partial upload removed`() {
            val file = TestFile("c.jpg", bytes(100_000))
            val inner = nas.connect()
            val corrupting = object : RemoteFs by inner {
                override fun rename(from: String, to: String) = error("must not rename corrupt data")
                override fun stat(path: String) = inner.stat(path).also {
                    // Flip a byte in the uploaded part just before verification.
                    if (path.endsWith(".part") && it?.size == 100_000L) nas.files[path]!![500]++
                }
            }
            assertThrows<VerificationFailedException> { uploadPhoto(file, corrupting) }
            assertTrue(tempFiles().isEmpty())
            assertTrue(nas.files.keys.none { it.endsWith("c.jpg") })
        }

        @Test
        fun `local file that changes while uploading fails with LocalFileException`() {
            val file = object : LocalFile {
                var calls = 0
                override val id = "m"
                override val name = "m.jpg"
                override val size = 1000L
                override val capturedAt: Instant = Instant.parse("2026-03-15T10:00:00Z")
                override fun open() = ByteArrayInputStream(ByteArray(if (calls++ == 0) 1000 else 600))
            }
            assertThrows<LocalFileException> { uploadPhoto(file) }
            assertTrue(nas.files.keys.none { it.endsWith("m.jpg") })
        }

        @Test
        fun `unreadable local file fails with LocalFileException`() {
            val file = TestFile("u.jpg", bytes(10)).apply { unreadable = true }
            assertThrows<LocalFileException> { uploadPhoto(file) }
        }
    }
}
