// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/** Key prefix of rows taken over from an imported database backup; they never collide with keys of this phone. */
const val IMPORTED_PREFIX = "imported:"

/**
 * [BackupFileEntity.lastError] of an imported row that is not compared with this phone's files yet. It is not shown as
 * missing and it holds back uploads of files of the same size until the comparison is done.
 */
const val IMPORT_UNSETTLED = "import-unsettled"

/** A waiting phone file with the name and size of an imported exclusion without content hash ([importedKey]). */
data class UnmatchedExclusion(
    @Embedded val phone: BackupFileEntity,
    @ColumnInfo(name = "imported_key") val importedKey: String,
)

/** Database access for importing a database backup; see the `dbbackup` package. Live rows always win. */
@Dao
interface ImportDao {
    /** Not the hash a waiting row keeps of its older NAS copy ([hasOlderCopy]). */
    @Query("SELECT sha256 FROM backup_files WHERE sha256 IS NOT NULL AND NOT (status IN ('PENDING', 'FAILED') AND remote_path IS NOT NULL)")
    suspend fun knownSha256(): List<String>

    @Query("SELECT * FROM backup_files")
    suspend fun allFiles(): List<BackupFileEntity>

    @Query("SELECT * FROM backup_files")
    fun observeFiles(): Flow<List<BackupFileEntity>>

    @Query("SELECT * FROM content_index")
    suspend fun allIndex(): List<ContentIndexEntity>

    @Query("SELECT * FROM content_index")
    fun observeIndex(): Flow<List<ContentIndexEntity>>

    @Query("SELECT * FROM locks")
    suspend fun allLocks(): List<LockEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertFiles(rows: List<BackupFileEntity>): List<Long>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIndex(rows: List<ContentIndexEntity>): List<Long>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertLocks(rows: List<LockEntity>): List<Long>

    @Query("SELECT * FROM backup_files WHERE `key` LIKE '$IMPORTED_PREFIX%' AND last_error = '$IMPORT_UNSETTLED'")
    suspend fun unsettled(): List<BackupFileEntity>

    @Query("SELECT COUNT(*) FROM backup_files WHERE `key` LIKE '$IMPORTED_PREFIX%' AND last_error = '$IMPORT_UNSETTLED'")
    fun unsettledCount(): Flow<Int>

    /** The storage volumes of this phone's known photos/videos, from their URIs (`content://media/<volume>/...`). */
    @Query(
        "SELECT DISTINCT substr(uri, 17, instr(substr(uri, 17), '/') - 1) FROM backup_files " +
            "WHERE source = 'media' AND uri LIKE 'content://media/%/%'",
    )
    suspend fun liveVolumes(): List<String>

    /** The imported rows were compared: they show as missing from now on. */
    @Query("UPDATE backup_files SET last_error = NULL WHERE `key` IN (:keys) AND last_error = '$IMPORT_UNSETTLED'")
    suspend fun settle(keys: List<String>)

    /** Imported rows gone from both the phone and the NAS: nothing is left to restore or back up. */
    @Query("DELETE FROM backup_files WHERE `key` IN (:keys) AND `key` LIKE '$IMPORTED_PREFIX%' AND status = 'BOTH_GONE'")
    suspend fun deleteGoneFromBoth(keys: List<String>): Int

    @Query("SELECT * FROM backup_files WHERE `key` LIKE '$IMPORTED_PREFIX%' AND status = 'EXCLUDED'")
    suspend fun importedExclusions(): List<BackupFileEntity>

    /** Photos/videos of this phone without a known content that wait for a backup. */
    @Query(
        "SELECT * FROM backup_files WHERE source = 'media' AND `key` NOT LIKE '$IMPORTED_PREFIX%' AND sha256 IS NULL " +
            "AND status IN ('PENDING', 'FAILED')",
    )
    suspend fun waitingWithoutHash(): List<BackupFileEntity>

    /**
     * Compare-and-set: the waiting file [key], unchanged since it was hashed, keeps the user's choice from the imported
     * backup not to back it up.
     */
    @Query(
        "UPDATE backup_files SET status = 'EXCLUDED', sha256 = :sha256, remote_path = NULL, attempts = 0, last_error = NULL " +
            "WHERE `key` = :key AND status IN ('PENDING', 'FAILED') AND sha256 IS NULL AND size = :size AND modified_at = :modifiedAt",
    )
    suspend fun exclude(key: String, sha256: String?, size: Long, modifiedAt: Long): Int

    /**
     * Waiting phone files that may be excluded files from an imported backup, waiting for the user's choice. Built from
     * the stored rows, so the choice survives a restart and files found by a later scan are added.
     */
    @Query(UNMATCHED)
    fun unmatchedFlow(): Flow<List<UnmatchedExclusion>>

    @Query(UNMATCHED)
    suspend fun unmatched(): List<UnmatchedExclusion>

    @Query("DELETE FROM backup_files WHERE `key` IN (:keys) AND `key` LIKE '$IMPORTED_PREFIX%'")
    suspend fun deleteImported(keys: List<String>)
}

private const val UNMATCHED =
    "SELECT live.*, imp.`key` AS imported_key FROM backup_files AS live JOIN backup_files AS imp " +
        "ON imp.`key` LIKE '$IMPORTED_PREFIX%' AND imp.status = 'EXCLUDED' AND imp.sha256 IS NULL " +
        "AND imp.name = live.name AND imp.size = live.size " +
        "WHERE live.source = 'media' AND live.`key` NOT LIKE '$IMPORTED_PREFIX%' AND live.sha256 IS NULL " +
        "AND live.status IN ('PENDING', 'FAILED') ORDER BY live.name"
