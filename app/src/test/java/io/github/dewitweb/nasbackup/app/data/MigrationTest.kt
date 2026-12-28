// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.data

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), BackupDatabase::class.java)

    @Test
    fun `regression - upgrading from version 1 keeps the backup state and adds locks`() = runTest {
        helper.createDatabase(DB, 1).use { db ->
            db.execSQL(
                "INSERT INTO backup_files (`key`, source, uri, name, relative_path, size, modified_at, captured_at, status, attempts) " +
                    "VALUES ('media:1', 'media', 'content://1', 'a.jpg', 'DCIM/a.jpg', 1, 1, 1, 'DONE', 0)",
            )
        }
        helper.runMigrationsAndValidate(DB, 2, true).close()

        val db = Room.databaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java, DB)
            .allowMainThreadQueries().build()
        try {
            assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
            db.locks().lock(LockEntity(LockScope.PHONE, "media:1"))
            assertEquals(listOf("media:1"), db.locks().locked(LockScope.PHONE).first())
        } finally {
            db.close()
        }
    }

    @Test
    fun `regression - upgrading from version 2 fills the capture dates of the content index`() = runTest {
        helper.createDatabase(DB, 2).use { db ->
            db.execSQL(
                "INSERT INTO backup_files (`key`, source, uri, name, relative_path, size, modified_at, captured_at, status, sha256, remote_path, attempts) " +
                    "VALUES ('media:1', 'media', 'content://1', 'a.jpg', 'DCIM/a.jpg', 1, 1, 1234, 'DONE', 'abc', '/p/a.jpg', 0)",
            )
            db.execSQL("INSERT INTO content_index (sha256, remote_path, size) VALUES ('abc', '/p/a.jpg', 1)")
            db.execSQL("INSERT INTO content_index (sha256, remote_path, size) VALUES ('def', '/p/restored.jpg', 1)")
        }
        helper.runMigrationsAndValidate(DB, 3, true).use { db ->
            db.query("SELECT name FROM sqlite_master WHERE type = 'index' AND name = 'tmp_backup_files_sha'").use {
                assertEquals(0, it.count)
            }
        }

        val db = Room.databaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java, DB)
            .allowMainThreadQueries().build()
        try {
            assertEquals(1234L, db.contentIndex().find("abc")!!.capturedAt)
            assertEquals(null, db.contentIndex().find("def")!!.capturedAt)
            assertEquals("/p/a.jpg", db.files().get("media:1")!!.remotePath)
        } finally {
            db.close()
        }
    }

    @Test
    fun `locks are kept per scope`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            db.locks().lock(LockEntity(LockScope.NAS, "/p/a.jpg"))
            db.locks().lock(LockEntity(LockScope.NAS, "/p/a.jpg"))
            assertEquals(true, db.locks().isLocked(LockScope.NAS, "/p/a.jpg"))
            assertEquals(false, db.locks().isLocked(LockScope.PHONE, "/p/a.jpg"))
            db.locks().unlock(LockScope.NAS, "/p/a.jpg")
            assertEquals(emptyList<String>(), db.locks().locked(LockScope.NAS).first())
        } finally {
            db.close()
        }
    }

    @Test
    fun `regression - upgrading from version 3 keeps the backup state and adds an empty NAS delete queue`() = runTest {
        helper.createDatabase(DB, 3).use { db ->
            db.execSQL(
                "INSERT INTO backup_files (`key`, source, uri, name, relative_path, size, modified_at, captured_at, status, sha256, remote_path, attempts) " +
                    "VALUES ('media:1', 'media', 'content://1', 'a.jpg', 'DCIM/a.jpg', 1, 1, 1, 'DONE', 'abc', '/p/a.jpg', 0)",
            )
        }
        helper.runMigrationsAndValidate(DB, 4, true).use { db ->
            db.query("SELECT COUNT(*) FROM nas_delete_intents").use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }
        }
        val db = Room.databaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java, DB)
            .allowMainThreadQueries().build()
        try {
            assertEquals(BackupStatus.DONE, db.files().get("media:1")!!.status)
            assertEquals(emptyList<NasDeleteIntentEntity>(), db.nasDeletes().observeIntents("any").first())
        } finally {
            db.close()
        }
    }

    private companion object {
        const val DB = "migration-test.db"
    }
}
