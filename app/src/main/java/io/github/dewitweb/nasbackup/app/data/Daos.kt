// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

/**
 * The gone rows to list and count. Not a file the app trashed itself ([DELETED_IN_APP]) while its NAS copy is there, and not
 * a file gone from both once the user saw that: nothing can be done about it.
 */
private const val LISTED = "NOT (status = 'PHONE_GONE' AND last_error IS '$DELETED_IN_APP') AND NOT (status = 'BOTH_GONE' " +
    "AND (last_error IS '$GONE_ACKNOWLEDGED' OR last_error IS '$DELETED_IN_APP_ACKNOWLEDGED'))"

@Dao
interface BackupFileDao {
    @Query("SELECT * FROM backup_files WHERE `key` = :key")
    suspend fun get(key: String): BackupFileEntity?

    @Query("SELECT * FROM backup_files WHERE source = :source")
    suspend fun bySource(source: String): List<BackupFileEntity>

    @Query("SELECT * FROM backup_files WHERE status IN ('PENDING', 'FAILED') ORDER BY captured_at DESC")
    suspend fun pending(): List<BackupFileEntity>

    /**
     * Missing files count only while they are [LISTED]. Counted per NAS folder (the rtrim leaves the path up to its last slash), so the caller can tell which are in the folder set up now.
     */
    @Query(
        "SELECT status, source, MIN(remote_path) AS remotePath, COUNT(*) AS count FROM backup_files " +
            "WHERE $LISTED " +
            "GROUP BY status, source, rtrim(remote_path, replace(remote_path, '/', ''))",
    )
    fun statusCounts(): Flow<List<StatusCount>>

    @Query("SELECT * FROM backup_files WHERE status = 'FAILED' ORDER BY captured_at DESC")
    fun failed(): Flow<List<BackupFileEntity>>

    /** Phone files on the phone without a known NAS copy: waiting, failed or gone from the NAS. */
    @Query("SELECT * FROM backup_files WHERE source = :source AND status IN ('PENDING', 'FAILED', 'NAS_GONE')")
    fun withoutBackup(source: String): Flow<List<BackupFileEntity>>

    /** Phone files on the phone with a NAS copy, in the NAS folder set up now or in an earlier one. */
    @Query("SELECT * FROM backup_files WHERE source = :source AND status = 'DONE'")
    fun backedUp(source: String): Flow<List<BackupFileEntity>>

    @Query("SELECT `key`, status, remote_path AS remotePath FROM backup_files WHERE source = :source")
    fun statuses(source: String): Flow<List<KeyStatus>>

    @Upsert
    suspend fun upsert(files: List<BackupFileEntity>)

    @Query("DELETE FROM backup_files WHERE `key` IN (:keys)")
    suspend fun delete(keys: List<String>)

    /** Only a file that is waiting for its backup becomes DONE: a row that changed status meanwhile is left alone. */
    @Query(
        "UPDATE backup_files SET status = 'DONE', sha256 = :sha256, remote_path = :remotePath, last_error = NULL, attempts = 0, " +
            "backed_up_at = :at WHERE `key` = :key AND status IN ('PENDING', 'FAILED')",
    )
    fun setDone(key: String, sha256: String, remotePath: String, at: Long): Int

    /**
     * Files that were missing from the phone are resolved when the same content is safe on the phone and the NAS again:
     * their phone locks go to [key], the file with that content. Only rows of the source of [key]: a file in a chosen
     * folder does not replace a missing photo, and the gallery could not unlock it. Blocking, like [markDone]; call in its
     * transaction.
     */
    fun resolvePhoneGone(sha256: String, key: String) {
        takePhoneLocks(sha256, key)
        deletePhoneGone(sha256, key)
    }

    /** A file the app trashed itself ([DELETED_IN_APP]) hands over no lock: an own delete never locks another photo. */
    @Query(
        "UPDATE OR REPLACE locks SET id = :key WHERE scope = 'PHONE' AND id IN (SELECT `key` FROM backup_files " +
            "WHERE sha256 = :sha256 AND `key` != :key AND status IN ('PHONE_GONE', 'BOTH_GONE') AND last_error IS NOT '$DELETED_IN_APP' " +
            "AND last_error IS NOT '$DELETED_IN_APP_ACKNOWLEDGED' AND source = (SELECT source FROM backup_files WHERE `key` = :key))",
    )
    fun takePhoneLocks(sha256: String, key: String)

    @Query(
        "DELETE FROM backup_files WHERE sha256 = :sha256 AND `key` != :key AND status IN ('PHONE_GONE', 'BOTH_GONE') " +
            "AND source = (SELECT source FROM backup_files WHERE `key` = :key)",
    )
    fun deletePhoneGone(sha256: String, key: String)

