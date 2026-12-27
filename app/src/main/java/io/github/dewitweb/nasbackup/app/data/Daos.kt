// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** A local file as found by a scan. */
data class ScannedFile(
    val key: String,
    val source: String,
    val uri: String,
    val name: String,
    val relativePath: String,
    val size: Long,
    val modifiedAt: Long,
    val capturedAt: Long,
)

@Dao
interface BackupFileDao {
    @Query("SELECT * FROM backup_files WHERE `key` = :key")
    suspend fun get(key: String): BackupFileEntity?

    @Query("SELECT * FROM backup_files WHERE source = :source")
    suspend fun bySource(source: String): List<BackupFileEntity>

    @Query("SELECT * FROM backup_files WHERE status IN ('PENDING', 'FAILED') ORDER BY captured_at DESC")
    suspend fun pending(): List<BackupFileEntity>

    @Query("SELECT status, COUNT(*) AS count FROM backup_files GROUP BY status")
    fun statusCounts(): Flow<List<StatusCount>>

    @Query("SELECT * FROM backup_files WHERE status = 'FAILED' ORDER BY captured_at DESC")
    fun failed(): Flow<List<BackupFileEntity>>

    @Query("SELECT `key`, status FROM backup_files WHERE source = :source")
    fun statuses(source: String): Flow<List<KeyStatus>>

    @Upsert
    suspend fun upsert(files: List<BackupFileEntity>)

    @Query("DELETE FROM backup_files WHERE `key` IN (:keys)")
    suspend fun delete(keys: List<String>)

    /** Blocking on purpose: called from the upload thread while a backup runs. */
    @Query("UPDATE backup_files SET status = 'DONE', sha256 = :sha256, remote_path = :remotePath, last_error = NULL, attempts = 0, backed_up_at = :at WHERE `key` = :key")
    fun markDone(key: String, sha256: String, remotePath: String, at: Long)

    /** Blocking on purpose: called from the upload thread while a backup runs. */
    @Query("UPDATE backup_files SET status = 'FAILED', attempts = attempts + 1, last_error = :error WHERE `key` = :key")
    fun markFailed(key: String, error: String)

    @Query("UPDATE backup_files SET status = 'PENDING', attempts = 0, last_error = NULL WHERE status = 'FAILED'")
    suspend fun retryFailed()

    @Query("SELECT * FROM backup_files WHERE source = :source AND status = 'DONE' AND remote_path IS NOT NULL")
    suspend fun done(source: String): List<BackupFileEntity>

    @Query("SELECT * FROM backup_files WHERE status = 'DONE' AND remote_path IS NOT NULL")
    suspend fun allDone(): List<BackupFileEntity>

    @Query("SELECT * FROM backup_files WHERE remote_path = :remotePath")
    suspend fun byRemotePath(remotePath: String): List<BackupFileEntity>

    /** Content URIs of local files backed up to [remotePath] (used to see whether a NAS file is still on the phone). */
    @Query("SELECT uri FROM backup_files WHERE remote_path = :remotePath")
    suspend fun urisFor(remotePath: String): List<String>

    @Query("UPDATE backup_files SET remote_path = :remotePath WHERE `key` = :key")
    suspend fun updateRemotePath(key: String, remotePath: String)

    /** The NAS copy is gone: back the file up again. */
    @Query("UPDATE backup_files SET status = 'PENDING', remote_path = NULL, attempts = 0, last_error = NULL WHERE `key` = :key")
    suspend fun markPending(key: String)

    /** The user deleted the NAS copy and keeps the file on the phone only: do not back it up again. */
    @Query("UPDATE backup_files SET status = 'EXCLUDED', remote_path = NULL, attempts = 0, last_error = NULL WHERE `key` = :key")
    suspend fun markExcluded(key: String)

