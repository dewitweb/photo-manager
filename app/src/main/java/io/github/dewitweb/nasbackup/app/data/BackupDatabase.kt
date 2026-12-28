// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.data

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.AutoMigrationSpec
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.dewitweb.nasbackup.core.backup.UploadIndex

@Database(
    entities = [BackupFileEntity::class, ContentIndexEntity::class, LockEntity::class],
    version = 3,
    exportSchema = true,
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3, spec = BackupDatabase.Migration2To3::class)],
)
abstract class BackupDatabase : RoomDatabase() {
    abstract fun files(): BackupFileDao
    abstract fun contentIndex(): ContentIndexDao
    abstract fun locks(): LockDao
    abstract fun imports(): ImportDao

    /** Fills the new capture dates of the content index from the backed-up phone files. */
    class Migration2To3 : AutoMigrationSpec {
        override fun onPostMigrate(db: SupportSQLiteDatabase) {
            // Without an index on sha256 the lookup per row makes this quadratic; dropped so the schema stays as exported.
            db.execSQL("CREATE INDEX IF NOT EXISTS tmp_backup_files_sha ON backup_files(sha256)")
            db.execSQL(
                "UPDATE content_index SET captured_at = " +
                    "(SELECT captured_at FROM backup_files b WHERE b.sha256 = content_index.sha256 LIMIT 1)",
            )
            db.execSQL("DROP INDEX tmp_backup_files_sha")
        }
    }

    companion object {
        fun create(context: Context): BackupDatabase =
            Room.databaseBuilder(context, BackupDatabase::class.java, "backup.db").build()

        /** A separate database file (e.g. an imported backup), migrated like the live database and never wiped. */
        fun openCopy(context: Context, file: java.io.File): BackupDatabase =
            Room.databaseBuilder(context, BackupDatabase::class.java, file.absolutePath).build()
    }
}

/** [UploadIndex] backed by Room. Blocking: only call from a background thread (the upload engine does). */
class RoomUploadIndex(private val dao: ContentIndexDao) : UploadIndex {
    override fun findPath(sha256: String): String? = dao.find(sha256)?.remotePath

    override fun record(sha256: String, remotePath: String, size: Long, capturedAt: Long?) =
        dao.put(sha256, remotePath, size, capturedAt)
}