    /** Blocking on purpose: called from the upload thread while a backup runs. */
    @Transaction
    fun markDone(key: String, sha256: String, remotePath: String, at: Long) {
        if (setDone(key, sha256, remotePath, at) > 0) resolvePhoneGone(sha256, key)
        disproveOthers(remotePath, sha256)
    }

    @Query(
        "UPDATE backup_files SET sha256 = :sha256, remote_path = :to, last_error = NULL, attempts = 0, backed_up_at = :at " +
            "WHERE `key` = :key AND status = 'DONE' AND remote_path = :from",
    )
    fun setCopied(key: String, from: String, sha256: String, to: String, at: Long): Int

    /** The NAS file [to] is locked too when [from] is; the lock on [from] stays, its file is still there. */
    @Query("INSERT OR IGNORE INTO locks (scope, id) SELECT scope, :to FROM locks WHERE scope = 'NAS' AND id = :from")
    fun copyNasLock(from: String, to: String)

    /**
     * Like [markDone] for a file that was already backed up to [from], in an earlier NAS folder, and is now at [to] too.
     * A row that is no longer DONE at [from] is left alone. Blocking, like [markDone].
     */
    @Transaction
    fun markCopied(key: String, from: String, sha256: String, to: String, at: Long) {
        if (setCopied(key, from, sha256, to, at) > 0) {
            resolvePhoneGone(sha256, key)
            copyNasLock(from, to)
        }
        disproveOthers(to, sha256)
    }

    /**
     * The NAS file [remotePath] is known to hold the content [sha256] now, so it is no backup of other content recorded
     * there. Those rows become NAS_GONE or BOTH_GONE and lose their hash and NAS path: a NAS check compares names, and
     * would take the file for theirs. A waiting row loses the evidence of its older copy ([hasOlderCopy]) and keeps waiting.
     * Rows with the same content stay. Every method that ties a row to a NAS path calls it in the same transaction.
     * Blocking, like [markDone].
     */
    @Query(
        "UPDATE backup_files SET status = CASE WHEN status IN ('PHONE_GONE', 'BOTH_GONE') THEN 'BOTH_GONE' " +
            "WHEN status IN ('PENDING', 'FAILED') THEN status ELSE 'NAS_GONE' END, " +
            "last_error = CASE WHEN status IN ('NAS_GONE', 'BOTH_GONE', 'PENDING', 'FAILED') OR last_error IN ('$IMPORT_UNSETTLED', '$DELETED_IN_APP') " +
            "THEN last_error ELSE NULL END, sha256 = NULL, remote_path = NULL " +
            "WHERE remote_path = :remotePath AND sha256 IS NOT :sha256 AND status != 'EXCLUDED'",
    )
    fun disproveOthers(remotePath: String, sha256: String)

    /** Whether no other row than [key], whatever its status, has [remotePath]. Blocking, like [markDone]. */
    @Query("SELECT NOT EXISTS(SELECT 1 FROM backup_files WHERE remote_path = :remotePath AND `key` != :key)")
    fun isOnlyAt(remotePath: String, key: String): Boolean

    /** Blocking on purpose: called from the upload thread while a backup runs. */
    @Query("UPDATE backup_files SET status = 'FAILED', attempts = attempts + 1, last_error = :error WHERE `key` = :key AND status IN ('PENDING', 'FAILED')")
    fun markFailed(key: String, error: String)

    @Query("UPDATE backup_files SET status = 'PENDING', attempts = 0, last_error = NULL WHERE status = 'FAILED'")
    suspend fun retryFailed()

    @Query("SELECT * FROM backup_files WHERE source = :source AND status = 'DONE' AND remote_path IS NOT NULL")
    suspend fun done(source: String): List<BackupFileEntity>

    /** Rows whose NAS copy the NAS check looks for: backed up, or with a known NAS path while something is missing. */
    @Query("SELECT * FROM backup_files WHERE status IN ('DONE', 'PHONE_GONE', 'NAS_GONE', 'BOTH_GONE') AND remote_path IS NOT NULL")
    suspend fun checkable(): List<BackupFileEntity>

    /** The size of the content [sha256] as it was uploaded or found on the NAS; null when the content index does not know it. */
    @Query("SELECT size FROM content_index WHERE sha256 = :sha256")
    suspend fun indexedSize(sha256: String): Long?

