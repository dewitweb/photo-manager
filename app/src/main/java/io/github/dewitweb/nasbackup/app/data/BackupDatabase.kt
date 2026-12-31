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
import io.github.dewitweb.nasbackup.app.indexing.NasIndexDao
import io.github.dewitweb.nasbackup.app.indexing.NasIndexPending
import io.github.dewitweb.nasbackup.app.indexing.NasIndexPhysicalFile
import io.github.dewitweb.nasbackup.app.indexing.NasIndexRun
import io.github.dewitweb.nasbackup.app.indexing.NasOriginal
import io.github.dewitweb.nasbackup.app.indexing.NasOriginalLedger
import io.github.dewitweb.nasbackup.app.indexing.NasManagedUpload
import io.github.dewitweb.nasbackup.core.backup.UploadIndex
import java.util.concurrent.Callable

@Database(
    entities = [
        BackupFileEntity::class, ContentIndexEntity::class, LockEntity::class, NasDeleteIntentEntity::class,
        NasDeleteMemberEntity::class,
        NasIndexRun::class, NasIndexPending::class, NasIndexPhysicalFile::class, NasOriginal::class, NasManagedUpload::class,
        SharedCopyEntity::class,
    ],
    version = 6,
    exportSchema = true,
    autoMigrations = [
        AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3, spec = BackupDatabase.Migration2To3::class),
        AutoMigration(from = 3, to = 4), AutoMigration(from = 4, to = 5),
        AutoMigration(from = 5, to = 6),
    ],
)
abstract class BackupDatabase : RoomDatabase() {
    abstract fun files(): BackupFileDao
    abstract fun contentIndex(): ContentIndexDao
    abstract fun locks(): LockDao
    abstract fun imports(): ImportDao
    abstract fun nasDeletes(): NasDeleteDao
    abstract fun nasIndex(): NasIndexDao
    abstract fun nasOriginals(): NasOriginalLedger
    abstract fun sharedCopies(): SharedCopyDao

    /** The opened database the per-connection setting was made on; a reopened one gets it again. */
    @Volatile
    private var fullSynchronousOn: SupportSQLiteDatabase? = null

    /**
     * Asks for synchronous=FULL before a durable transaction; see [setFullSynchronous]. SQLite does not allow changing it
     * inside a transaction, so call it before one; [runDurableTransaction] reads it back inside, and only that decides.
     */
    internal fun requireFullSynchronous() {
        fullSynchronousOn = setFullSynchronous(openHelper.writableDatabase, fullSynchronousOn)
    }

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
        // WAL explicitly: AUTOMATIC picks TRUNCATE on low-RAM devices, and the SENT barrier requires WAL with FULL.
        fun create(context: Context): BackupDatabase =
            Room.databaseBuilder(context, BackupDatabase::class.java, "backup.db")
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .build()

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

/** The durable commit could not be set up or confirmed; nothing of the transaction is kept. */
class DurabilityException(message: String) : IllegalStateException(message)

internal const val FULL_SYNCHRONOUS_SQL = "PRAGMA synchronous = FULL"

/**
 * With per-connection SQL (androidx offers it from API 30) FULL is set on every connection, also on those the pool opens
 * later, so it is made once per opened database [sqlite] ([setOn]: the one it was made on). Without it, it is only a hint: execSQL may run on a
 * reader connection, so it is made before every durable transaction and never remembered. Returns the new [setOn].
 */
internal fun setFullSynchronous(sqlite: SupportSQLiteDatabase, setOn: SupportSQLiteDatabase?): SupportSQLiteDatabase? {
    if (!sqlite.isExecPerConnectionSQLSupported) {
        sqlite.execSQL(FULL_SYNCHRONOUS_SQL)
        return null
    }
    if (setOn !== sqlite) sqlite.execPerConnectionSQL(FULL_SYNCHRONOUS_SQL, null)
    return sqlite
}

/**
 * Runs [block] as the outermost write transaction, blocking on the calling thread, and returns only after its commit is
 * on disk: WAL with synchronous FULL syncs the log at COMMIT. [prepare] sets FULL before the transaction; after [block]
 * the same transaction must still be open with synchronous FULL or EXTRA and journal mode WAL, else it is rolled back.
 * Never call it inside a transaction or from a coroutine transaction: it refuses.
 */
fun <T> BackupDatabase.runDurableTransaction(
    prepare: (BackupDatabase) -> Unit = { it.requireFullSynchronous() },
    block: () -> T,
): T {
    if (inTransaction()) throw DurabilityException("Already in a transaction")
    prepare(this)
    return runInTransaction(
        Callable {
            val result = block()
            val sqlite = openHelper.writableDatabase
            if (!inTransaction()) throw DurabilityException("Not in the transaction")
            val sync = sqlite.query("PRAGMA synchronous").use { if (it.moveToFirst()) it.getInt(0) else -1 }
            if (sync != SYNCHRONOUS_FULL && sync != SYNCHRONOUS_EXTRA) throw DurabilityException("synchronous is $sync")
            val journal = sqlite.query("PRAGMA journal_mode").use { if (it.moveToFirst()) it.getString(0) else null }
            if (!"wal".equals(journal, ignoreCase = true)) throw DurabilityException("journal_mode is $journal")
            result
        },
    )
}

private const val SYNCHRONOUS_FULL = 2
private const val SYNCHRONOUS_EXTRA = 3
