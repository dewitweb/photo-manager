// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.share

import io.github.dewitweb.nasbackup.core.backup.ConflictPolicy
import io.github.dewitweb.nasbackup.core.backup.InMemoryUploadIndex
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.backup.TargetPlan
import io.github.dewitweb.nasbackup.core.backup.UploadEngine
import io.github.dewitweb.nasbackup.core.backup.UploadResult
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import io.github.dewitweb.nasbackup.core.testing.TestFile
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant
import kotlin.random.Random

class ShareTargetStrategyTest {
    private val base = "/photo/Gedeeld"
    private val taken = Instant.parse("2026-12-31T22:00:00Z")
    private val sha = "a".repeat(64)
    private val strategy = ShareTargetStrategy(base)

    private fun share(
        yearFolder: String = "2026",
        folder: String = "20261231",
        name: String = "IMG_1.jpg",
        sha256: String = sha,
        partId: String = "phone-a",
    ) = ApprovedShare(yearFolder, folder, name, sha256, taken, partId)

    @Test
    fun `plan for a new folder keeps both, skips the content check and names the file after the part`() {
        val plan = strategy.plan(share())

        assertEquals(
            TargetPlan(
                path = "/photo/Gedeeld/2026/20261231/IMG_1.jpg",
                conflictPolicy = ConflictPolicy.KEEP_BOTH,
                dedupeByContent = false,
                ownCopy = null,
                modifiedAt = taken,
                expectedSha256 = sha,
                partId = "phone-a",
                recoverReplace = false,
            ),
            plan,
        )
    }

    @Test
    fun `plan for an existing folder with a description uses that folder unchanged`() {
        val plan = strategy.plan(share(folder = "20261231 Oudejaarsavond: bij oma", name = "a.jpg"))

        assertEquals("/photo/Gedeeld/2026/20261231 Oudejaarsavond: bij oma/a.jpg", plan.path)
        assertEquals(sha, plan.expectedSha256)
        assertEquals(false, plan.recoverReplace)
    }

    @Test
    fun `plan for a file name with a slash or dot dot stays inside the folder`() {
        val folder = "/photo/Gedeeld/2026/20261231"

        assertEquals("$folder/a_b.jpg", strategy.plan(share(name = "a/b.jpg")).path)
        assertEquals("$folder/unnamed", strategy.plan(share(name = "..")).path)
        assertEquals("$folder/.._x.jpg", strategy.plan(share(name = "../x.jpg")).path)
        for (name in listOf("../../etc/passwd", "..\\..\\x", "/", "..")) {
            assertEquals(folder, RemotePaths.parent(strategy.plan(share(name = name)).path), name)
        }
    }

    @Test
    fun `sharedDir is normalized`() {
        assertEquals(
            "/photo/Gedeeld/2026/20261231/IMG_1.jpg",
            ShareTargetStrategy("//photo//Gedeeld/").plan(share()).path,
        )
    }

    @Test
    fun `invalid sharedDir is rejected`() {
        for (dir in listOf("", "  ", "photo/Gedeeld", "/", "//", "/photo/../x", "/photo/./x", "/photo\\x", "/photo/a\u0000b")) {
            assertThrows<IllegalArgumentException>("'$dir'") { ShareTargetStrategy(dir) }
        }
    }

    @Test
    fun `invalid yearFolder is rejected`() {
        for (year in listOf("", "26", "20260", "202", "+026", "2026 ", "٢٠٢٦", "20a6")) {
            assertThrows<IllegalArgumentException>("'$year'") { strategy.plan(share(yearFolder = year)) }
        }
    }

    @Test
    fun `invalid folder is rejected`() {
        val folders = listOf(
            "",
            " ",
            ".",
            "..",
            "20261231/x",
            "2026/1231",
            "20261231\\x",
            "20261231\u0000",
            "2026123",
            "2026123a",
            "2026١231",
            "x20261231",
            " 20261231",
            "20271231",
            "20251231 x",
        )
        for (folder in folders) {
            assertThrows<IllegalArgumentException>("'$folder'") { strategy.plan(share(folder = folder)) }
        }
    }

    @Test
    fun `plan for a month folder gives the exact path and keeps both`() {
        val plan = strategy.plan(share(folder = "12", name = "IMG_1.jpg"))

        assertEquals("/photo/Gedeeld/2026/12/IMG_1.jpg", plan.path)
        assertEquals(ConflictPolicy.KEEP_BOTH, plan.conflictPolicy)
        assertEquals(sha, plan.expectedSha256)
    }

    @Test
    fun `month folders from 01 to 12 are accepted`() {
        for (month in 1..12) {
            val folder = month.toString().padStart(2, '0')

            assertEquals("/photo/Gedeeld/2026/$folder/a.jpg", strategy.plan(share(folder = folder, name = "a.jpg")).path)
        }
    }

    @Test
    fun `invalid month folder is rejected`() {
        val folders = listOf(
            "00",
            "13",
            "1",
            "012",
            "12 text",
            " 12",
            "12 ",
            "\u0661\u0662",
            "\u0661\u0663",
            "1\u0662",
            "12\n",
        )
        for (folder in folders) {
            assertThrows<IllegalArgumentException>("'$folder'") { strategy.plan(share(folder = folder)) }
        }
    }

    @Test
    fun `day folders are still accepted next to month folders`() {
        assertEquals("/photo/Gedeeld/2026/20261231/a.jpg", strategy.plan(share(folder = "20261231", name = "a.jpg")).path)
        assertEquals("/photo/Gedeeld/2026/20261231 x/a.jpg", strategy.plan(share(folder = "20261231 x", name = "a.jpg")).path)
    }