    /**
     * Reconciles a full scan of [source] with the database:
     * new files and files whose size or modification time changed become PENDING; files no longer present
     * locally are forgotten (their NAS copy is kept, this is a backup). Unchanged files keep their state,
     * and EXCLUDED files stay EXCLUDED even when they changed.
     * Returns the number of files that need a backup after the scan.
     */
    @Transaction
    suspend fun applyScan(source: String, scanned: List<ScannedFile>): Int {
        val known = bySource(source).associateBy { it.key }
        val changed = scanned.mapNotNull { file ->
            val old = known[file.key]
            when {
                old == null -> file.toEntity()
                old.size != file.size || old.modifiedAt != file.modifiedAt ->
                    if (old.status == BackupStatus.EXCLUDED) {
                        old.copy(uri = file.uri, name = file.name, relativePath = file.relativePath, size = file.size, modifiedAt = file.modifiedAt, capturedAt = file.capturedAt)
                    } else {
                        file.toEntity()
                    }
                old.name != file.name || old.relativePath != file.relativePath || old.capturedAt != file.capturedAt || old.uri != file.uri ->
                    old.copy(uri = file.uri, name = file.name, relativePath = file.relativePath, capturedAt = file.capturedAt)
                else -> null
            }
        }
        upsert(changed)
        val present = scanned.mapTo(HashSet()) { it.key }
        known.keys.filterNot(present::contains).chunked(MAX_SQL_ARGS).forEach { delete(it) }
        return countNotDone(source)
    }

    @Query("SELECT COUNT(*) FROM backup_files WHERE source = :source AND status IN ('PENDING', 'FAILED')")
    suspend fun countNotDone(source: String): Int
}

private const val MAX_SQL_ARGS = 500

/** [ContentIndexDao.datesFor] binds the paths twice; stay below SQLite's limit of 999 arguments. */
private const val MAX_DATE_PATHS = 400

private fun ScannedFile.toEntity() = BackupFileEntity(
    key = key, source = source, uri = uri, name = name, relativePath = relativePath,
    size = size, modifiedAt = modifiedAt, capturedAt = capturedAt,
)

@Dao
interface ContentIndexDao {
    @Query("SELECT * FROM content_index WHERE sha256 = :sha256")
    fun find(sha256: String): ContentIndexEntity?

    /** Upsert that never changes a known capture date: [capturedAt] is only stored when none is known yet. */
    @Query(
        "INSERT INTO content_index (sha256, remote_path, size, captured_at) VALUES (:sha256, :remotePath, :size, :capturedAt) " +
            "ON CONFLICT(sha256) DO UPDATE SET remote_path = excluded.remote_path, size = excluded.size, " +
            "captured_at = COALESCE(captured_at, excluded.captured_at)",
    )
    fun put(sha256: String, remotePath: String, size: Long, capturedAt: Long?)

    fun put(entry: ContentIndexEntity) = put(entry.sha256, entry.remotePath, entry.size, entry.capturedAt)

    @Query(
        "SELECT remote_path AS path, captured_at AS capturedAt, 0 AS priority FROM content_index " +
            "WHERE remote_path IN (:paths) AND captured_at IS NOT NULL " +
            "UNION ALL SELECT remote_path AS path, captured_at AS capturedAt, 1 AS priority FROM backup_files WHERE remote_path IN (:paths)",
    )
    suspend fun datesFor(paths: List<String>): List<PathDate>

    /** Capture dates of the NAS files at [paths]: from the content index, else from the backed-up phone files. */
    suspend fun capturedAt(paths: List<String>): Map<String, Long> =
        paths.distinct().chunked(MAX_DATE_PATHS).flatMap { datesFor(it) }
            .sortedBy { it.priority }
            .distinctBy { it.path }
            .associate { it.path to it.capturedAt }

    /** Capture date known for the content [sha256], else for the NAS file at [remotePath] ([capturedAt]). */
    suspend fun knownCapturedAt(sha256: String, remotePath: String): Long? =
        find(sha256)?.capturedAt ?: capturedAt(listOf(remotePath))[remotePath]

    @Query("DELETE FROM content_index WHERE remote_path = :remotePath")
    fun deleteByPath(remotePath: String)
}

@Dao
interface LockDao {
    @Query("SELECT id FROM locks WHERE scope = :scope")
    fun locked(scope: LockScope): Flow<List<String>>

    @Query("SELECT EXISTS(SELECT 1 FROM locks WHERE scope = :scope AND id = :id)")
    suspend fun isLocked(scope: LockScope, id: String): Boolean

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun lock(lock: LockEntity)

    @Query("DELETE FROM locks WHERE scope = :scope AND id = :id")
    suspend fun unlock(scope: LockScope, id: String)

    /** Keeps a lock when its file moved, e.g. a NAS file relocated to a new folder layout. */
    @Query("UPDATE OR REPLACE locks SET id = :to WHERE scope = :scope AND id = :from")
    suspend fun move(scope: LockScope, from: String, to: String)
}