    /**
     * Compare-and-set for the NAS check: changes [key] from [from] to [to] only when its status and NAS path are still
     * the ones that were checked. A new gone status starts a new warning, except for an imported row not compared with
     * the phone yet ([IMPORT_UNSETTLED]) and a file the app trashed itself ([DELETED_IN_APP]): their marker stays, so a NAS
     * copy that is missing and back later never makes the own delete look like one by another app. Without a content hash,
     * also one a scan cleared meanwhile, no NAS copy counts as found ([applyScan]). Returns whether the row changed.
     * [DELETED_IN_APP_ACKNOWLEDGED] becomes [DELETED_IN_APP] again, so the next loss of the NAS copy is shown again.
     */
    @Query(
        "UPDATE backup_files SET status = :to, " +
            "last_error = CASE WHEN last_error IN ('$IMPORT_UNSETTLED', '$DELETED_IN_APP') THEN last_error " +
            "WHEN last_error = '$DELETED_IN_APP_ACKNOWLEDGED' THEN '$DELETED_IN_APP' ELSE NULL END " +
            "WHERE `key` = :key AND status = :from AND remote_path = :remotePath " +
            "AND (sha256 IS NOT NULL OR :to NOT IN ('DONE', 'PHONE_GONE'))",
    )
    suspend fun transition(key: String, from: BackupStatus, to: BackupStatus, remotePath: String): Int

    /**
     * A remove of the NAS file [remotePath] was sent, but its result is not known: no row may prove a backup with it until
     * a NAS check finds it again ([transition]). The user knows of the delete, so the rows count as already shown; a
     * [DELETED_IN_APP] or [IMPORT_UNSETTLED] marker, which also keeps a row out of the warning, stays.
     */
    @Query(
        "UPDATE backup_files SET status = CASE status WHEN 'DONE' THEN 'NAS_GONE' ELSE 'BOTH_GONE' END, " +
            "last_error = CASE WHEN last_error IN ('$IMPORT_UNSETTLED', '$DELETED_IN_APP') THEN last_error ELSE '$GONE_ACKNOWLEDGED' END " +
            "WHERE remote_path = :remotePath AND status IN ('DONE', 'PHONE_GONE')",
    )
    suspend fun nasCopyUnknown(remotePath: String)

    /**
     * All files missing on the phone, the NAS or both that are [LISTED]; [GONE_ACKNOWLEDGED] rows were already shown. A file
     * the app trashed itself ([DELETED_IN_APP]) is listed only when its NAS copy is missing too (BOTH_GONE), as evidence of
     * that loss, until the user saw it; its marker keeps it out of the new-file warning.
     */
    @Query(
        "SELECT * FROM backup_files WHERE status IN ('PHONE_GONE', 'NAS_GONE', 'BOTH_GONE') " +
            "AND $LISTED ORDER BY captured_at DESC",
    )
    fun gone(): Flow<List<BackupFileEntity>>

    /** Files on the phone whose NAS copy is missing, also when the user saw that already. */
    @Query("SELECT * FROM backup_files WHERE status = 'NAS_GONE'")
    suspend fun missingOnNas(): List<BackupFileEntity>

    /** The current rows of [keys] (at most 500), e.g. the items of one missing-file group; a forgotten key has no row. */
    @Query("SELECT * FROM backup_files WHERE `key` IN (:keys)")
    fun observe(keys: List<String>): Flow<List<BackupFileEntity>>

    /** Whether a phone file with this content is backed up to the NAS file [remotePath] now, e.g. after it was restored. */
    @Query("SELECT EXISTS(SELECT 1 FROM backup_files WHERE sha256 = :sha256 AND remote_path = :remotePath AND status = 'DONE')")
    suspend fun hasDoneAt(sha256: String, remotePath: String): Boolean

    /** The other files than [key] with this content that are backed up, e.g. after the row of a duplicate was resolved. */
    @Query("SELECT * FROM backup_files WHERE sha256 = :sha256 AND `key` != :key AND status = 'DONE' AND remote_path IS NOT NULL")
    suspend fun otherDone(sha256: String, key: String): List<BackupFileEntity>

    /** Files missing on the phone that the user was not told about yet. */
    @Query("SELECT COUNT(*) FROM backup_files WHERE status = 'PHONE_GONE' AND last_error IS NULL")
    suspend fun countNewPhoneGone(): Int

    @Query(
        "SELECT * FROM backup_files WHERE status IN ('DONE', 'PHONE_GONE') AND sha256 IN " +
            "(SELECT sha256 FROM backup_files WHERE status = 'PHONE_GONE')",
    )
    suspend fun sameContentAsPhoneGone(): List<BackupFileEntity>

