// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.GONE_ACKNOWLEDGED
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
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
        listOf(BackupFileEntity(key, "media", "u", remotePath.substringAfterLast('/'), "a", 1, 1, 1, status, "sha", remotePath)),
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

        assertEquals(VerifyResult.Checked(checked = 0, missing = 0), result)
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
        assertEquals(BackupStatus.DONE, db.files().get("folder:1")!!.status)

        nas.put("/photo/Camera/2026/03/other.jpg", byteArrayOf(1))
        connect = { object : RemoteFs by nas.connect() { override fun list(path: String) = throw RemoteFsException("timeout") } }
        assertEquals(VerifyResult.Unreachable, verifier(StandardTestDispatcher(testScheduler)).verify(settings))
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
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
}
