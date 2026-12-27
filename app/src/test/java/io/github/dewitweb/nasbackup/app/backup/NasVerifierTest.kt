// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.backup

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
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
import org.junit.Assert.assertNull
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

    private suspend fun backedUp(key: String, remotePath: String) = db.files().upsert(
        listOf(BackupFileEntity(key, "media", "u", remotePath.substringAfterLast('/'), "a", 1, 1, 1, BackupStatus.DONE, "sha", remotePath)),
    )

    private fun verifier(dispatcher: CoroutineDispatcher) = NasVerifier(db.files(), { { connect() } }, dispatcher)

    @Test
    fun `files deleted from the NAS become pending, the others stay done`() = runTest {
        backedUp("media:1", "/photo/Camera/2026/03/a.jpg")
        backedUp("media:2", "/photo/Camera/2026/03/b.jpg")
        backedUp("media:3", "/photo/Camera/2025/01/c.jpg")
        nas.put("/photo/Camera/2026/03/a.jpg", byteArrayOf(1))

        val result = verifier(StandardTestDispatcher(testScheduler)).verify(settings)

        assertEquals(VerifyResult.Checked(checked = 3, missing = 2), result)
        assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
        assertEquals(BackupStatus.PENDING, db.files().get("media:2")!!.status)
        assertNull(db.files().get("media:3")!!.remotePath)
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
