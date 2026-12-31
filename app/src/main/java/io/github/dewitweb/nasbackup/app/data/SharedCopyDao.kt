// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/** How sharing the content [sha256] stands, for the user; never proof that a copy exists now. */
data class SharedCopyStatus(
    val sha256: String,
    val state: SharedCopyState,
    val error: String?,
    @ColumnInfo(name = "time_problem") val timeProblem: String?,
)

/** A copy of the content [sha256] that failed with [error]. */
data class FailedCopy(val sha256: String, val error: String?)

/** A folder in the shared folder that copies with this [state] were approved for: PENDING or FAILED. */
data class OpenFolder(@ColumnInfo(name = "year_folder") val yearFolder: String, val folder: String, val state: SharedCopyState)

/** What [SharedCopyDao.enqueue] did with an approved copy. ALREADY_WAITING: the earlier approval stays as it was. */
enum class EnqueueResult { ADDED, APPROVED_AGAIN, ALREADY_WAITING }

/**
 * Queue and record of the copies in the shared folder. Every change is compare-and-set on the state. Of one approved copy
 * (host, shared folder, year folder, folder, content and name) at most one row is not DONE.
 */
@Dao
interface SharedCopyDao {
    /**
     * Queues the copies the user approved, all or nothing. One that waits already is not added again. One that FAILED or
     * is SOURCE_GONE waits again with its own id and part_id, so its upload can resume, and takes the source and date of
     * the new approval. A DONE one stays as the record of that copy and a new row is added: somebody may have removed the
     * copy, and when it is still there the upload finds the same content and adds no file.
     * Only the latest approval of a content counts: its copies that FAILED for an earlier one become SOURCE_GONE, so that a
     * retry does not bring them back. A waiting one stays, because it may be copied right now.
     * Returns what happened to each of [copies], in their order.
     */
    @Transaction
    suspend fun enqueue(copies: List<SharedCopyEntity>): List<EnqueueResult> {
        val results = copies.map { copy ->
            require(copy.state == SharedCopyState.PENDING && copy.finalPath == null) { "Only a new copy can be queued" }
            val open = unfinished(copy.host, copy.sharedDir, copy.yearFolder, copy.folder, copy.sha256, copy.name)
            when (open?.state) {
                null -> {
                    insert(copy)
                    EnqueueResult.ADDED
                }
                SharedCopyState.PENDING -> EnqueueResult.ALREADY_WAITING
                else -> {
                    check(approveAgain(open.id, copy.sourceKey, copy.size, copy.capturedAt, copy.updatedAt) == 1)
                    EnqueueResult.APPROVED_AGAIN
                }
            }
        }
        // All of this approval wait now, so what is FAILED is of an earlier one.
        copies.distinctBy { Triple(it.host, it.sharedDir, it.sha256) }.forEach { retireFailed(it.host, it.sharedDir, it.sha256) }
        return results
    }

    @Query("UPDATE shared_copies SET state = 'SOURCE_GONE' WHERE host = :host AND shared_dir = :sharedDir AND sha256 = :sha256 AND state = 'FAILED'")
    suspend fun retireFailed(host: String, sharedDir: String, sha256: String): Int

    @Insert
    suspend fun insert(row: SharedCopyEntity)

    @Query(
        "SELECT * FROM shared_copies WHERE sha256 = :sha256 AND host = :host AND shared_dir = :sharedDir " +
            "AND year_folder = :yearFolder AND folder = :folder AND name = :name AND state != 'DONE' LIMIT 1",
    )
    suspend fun unfinished(host: String, sharedDir: String, yearFolder: String, folder: String, sha256: String, name: String): SharedCopyEntity?

    /** Also sets created_at, the time of the approval: it tells which approval is the latest. */
    @Query(
        "UPDATE shared_copies SET state = 'PENDING', source_key = :sourceKey, size = :size, captured_at = :capturedAt, " +
            "error = NULL, lost_runs = 0, part_bytes = 0, part_restarts = 0, created_at = :at, updated_at = :at WHERE id = :id AND state IN ('FAILED', 'SOURCE_GONE')",
    )
    suspend fun approveAgain(id: String, sourceKey: String?, size: Long, capturedAt: Long?, at: Long): Int

    @Query("SELECT * FROM shared_copies WHERE id = :id")
    suspend fun get(id: String): SharedCopyEntity?

    /** The copy that waits longest; it stays the next one until it is finished. */
    @Query("SELECT * FROM shared_copies WHERE state = 'PENDING' ORDER BY created_at, id LIMIT 1")
    suspend fun nextPending(): SharedCopyEntity?

    /** Every waiting copy, the one that waits longest first. */
    @Query("SELECT id FROM shared_copies WHERE state = 'PENDING' ORDER BY created_at, id")
    suspend fun pendingIds(): List<String>