    /**
     * Content that is still on the phone and backed up under another row of the same source is not missing. [inNasRoot]
     * tells whether the NAS copy of a row is in the NAS folder set up now: a row whose copy is there is never forgotten for
     * a backup in an earlier folder only. Call in the transaction of the change that made it necessary.
     * The phone lock of a forgotten row goes to the row that made it safe to forget; when there are more, to one that is
     * locked already, else to the one with the smallest key. Not for a file the app trashed itself, like [takePhoneLocks].
     */
    suspend fun resolveStillOnPhone(inNasRoot: (BackupFileEntity) -> Boolean) {
        val (gone, done) = sameContentAsPhoneGone().partition { it.status == BackupStatus.PHONE_GONE }
        if (gone.isEmpty() || done.isEmpty()) return
        val onPhone = done.groupBy { it.source to it.sha256 }
        val resolved = gone.mapNotNull { row ->
            val same = onPhone[row.source to row.sha256].orEmpty()
            (if (inNasRoot(row)) same.filter(inNasRoot) else same).map { it.key }.takeIf { it.isNotEmpty() }?.let { row to it }
        }
        if (resolved.isEmpty()) return
        val locked = phoneLocks().toHashSet()
        resolved.filter { (row, _) -> row.key in locked && row.lastError != DELETED_IN_APP }.forEach { (row, survivors) ->
            val survivor = survivors.filter { it in locked }.ifEmpty { survivors }.min()
            movePhoneLock(row.key, survivor)
            locked += survivor
        }
        resolved.map { it.first.key }.chunked(MAX_SQL_ARGS).forEach { delete(it) }
    }

    @Query("SELECT id FROM locks WHERE scope = 'PHONE'")
    suspend fun phoneLocks(): List<String>

    /**
     * The app moved phone files [keys] to the trash itself. A backed-up file keeps its NAS path and hash as restore
     * evidence: it becomes PHONE_GONE marked [DELETED_IN_APP], so no warning is shown and the NAS tab knows it is not on
     * the phone. Other rows hold no evidence and are forgotten. A row whose content another backed-up phone file still
     * has is forgotten too ([resolveStillOnPhone]).
     */
    @Transaction
    suspend fun forgetTrashed(keys: List<String>, inNasRoot: (BackupFileEntity) -> Boolean) {
        keys.chunked(MAX_SQL_ARGS).forEach { chunk ->
            keepTrashed(chunk)
            deleteUnlessPhoneGone(chunk)
        }
        resolveStillOnPhone(inNasRoot)
    }

    @Query(
        "UPDATE backup_files SET status = 'PHONE_GONE', attempts = 0, last_error = '$DELETED_IN_APP' " +
            "WHERE `key` IN (:keys) AND status = 'DONE' AND remote_path IS NOT NULL AND sha256 IS NOT NULL",
    )
    suspend fun keepTrashed(keys: List<String>)

    @Query("DELETE FROM backup_files WHERE `key` IN (:keys) AND status != 'PHONE_GONE'")
    suspend fun deleteUnlessPhoneGone(keys: List<String>)

    /**
     * The user saw the warning about [keys] with the gone [status]. A row that got another status meanwhile is a case the user
     * did not see, so it stays new. The rows and their evidence stay; a [DELETED_IN_APP] marker is never shown as new and
     * stays, as [DELETED_IN_APP_ACKNOWLEDGED] when the NAS copy is gone too.
     */
    @Query(
        "UPDATE backup_files SET last_error = CASE WHEN last_error IN ('$DELETED_IN_APP', '$DELETED_IN_APP_ACKNOWLEDGED') " +
            "THEN '$DELETED_IN_APP_ACKNOWLEDGED' ELSE '$GONE_ACKNOWLEDGED' END " +
            "WHERE `key` IN (:keys) AND status = :status AND status IN ('PHONE_GONE', 'NAS_GONE', 'BOTH_GONE') " +
            "AND (status = 'BOTH_GONE' OR last_error IS NOT '$DELETED_IN_APP')",
    )
    suspend fun acknowledgeGone(keys: List<String>, status: BackupStatus)

    /** The user saw that the NAS copy of these excluded files is gone; see [EXCLUDED_GONE_ACKNOWLEDGED]. A row already seen keeps its marker. */
    @Query("UPDATE backup_files SET last_error = '$EXCLUDED_GONE_ACKNOWLEDGED' WHERE `key` IN (:keys) AND status = 'NAS_GONE' AND last_error IS NULL")
    suspend fun acknowledgeExcludedGone(keys: List<String>)

    /** The user agreed to back up again phone files whose NAS copy is missing. */
    @Query("UPDATE backup_files SET status = 'PENDING', remote_path = NULL, attempts = 0, last_error = NULL WHERE `key` IN (:keys) AND status = 'NAS_GONE'")
    suspend fun rebackup(keys: List<String>): Int

