// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.DELETED_IN_APP
import io.github.dewitweb.nasbackup.app.data.GONE_ACKNOWLEDGED
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.status.DifferencesIndex
import io.github.dewitweb.nasbackup.app.status.NasEvidence
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NasVerifierTest {
    private lateinit var db: BackupDatabase
    private val nas = FakeNas()
    private var connect: () -> RemoteFs = nas::connect
    private val settings = NasSettings(
        addresses = listOf(NasAddress("nas")), username = "u", password = "p", photoBaseDir = "/photo",
    )

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    private suspend fun backedUp(key: String, remotePath: String, status: BackupStatus = BackupStatus.DONE) = db.files().upsert(
        listOf(BackupFileEntity(key, key.substringBefore(':'), "u", remotePath.substringAfterLast('/'), "a", 1, 1, 1, status, "sha", remotePath)),
    )

    private fun verifier(dispatcher: CoroutineDispatcher) = NasVerifier(db.files(), { { connect() } }, dispatcher)

    @Test
    fun `files deleted from the NAS are recorded as missing and never queued for upload`() = runTest {
        backedUp("media:1", "/photo/Camera/2026/03/a.jpg")
        backedUp("media:2", "/photo/Camera/2026/03/b.jpg")
        backedUp("media:3", "/photo/Camera/2025/01/c.jpg")
        backedUp("media:4", "/photo/Camera/2025/01/d.jpg", BackupStatus.PHONE_GONE)
        nas.put("/photo/Camera/2026/03/a.jpg", byteArrayOf(1))

        val result = verifier(StandardTestDispatcher(testScheduler)).verify(settings)

        assertEquals(VerifyResult.Checked(checked = 4, missing = 3), result)
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
        assertEquals(BackupStatus.NAS_GONE, db.files().get("media:2")!!.status)
        assertEquals("/photo/Camera/2025/01/c.jpg", db.files().get("media:3")!!.remotePath)
        assertEquals(BackupStatus.BOTH_GONE, db.files().get("media:4")!!.status)
        assertTrue(db.files().pending().isEmpty())
    }

    @Test
    fun `a missing base folder or a failure while listing marks nothing missing`() = runTest {
        backedUp("media:1", "/photo/Camera/2026/03/a.jpg")
        backedUp("folder:1", "/backup/Download/b.pdf")
        nas.put("/other/x", byteArrayOf(1))

        val result = verifier(StandardTestDispatcher(testScheduler)).verify(settings.copy(folderBaseDir = "/backup"))

        assertEquals(VerifyResult.Checked(checked = 0, missing = 0, notChecked = 2), result)
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
        assertEquals(BackupStatus.DONE, db.files().get("folder:1")!!.status)

        nas.put("/photo/Camera/2026/03/other.jpg", byteArrayOf(1))
        connect = { object : RemoteFs by nas.connect() { override fun list(path: String) = throw RemoteFsException("timeout") } }
        assertEquals(VerifyResult.Unreachable, verifier(StandardTestDispatcher(testScheduler)).verify(settings))
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
    }

    private suspend fun statuses(vararg keys: String) = keys.map { db.files().get(it)!!.status }

    @Test
    fun `regression - copies outside the NAS folder set up now are told as not checked and stay as they are`() = runTest {
        nas.put("/photo/a.jpg", byteArrayOf(1))
        nas.put("/photoB/b.jpg", byteArrayOf(1))
        backedUp("media:1", "/photo/a.jpg")
        backedUp("media:2", "/photoB/b.jpg")
        backedUp("media:3", "/old/c.jpg", BackupStatus.PHONE_GONE)
        backedUp("media:4", "/old/d.jpg", BackupStatus.PHONE_GONE)
        db.files().upsert(listOf(db.files().get("media:4")!!.copy(lastError = DELETED_IN_APP)))
        // Already known as missing: nothing new to tell.
        backedUp("media:5", "/old/e.jpg", BackupStatus.NAS_GONE)

        val (result, facts) = verifier(StandardTestDispatcher(testScheduler)).verifyWithFacts(settings)

        assertEquals(VerifyResult.Checked(checked = 1, missing = 0, notChecked = 3), result)
        assertEquals(listOf("media:1"), facts.map { it.key })
        assertEquals(
            listOf(BackupStatus.DONE, BackupStatus.DONE, BackupStatus.PHONE_GONE, BackupStatus.PHONE_GONE, BackupStatus.NAS_GONE),
            statuses("media:1", "media:2", "media:3", "media:4", "media:5"),
        )
        assertEquals(DELETED_IN_APP, db.files().get("media:4")!!.lastError)
    }

    @Test
    fun `regression - swapped NAS folders are checked per source`() = runTest {
        nas.put("/photo/a.jpg", byteArrayOf(1))
        nas.put("/backup/Docs/b.pdf", byteArrayOf(1))
        backedUp("media:1", "/photo/a.jpg")
        backedUp("folder:1", "/backup/Docs/b.pdf")
        val swapped = settings.copy(photoBaseDir = "/backup", folderBaseDir = "/photo")

        assertEquals(VerifyResult.Checked(0, 0, notChecked = 2), verifier(StandardTestDispatcher(testScheduler)).verify(swapped))
        assertEquals(VerifyResult.Checked(2, 0), verifier(StandardTestDispatcher(testScheduler)).verify(settings.copy(folderBaseDir = "/backup")))
    }

    @Test
    fun `regression - files of a NAS folder that is not there or not set up are told as not checked`() = runTest {
        nas.put("/photo/a.jpg", byteArrayOf(1))
        backedUp("media:1", "/photo/a.jpg")
        backedUp("folder:1", "/backup/Docs/b.pdf")
        for (dir in listOf("/backup", "")) {
            val result = verifier(StandardTestDispatcher(testScheduler)).verify(settings.copy(folderBaseDir = dir))
            assertEquals(VerifyResult.Checked(checked = 1, missing = 0, notChecked = 1), result)
            assertEquals(listOf(BackupStatus.DONE), statuses("folder:1"))
        }
    }

    @Test
    fun `a NAS copy that is back clears the missing state`() = runTest {
        backedUp("media:1", "/photo/a.jpg", BackupStatus.NAS_GONE)
        backedUp("media:2", "/photo/b.jpg", BackupStatus.BOTH_GONE)
        nas.put("/photo/a.jpg", byteArrayOf(1))
        nas.put("/photo/b.jpg", byteArrayOf(1))

        verifier(StandardTestDispatcher(testScheduler)).verify(settings)

        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
        assertEquals(BackupStatus.PHONE_GONE, db.files().get("media:2")!!.status)
    }

    @Test
    fun `a NAS check settles rows whose NAS delete had an unknown result`() = runTest {
        for (name in listOf("back", "gone")) {
            backedUp("media:$name-1", "/photo/$name.jpg")
            backedUp("media:$name-2", "/photo/$name.jpg", BackupStatus.PHONE_GONE)
            db.files().nasCopyUnknown("/photo/$name.jpg")
        }
        nas.put("/photo/back.jpg", byteArrayOf(1))
        suspend fun row(key: String) = db.files().get("media:$key")!!.let { it.status to it.lastError }

        assertEquals(VerifyResult.Checked(checked = 4, missing = 2), verifier(StandardTestDispatcher(testScheduler)).verify(settings))

        assertEquals(BackupStatus.DONE to null, row("back-1"))
        assertEquals(BackupStatus.PHONE_GONE to null, row("back-2"))
        assertEquals(BackupStatus.NAS_GONE to GONE_ACKNOWLEDGED, row("gone-1"))
        assertEquals(BackupStatus.BOTH_GONE to GONE_ACKNOWLEDGED, row("gone-2"))
    }

    @Test
    fun `a missing copy is not found in a NAS file of another size, a recorded backup is never doubted for it`() = runTest {
        for (name in listOf("other", "gone", "indexed", "nosize", "done", "trashed")) nas.put("/photo/$name.jpg", byteArrayOf(1, 2))
        backedUp("media:other", "/photo/other.jpg", BackupStatus.NAS_GONE)
        backedUp("media:gone", "/photo/gone.jpg", BackupStatus.BOTH_GONE)
        // The phone reported another size than the upload had.
        backedUp("media:indexed", "/photo/indexed.jpg", BackupStatus.NAS_GONE)
        db.files().upsert(listOf(db.files().get("media:indexed")!!.copy(sha256 = "sha2")))
        db.contentIndex().put("sha2", "/photo/indexed.jpg", 2, null)
        // A folder provider that tells no size.
        backedUp("folder:nosize", "/photo/nosize.jpg", BackupStatus.NAS_GONE)
        db.files().upsert(listOf(db.files().get("folder:nosize")!!.copy(size = 0)))
        backedUp("media:done", "/photo/done.jpg")
        backedUp("media:trashed", "/photo/trashed.jpg", BackupStatus.PHONE_GONE)

        val (result, facts) = verifier(StandardTestDispatcher(testScheduler)).verifyWithFacts(settings.copy(folderBaseDir = "/photo"))

        assertEquals(VerifyResult.Checked(checked = 6, missing = 2), result)
        assertEquals(setOf("media:other", "media:gone"), facts.filterNot { it.present }.map { it.key }.toSet())
        suspend fun status(key: String) = db.files().get(key)!!.status
        assertEquals(BackupStatus.NAS_GONE, status("media:other"))
        assertEquals(BackupStatus.BOTH_GONE, status("media:gone"))
        assertEquals(BackupStatus.DONE, status("media:indexed"))
        assertEquals(BackupStatus.DONE, status("folder:nosize"))
        assertEquals(BackupStatus.DONE, status("media:done"))
        assertEquals(BackupStatus.PHONE_GONE, status("media:trashed"))
    }

    @Test
    fun `regression - a missing copy is not found in a NAS file recorded as the backup of another photo`() = runTest {
        // Recorded by an older app version, which left the old row as it was.
        backedUp("media:1", "/photo/a.jpg", BackupStatus.NAS_GONE)
        backedUp("media:2", "/photo/a.jpg")
        db.files().upsert(listOf(db.files().get("media:2")!!.copy(sha256 = "sha2")))
        nas.put("/photo/a.jpg", byteArrayOf(1))

        verifier(StandardTestDispatcher(testScheduler)).verify(settings)

        assertEquals(BackupStatus.NAS_GONE, db.files().get("media:1")!!.status)
        assertEquals(BackupStatus.DONE, db.files().get("media:2")!!.status)
    }

    private suspend fun scan(size: Long, modifiedAt: Long) =
        db.files().applyScan("media", listOf(ScannedFile("media:1", "media", "u", "a.jpg", "a", size, modifiedAt, 1))) { true }

    @Test
    fun `regression - an older version on the NAS is no backup of a photo edited while its NAS copy was missing`() = runTest {
        nas.put("/photo/a.jpg", byteArrayOf(1))
        for (status in listOf(BackupStatus.NAS_GONE, BackupStatus.BOTH_GONE)) {
            backedUp("media:1", "/photo/a.jpg", status)
            // Edited: another time, the same size.
            scan(size = 1, modifiedAt = 5)

            val (result, facts) = verifier(StandardTestDispatcher(testScheduler)).verifyWithFacts(settings)

            val row = db.files().get("media:1")!!
            assertEquals("$status", BackupStatus.NAS_GONE, row.status)
            assertNull(row.sha256)
            assertEquals(VerifyResult.Checked(checked = 1, missing = 1), result)
            // Still a fact, so the comparison is complete and offers to back it up again.
            assertFalse(facts.single().present)
        }
    }

    @Test
    fun `a file back unchanged while its NAS copy was missing is backed up once a NAS check finds the copy`() = runTest {
        nas.put("/photo/a.jpg", byteArrayOf(1))
        for (status in listOf(BackupStatus.NAS_GONE, BackupStatus.BOTH_GONE)) {
            backedUp("media:1", "/photo/a.jpg", status)
            scan(size = 1, modifiedAt = 1)
            verifier(StandardTestDispatcher(testScheduler)).verify(settings)
            assertEquals(BackupStatus.DONE to "sha", db.files().get("media:1")!!.let { it.status to it.sha256 })
        }
    }

    @Test
    fun `regression - a photo edited while the NAS check runs does not become backed up`() = runTest {
        backedUp("media:1", "/photo/a.jpg", BackupStatus.NAS_GONE)
        nas.put("/photo/a.jpg", byteArrayOf(1))
        connect = {
            object : RemoteFs by nas.connect() {
                override fun list(path: String) = nas.connect().list(path).also {
                    kotlinx.coroutines.runBlocking { scan(size = 1, modifiedAt = 5) }
                }
            }
        }
        verifier(StandardTestDispatcher(testScheduler)).verify(settings)
        assertEquals(BackupStatus.NAS_GONE, db.files().get("media:1")!!.status)
    }

    @Test
    fun `a row that changed while the NAS was checked is not overwritten`() = runTest {
        backedUp("media:1", "/photo/a.jpg")
        nas.put("/photo/other.jpg", byteArrayOf(1))
        connect = {
            object : RemoteFs by nas.connect() {
                override fun list(path: String) = nas.connect().list(path).also {
                    kotlinx.coroutines.runBlocking { db.files().moveRemotePath("/photo/a.jpg", "/photo/moved.jpg") }
                }
            }
        }

        verifier(StandardTestDispatcher(testScheduler)).verify(settings)

        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
        assertEquals("/photo/moved.jpg", db.files().get("media:1")!!.remotePath)
    }

    @Test
    fun `connection problems change nothing`() = runTest {
        backedUp("media:1", "/photo/a.jpg")
        connect = { throw RemoteFsException("timeout") }
        assertEquals(VerifyResult.Unreachable, verifier(StandardTestDispatcher(testScheduler)).verify(settings))
        connect = { throw AuthenticationFailedException("wrong password") }
        assertEquals(VerifyResult.NeedsUser, verifier(StandardTestDispatcher(testScheduler)).verify(settings))
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
    }

    @Test
    fun `regression - only rows outside a NAS folder that answered are told as outside, a missing folder leaves the check incomplete`() = runTest {
        nas.put("/photo/a.jpg", byteArrayOf(1))
        backedUp("media:1", "/photo/a.jpg")
        backedUp("media:2", "/old/b.jpg")
        backedUp("folder:1", "/old/c.pdf", BackupStatus.PHONE_GONE)
        suspend fun check(settings: NasSettings): Pair<Map<String, String>, Boolean> {
            val (_, facts, outside) = verifier(StandardTestDispatcher(testScheduler)).verifyWithFacts(settings)
            val evidence = NasEvidence("nas", 1, facts.associateBy { it.key }, outside)
            return outside to DifferencesIndex.completeNasCheck(db.files().checkable(), evidence)
        }

        assertEquals(mapOf("media:2" to "/old/b.jpg", "folder:1" to "/old/c.pdf") to true, check(settings.copy(folderBaseDir = "")))
        assertEquals(mapOf("media:2" to "/old/b.jpg") to false, check(settings.copy(folderBaseDir = "/notthere")))
        // Every row is outside, but the folder set now is not there.
        assertEquals(mapOf("folder:1" to "/old/c.pdf") to false, check(settings.copy(photoBaseDir = "/notthere", folderBaseDir = "")))
    }
}