    @Test
    fun `invalid sha256 is rejected`() {
        for (hash in listOf("", "a".repeat(63), "a".repeat(65), "g".repeat(64), " ${"a".repeat(63)}", "a".repeat(63) + "-")) {
            assertThrows<IllegalArgumentException>("'$hash'") { strategy.plan(share(sha256 = hash)) }
        }
    }

    @Test
    fun `invalid partId is rejected`() {
        for (id in listOf("", "a/b", "a.b", "a".repeat(65))) {
            assertThrows<IllegalArgumentException>("'$id'") { strategy.plan(share(partId = id)) }
        }
    }

    @Test
    fun `regression - the same content is copied to the shared folder even when known elsewhere on the NAS`() {
        val nas = FakeNas()
        val data = Random(7).nextBytes(50_000)
        val hash = Sha256.of(data)
        val index = InMemoryUploadIndex()
        val elsewhere = "/photo/Telefoon/2026/03/IMG_1.jpg"
        index.record(hash, elsewhere, data.size.toLong(), Instant.parse("2026-03-15T10:00:00Z").toEpochMilli())
        nas.put(elsewhere, data.copyOf())
        val plan = strategy.plan(ApprovedShare("2026", "20261231", "IMG_1.jpg", hash, taken, "phone-a"))

        val result = nas.connect().use { UploadEngine(index).upload(it, TestFile("IMG_1.jpg", data), plan) }

        assertEquals("/photo/Gedeeld/2026/20261231/IMG_1.jpg", (result as UploadResult.Uploaded).remotePath)
        assertArrayEquals(data, nas.files["/photo/Gedeeld/2026/20261231/IMG_1.jpg"])
        assertEquals(elsewhere, index.findPath(hash))
        assertEquals(Instant.parse("2026-03-15T10:00:00Z").toEpochMilli(), index.capturedAt(hash))
    }

    @Test
    fun `sharing the same content twice gives AlreadyPresent and one file`() {
        val nas = FakeNas()
        val data = Random(8).nextBytes(20_000)
        val hash = Sha256.of(data)
        val engine = UploadEngine(InMemoryUploadIndex())
        val plan = strategy.plan(ApprovedShare("2026", "20261231", "IMG_2.jpg", hash, taken, "phone-a"))
        val file = TestFile("IMG_2.jpg", data)

        val first = nas.connect().use { engine.upload(it, file, plan) }
        val second = nas.connect().use { engine.upload(it, file, plan) }

        assertTrue(first is UploadResult.Uploaded)
        assertEquals(UploadResult.AlreadyPresent("/photo/Gedeeld/2026/20261231/IMG_2.jpg", hash), second)
        assertEquals(setOf("/photo/Gedeeld/2026/20261231/IMG_2.jpg"), nas.files.keys)
    }

    @Test
    fun `other content under the same name gets a conflict name`() {
        val nas = FakeNas()
        val engine = UploadEngine(InMemoryUploadIndex())
        val first = Random(9).nextBytes(10_000)
        val second = Random(10).nextBytes(10_000)
        val firstPlan = strategy.plan(ApprovedShare("2026", "20261231", "IMG_3.jpg", Sha256.of(first), taken, "phone-a"))
        val secondPlan = strategy.plan(ApprovedShare("2026", "20261231", "IMG_3.jpg", Sha256.of(second), taken, "phone-b"))

        nas.connect().use { engine.upload(it, TestFile("IMG_3.jpg", first), firstPlan) }
        val result = nas.connect().use { engine.upload(it, TestFile("IMG_3.jpg", second), secondPlan) }

        assertEquals("/photo/Gedeeld/2026/20261231/IMG_3 (1).jpg", (result as UploadResult.Uploaded).remotePath)
        assertArrayEquals(first, nas.files["/photo/Gedeeld/2026/20261231/IMG_3.jpg"])
        assertArrayEquals(second, nas.files["/photo/Gedeeld/2026/20261231/IMG_3 (1).jpg"])
    }

    @Test
    fun `folder with a trailing dot and space is used unchanged`() {
        assertEquals(
            "/photo/Gedeeld/2026/20261231 x. /a.jpg",
            strategy.plan(share(folder = "20261231 x. ", name = "a.jpg")).path,
        )
    }

    @Test
    fun `file names with the reserved part prefix are kept out of the part and replace names`() {
        val folder = "/photo/Gedeeld/2026/20261231"

        assertEquals("$folder/_nas-backup-phone-a.part", strategy.plan(share(name = ".nas-backup-phone-a.part")).path)
        assertEquals("$folder/_NAS-BACKUP-old-x", strategy.plan(share(name = ".NAS-BACKUP-old-x")).path)
    }

    @Test
    fun `regression - sharing a file named like the own part again keeps the shared file`() {
        val nas = FakeNas()
        val data = Random(11).nextBytes(30_000)
        val hash = Sha256.of(data)
        val engine = UploadEngine(InMemoryUploadIndex())
        val plan = strategy.plan(ApprovedShare("2026", "20261231", ".nas-backup-phone-a.part", hash, taken, "phone-a"))
        val file = TestFile(".nas-backup-phone-a.part", data)
        val target = "/photo/Gedeeld/2026/20261231/_nas-backup-phone-a.part"

        nas.connect().use { engine.upload(it, file, plan) }
        val second = nas.connect().use { engine.upload(it, file, plan) }

        assertEquals(UploadResult.AlreadyPresent(target, hash), second)
        assertArrayEquals(data, nas.files[target])
    }
}