    /**
     * A NAS file moved: every row with its path follows, including rows that are missing on the phone. Nothing was at [to],
     * so older rows there with other content have no NAS copy ([disproveOthers]).
     */
    @Transaction
    suspend fun moveRemotePath(from: String, to: String) {
        if (from == to) return
        val moved = byRemotePath(from).filter { it.status == BackupStatus.DONE || it.status == BackupStatus.PHONE_GONE }.map { it.sha256 }.distinct()
        // Without one known content no older row at the new path keeps its proof.
        disproveOthers(to, moved.singleOrNull().orEmpty())
        setRemotePath(from, to)
    }

    @Query("UPDATE backup_files SET remote_path = :to WHERE remote_path = :from")
    suspend fun setRemotePath(from: String, to: String)

    /**
     * Records a restored phone file as backed up and resolves the rows of the same content and source that were missing on the phone.
     * Their phone locks follow the restored file in the same transaction, so a stop never leaves it unprotected.
     */
    @Transaction
    suspend fun recordRestored(file: BackupFileEntity) {
        val resolved = file.sha256?.let { goneOnPhone(it, file.source, file.key) }.orEmpty()
        upsert(listOf(file))
        resolved.forEach { movePhoneLock(it, file.key) }
        if (resolved.isNotEmpty()) delete(resolved)
        val path = file.remotePath
        if (path != null && file.sha256 != null) disproveOthers(path, file.sha256)
    }

    @Query("SELECT `key` FROM backup_files WHERE sha256 = :sha256 AND source = :source AND `key` != :key AND status IN ('PHONE_GONE', 'BOTH_GONE')")
    suspend fun goneOnPhone(sha256: String, source: String, key: String): List<String>

    @Query("SELECT * FROM backup_files WHERE remote_path = :remotePath")
    suspend fun byRemotePath(remotePath: String): List<BackupFileEntity>

    /**
     * Content URIs of local files backed up to [remotePath] (used to see whether a NAS file is still on the phone). Not of a
     * waiting file: its path is of its older copy ([hasOlderCopy]).
     */
    @Query("SELECT uri FROM backup_files WHERE remote_path = :remotePath AND status NOT IN ('PENDING', 'FAILED')")
    suspend fun urisFor(remotePath: String): List<String>

    /** The user chose to back the file up again after deleting its NAS copy. */
    @Query("UPDATE backup_files SET status = 'PENDING', remote_path = NULL, attempts = 0, last_error = NULL WHERE `key` = :key")
    suspend fun markPending(key: String)

    /** The NAS copy of a waiting file, or of its older version ([hasOlderCopy]), was deleted: the file waits like a new one. */
    @Query("UPDATE backup_files SET sha256 = NULL, remote_path = NULL WHERE `key` = :key AND status IN ('PENDING', 'FAILED')")
    suspend fun forgetOlderCopy(key: String)

    /** The user deleted the NAS copy and keeps the file on the phone only: do not back it up again. */
    @Query("UPDATE backup_files SET status = 'EXCLUDED', remote_path = NULL, attempts = 0, last_error = NULL WHERE `key` = :key")
    suspend fun markExcluded(key: String)