    /** The folders of waiting and failed copies; the NAS may not have them. One query, so a copy that changes meanwhile is not missed. */
    @Query("SELECT DISTINCT year_folder, folder, state FROM shared_copies WHERE host = :host AND shared_dir = :sharedDir AND state IN ('PENDING', 'FAILED')")
    suspend fun openFolders(host: String, sharedDir: String): List<OpenFolder>

    @Query(
        "UPDATE shared_copies SET state = 'DONE', final_path = :finalPath, time_problem = :timeProblem, error = NULL, " +
            "updated_at = :at WHERE id = :id AND state = 'PENDING'",
    )
    suspend fun markDone(id: String, finalPath: String, timeProblem: String?, at: Long): Int

    @Query("UPDATE shared_copies SET state = 'FAILED', error = :error, updated_at = :at WHERE id = :id AND state = 'PENDING'")
    suspend fun markFailed(id: String, error: String, at: Long): Int

    @Query("UPDATE shared_copies SET state = 'SOURCE_GONE', error = :error, updated_at = :at WHERE id = :id AND state = 'PENDING'")
    suspend fun markSourceGone(id: String, error: String, at: Long): Int

    /** A run lost the connection during this copy, which keeps waiting; a new approval or a retry starts the count again. */
    @Query(
        "UPDATE shared_copies SET lost_runs = :lostRuns, part_bytes = :partBytes, part_restarts = :partRestarts " +
            "WHERE id = :id AND state = 'PENDING'",
    )
    suspend fun recordLost(id: String, lostRuns: Int, partBytes: Long, partRestarts: Int): Int

    /** The user tries a FAILED copy again as it was approved. */
    @Query(
        "UPDATE shared_copies SET state = 'PENDING', error = NULL, lost_runs = 0, part_bytes = 0, part_restarts = 0, updated_at = :at " +
            "WHERE id = :id AND state = 'FAILED'",
    )
    suspend fun retry(id: String, at: Long): Int

    /** Like [retry], for the FAILED copies of the latest approval of the content [sha256] in this shared folder. */
    @Query(
        "UPDATE shared_copies SET state = 'PENDING', error = NULL, lost_runs = 0, part_bytes = 0, part_restarts = 0, updated_at = :at " +
            "WHERE host = :host AND shared_dir = :sharedDir AND sha256 = :sha256 AND state = 'FAILED' AND created_at = " +
            "(SELECT MAX(created_at) FROM shared_copies WHERE host = :host AND shared_dir = :sharedDir AND sha256 = :sha256)",
    )
    suspend fun retryContent(host: String, sharedDir: String, sha256: String, at: Long): Int

    /** Like [retryContent], for every content in this shared folder. */
    @Query(
        "UPDATE shared_copies SET state = 'PENDING', error = NULL, lost_runs = 0, part_bytes = 0, part_restarts = 0, updated_at = :at " +
            "WHERE host = :host AND shared_dir = :sharedDir AND state = 'FAILED' AND created_at = " +
            "(SELECT MAX(o.created_at) FROM shared_copies AS o WHERE o.host = :host AND o.shared_dir = :sharedDir AND o.sha256 = shared_copies.sha256)",
    )
    suspend fun retryAll(host: String, sharedDir: String, at: Long): Int

    /**
     * One status per content in this shared folder: waiting when any copy of it waits, else that of its latest approval. When
     * that was for more folders and one copy failed, it is FAILED, so that a retry is offered; else it is the latest result.
     */
    @Query(
        "SELECT sha256, state, error, time_problem FROM shared_copies AS s WHERE host = :host AND shared_dir = :sharedDir " +
            "AND id = (SELECT id FROM shared_copies AS o WHERE o.sha256 = s.sha256 AND o.host = :host AND o.shared_dir = :sharedDir " +
            "ORDER BY o.state = 'PENDING' DESC, o.created_at DESC, o.state = 'FAILED' DESC, o.updated_at DESC, o.id DESC LIMIT 1)",
    )
    fun observeStatus(host: String, sharedDir: String): Flow<List<SharedCopyStatus>>

    /** The copies that failed for any other NAS account or shared folder than this one. */
    @Query("SELECT sha256, error FROM shared_copies WHERE state = 'FAILED' AND NOT (host = :host AND shared_dir = :sharedDir)")
    fun observeFailedElsewhere(host: String, sharedDir: String): Flow<List<FailedCopy>>

    /** The user is done with the copies of [observeFailedElsewhere]: like [retireFailed], they stay as a record only. */
    @Query("UPDATE shared_copies SET state = 'SOURCE_GONE' WHERE state = 'FAILED' AND NOT (host = :host AND shared_dir = :sharedDir)")
    suspend fun retireFailedElsewhere(host: String, sharedDir: String): Int
}