    /**
     * Reconciles a scan of [source] with the database. [covers] tells which known files the scan could see: only a file
     * it covers and did not find counts as removed; files outside the scan (no access, type not scanned, storage not
     * mounted) keep their evidence.
     * New files and files whose size or modification time changed become PENDING; unchanged files keep their state.
     * A changed file from a chosen folder keeps the hash and NAS path of its older copy ([hasOlderCopy]) until it is backed
     * up; when it is gone before that, it becomes PHONE_GONE with that older copy.
     * EXCLUDED and NAS_GONE files keep their status even when they changed: they are only backed up with the user's consent.
     * The exception is a known key with other content and another name or folder (a MediaStore ID reused after a reset): it is
     * another photo, so it becomes PENDING like a new file, without hash and NAS path. This includes BOTH_GONE.
     * A NAS_GONE or BOTH_GONE file that changed loses its content hash: the NAS path is of the older version, so a NAS check
     * that finds a file there proves no backup of this one. An EXCLUDED file that changed loses it too: a lock or an
     * imported exclusion of the older version is not for this one.
     * A backed-up file that is no longer on the phone becomes PHONE_GONE (BOTH_GONE when its NAS copy is missing too), so the
     * user can be told and restore it. A file the user chose to back up again ([rebackup], [markPending]) that is gone
     * becomes BOTH_GONE. Waiting files without a backup that the scan did not find are forgotten, also outside [covers]: they
     * hold no evidence and a later scan that sees them adds them again. A gone file that is back becomes DONE again
     * (NAS_GONE when its NAS copy is missing). A file missing on the phone whose content another backed-up phone file still
     * has is forgotten: nothing is lost and a restore would find it on the phone already.
     * A missing backed-up file is held (left as it is) while the scan found a new file of the same size: it may be the same
     * file under a new MediaStore ID or volume. [settleMoves] compares their content.
     * [inNasRoot]: see [resolveStillOnPhone].
     * Returns the number of files that need a backup after the scan.
     */
    @Transaction
    suspend fun applyScan(
        source: String,
        scanned: List<ScannedFile>,
        covers: (BackupFileEntity) -> Boolean = { true },
        inNasRoot: (BackupFileEntity) -> Boolean,
    ): Int {
        val known = bySource(source).associateBy { it.key }
        val changed = scanned.mapNotNull { file ->
            val old = known[file.key]
            val contentChanged = old != null && (old.size != file.size || old.modifiedAt != file.modifiedAt)
            when {
                old == null -> file.toEntity()
                old.isReusedKey(file, contentChanged) -> file.toEntity()
                old.status == BackupStatus.PHONE_GONE ->
                    if (contentChanged) file.toEntity() else old.withFile(file).copy(status = BackupStatus.DONE, lastError = null)
                old.status == BackupStatus.BOTH_GONE ->
                    old.withFile(file).copy(status = BackupStatus.NAS_GONE, sha256 = old.sha256.takeUnless { contentChanged }, lastError = null)
                contentChanged -> when (old.status) {
                    BackupStatus.EXCLUDED, BackupStatus.NAS_GONE -> old.withFile(file).copy(sha256 = null)
                    else -> file.toEntity().keepOlderCopy(old)
                }
                old.name != file.name || old.relativePath != file.relativePath || old.capturedAt != file.capturedAt || old.uri != file.uri ->
                    old.copy(uri = file.uri, name = file.name, relativePath = file.relativePath, capturedAt = file.capturedAt)
                else -> null
            }
        }
        upsert(changed)
        val present = scanned.mapTo(HashSet()) { it.key }
        val candidateSizes = bySource(source).filter { it.key in present && it.isMoveCandidate }.mapTo(HashSet()) { it.size }
        val absent = known.values.filter { it.key !in present }
        val gone = absent.filter { covers(it) && it.size !in candidateSizes }.mapNotNull { it.asGone() }
        upsert(gone)
        absent.filter { row ->
            row.sha256 == null && (row.status == BackupStatus.PENDING || row.status == BackupStatus.FAILED) ||
                row.status == BackupStatus.EXCLUDED && covers(row)
        }.map { it.key }.chunked(MAX_SQL_ARGS).forEach { delete(it) }
        resolveStillOnPhone(inNasRoot)
        return countNotDone(source)
    }

    @Query("SELECT COUNT(*) FROM backup_files WHERE source = :source AND status IN ('PENDING', 'FAILED')")
    suspend fun countNotDone(source: String): Int

    /**
     * "Search on phone" found that the phone file [file] has the content [sha256] of the NAS file [remotePath]. Saves it as
     * backed up only for a row without a backup: none yet, or waiting (PENDING/FAILED) with no hash and no NAS path, and
     * unchanged since [file] was scanned (URI, size, modification time). Never changes another row, and saves nothing
     * while an imported database backup still waits to be compared or holds an exclusion that may be this file.
     * Call with the scan lock held. Returns whether it was saved.
     */
    @Transaction
    suspend fun saveFound(file: ScannedFile, sha256: String, remotePath: String): Boolean {
        if (importHolds(sha256, file.size) > 0) return false
        if (get(file.key) == null) {
            upsert(listOf(file.toEntity().copy(status = BackupStatus.DONE, sha256 = sha256, remotePath = remotePath)))
        } else if (setFound(file.key, sha256, remotePath, file.uri, file.size, file.modifiedAt) == 0) {
            return false
        }
        disproveOthers(remotePath, sha256)
        return true
    }

    @Query(
        "UPDATE backup_files SET status = 'DONE', sha256 = :sha256, remote_path = :remotePath, attempts = 0, last_error = NULL " +
            "WHERE `key` = :key AND status IN ('PENDING', 'FAILED') AND sha256 IS NULL AND remote_path IS NULL " +
            "AND uri = :uri AND size = :size AND modified_at = :modifiedAt",
    )
    suspend fun setFound(key: String, sha256: String, remotePath: String, uri: String, size: Long, modifiedAt: Long): Int

    @Query(
        "SELECT COUNT(*) FROM backup_files WHERE `key` LIKE '$IMPORTED_PREFIX%' AND (last_error = '$IMPORT_UNSETTLED' " +
            "OR status = 'EXCLUDED' AND (sha256 = :sha256 OR sha256 IS NULL AND size = :size))",
    )
    suspend fun importHolds(sha256: String, size: Long): Int

    /**
     * Second step of [settleMoves]: a [Move] whose rows are unchanged since they were read hands the backup record of the
     * missing file to the found file; a missing file in [gone] that is unchanged gets its gone status.
     * The phone locks of moved files move in the same transaction, so a stop never leaves a lock on a deleted key.
     * Returns the moved keys (old to new).
     */
    @Transaction
    suspend fun settle(
        moves: List<Move>,
        gone: List<BackupFileEntity>,
        inNasRoot: (BackupFileEntity) -> Boolean,
    ): List<Pair<String, String>> {
        val moved = moves.mapNotNull { (old, found) ->
            if (get(old.key) != old || get(found.key) != found) return@mapNotNull null
            upsert(listOf(found.takeOver(old)))
            delete(listOf(old.key))
            movePhoneLock(old.key, found.key)
            old.key to found.key
        }
        gone.forEach { row ->
            val changed = row.asGone()
            if (changed != null && get(row.key) == row) upsert(listOf(changed))
        }
        resolveStillOnPhone(inNasRoot)
        return moved
    }

    /** A phone lock follows its file or content to another key. Call in the transaction that removes the row [from]. */
    @Query("UPDATE OR REPLACE locks SET id = :to WHERE scope = 'PHONE' AND id = :from")
    suspend fun movePhoneLock(from: String, to: String)
}

/** A missing file ([old]) and a new file of the same content ([found]), as read before settling. */
data class Move(val old: BackupFileEntity, val found: BackupFileEntity)

/**
 * What [settleMoves] did: the moved keys (old to new) and how many new files could not be read to compare. [blocked]: moved
 * files were found, but what must follow them could not be stored first; then nothing was settled.
 */
data class Settled(val moved: List<Pair<String, String>> = emptyList(), val unreadable: Int = 0, val blocked: Boolean = false)

/**
 * Finishes [applyScan] for files it held: a missing file with a backup while the scan found a new file of the same size,
 * for example a photo whose MediaStore ID or volume changed. Size, name and date prove nothing: this hashes the new
 * files with [hash] (outside a transaction) and compares with the SHA-256 of the backup. A match takes over the backup
 * record, so nothing is uploaded or reported missing; no match makes the missing file gone. While a new file of that size
 * cannot be read, the missing file stays held. Also settles files already gone whose content was found again.
 * The user's phone locks follow the moved files in the same transaction. Between files it stops when cancelled; then
 * nothing is settled and the next call does it again.
 * [beforeMove] gets the moved files before anything is settled, for data outside the database that must follow them: a stop
 * after it is repaired by the next call, which finds the same moves. When it returns false nothing is settled.
 * Needs no NAS. Call with the scan lock held and [present] the keys the scan found; [inNasRoot]: see
 * [BackupFileDao.resolveStillOnPhone].
 */
suspend fun BackupFileDao.settleMoves(
    source: String,
    present: Set<String>,
    covers: (BackupFileEntity) -> Boolean,
    inNasRoot: (BackupFileEntity) -> Boolean,
    beforeMove: suspend (List<Move>) -> Boolean = { true },
    hash: (BackupFileEntity) -> String,
): Settled {
    val rows = bySource(source)
    val candidates = rows.filter { it.key in present && it.isMoveCandidate }.groupBy { it.size }
    val suspects = rows.filter {
        it.key !in present && it.sha256 != null && it.size in candidates &&
            (it.status == BackupStatus.PHONE_GONE || it.status == BackupStatus.BOTH_GONE || covers(it) && it.goneStatus != null)
    }
    if (suspects.isEmpty()) return Settled()
    val hashes = HashMap<String, String?>()
    for (row in suspects.flatMap { candidates.getValue(it.size) }.distinctBy { it.key }) {
        currentCoroutineContext().ensureActive()
        hashes[row.key] = try {
            hash(row)
        } catch (_: java.io.IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }
    val used = HashSet<String>()
    val moves = mutableListOf<Move>()
    val gone = mutableListOf<BackupFileEntity>()
    for (old in suspects) {
        val sameSize = candidates.getValue(old.size)
        val found = sameSize.firstOrNull { it.key !in used && hashes[it.key] == old.sha256 }
        when {
            found != null -> { used += found.key; moves += Move(old, found) }
            sameSize.all { hashes[it.key] != null } -> gone += old
        }
    }
    if (moves.isNotEmpty() && !beforeMove(moves)) return Settled(unreadable = hashes.values.count { it == null }, blocked = true)
    return Settled(settle(moves, gone, inNasRoot), hashes.values.count { it == null })
}

/** A file the scan found that has no backup of its content yet: a missing file of the same content may be this file under a new key. */
private val BackupFileEntity.isMoveCandidate: Boolean
    get() = hasOlderCopy || sha256 == null && (status == BackupStatus.PENDING || status == BackupStatus.FAILED)

/** The status of a file with a backup or a consented backup that is no longer on the phone; null when not applicable. */
private val BackupFileEntity.goneStatus: BackupStatus?
    get() = when (status) {
        BackupStatus.DONE -> BackupStatus.PHONE_GONE
        BackupStatus.NAS_GONE -> BackupStatus.BOTH_GONE
        BackupStatus.PENDING, BackupStatus.FAILED -> when {
            hasOlderCopy -> BackupStatus.PHONE_GONE
            sha256 != null -> BackupStatus.BOTH_GONE
            else -> null
        }
        else -> null
    }

/**
 * This row with its [goneStatus]. The size and time of a changed file that was never backed up are not those of its older
 * copy: without them that file counts as changed when it comes back, never as backed up.
 */
private fun BackupFileEntity.asGone(): BackupFileEntity? = goneStatus?.let {
    val gone = copy(status = it, attempts = 0, lastError = null)
    if (hasOlderCopy) gone.copy(size = 0, modifiedAt = -1) else gone
}

/** Photos and videos are never replaced on the NAS, so they need no evidence of an older copy. */
private fun BackupFileEntity.keepOlderCopy(old: BackupFileEntity) =
    if (source == MediaStoreScanner.SOURCE || old.sha256 == null || old.remotePath == null) this
    else copy(sha256 = old.sha256, remotePath = old.remotePath)

/** The found file [this] continues the backup record of [old]. */
private fun BackupFileEntity.takeOver(old: BackupFileEntity) = copy(
    status = when (old.status) {
        BackupStatus.DONE, BackupStatus.PHONE_GONE -> BackupStatus.DONE
        BackupStatus.NAS_GONE, BackupStatus.BOTH_GONE -> BackupStatus.NAS_GONE
        else -> BackupStatus.PENDING
    },
    sha256 = old.sha256,
    remotePath = old.remotePath,
    attempts = 0,
    lastError = if (old.status == BackupStatus.NAS_GONE) old.lastError else null,
    backedUpAt = old.backedUpAt,
)

private const val MAX_SQL_ARGS = 500

/** [ContentIndexDao.datesFor] binds the paths twice; stay below SQLite's limit of 999 arguments. */
private const val MAX_DATE_PATHS = 400

private fun BackupFileEntity.withFile(file: ScannedFile) = copy(
    uri = file.uri, name = file.name, relativePath = file.relativePath, size = file.size, modifiedAt = file.modifiedAt, capturedAt = file.capturedAt,
)

/**
 * A MediaStore ID that a reset handed to another photo: the same key, other content, and another name or folder. Such a
 * file is new, also when its row was EXCLUDED, NAS_GONE or BOTH_GONE.
 */
private fun BackupFileEntity.isReusedKey(file: ScannedFile, contentChanged: Boolean) =
    (status == BackupStatus.EXCLUDED || status == BackupStatus.NAS_GONE || status == BackupStatus.BOTH_GONE) &&
        contentChanged && (name != file.name || relativePath != file.relativePath)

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

    /** Contents the index knows at the NAS file [remotePath]. */
    @Query("SELECT sha256 FROM content_index WHERE remote_path = :remotePath")
    suspend fun shasAt(remotePath: String): List<String>
}

@Dao
interface LockDao {
    @Query("SELECT id FROM locks WHERE scope = :scope")
    fun locked(scope: LockScope): Flow<List<String>>

    @Query("SELECT EXISTS(SELECT 1 FROM locks WHERE scope = :scope AND id = :id)")
    suspend fun isLocked(scope: LockScope, id: String): Boolean

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun lock(lock: LockEntity)

    /**
     * Unlocking a phone file also drops the locks of files with the same content that are missing on the phone:
     * otherwise their lock would come back to this file when their rows are resolved ([BackupFileDao.resolvePhoneGone]).
     */
    @Query(
        "DELETE FROM locks WHERE scope = :scope AND (id = :id OR scope = 'PHONE' AND id IN (SELECT `key` FROM backup_files " +
            "WHERE status IN ('PHONE_GONE', 'BOTH_GONE') AND sha256 = (SELECT sha256 FROM backup_files WHERE `key` = :id)))",
    )
    suspend fun unlock(scope: LockScope, id: String)

    /** Keeps a lock when its file moved, e.g. a NAS file relocated to a new folder layout. */
    @Query("UPDATE OR REPLACE locks SET id = :to WHERE scope = :scope AND id = :from")
    suspend fun move(scope: LockScope, from: String, to: String)
}
