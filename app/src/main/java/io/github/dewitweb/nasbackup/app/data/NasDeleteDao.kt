// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/** A backup record using a NAS file, as the SENT step checks it. */
data class NasRef(val key: String, val status: BackupStatus, val sha256: String?, val size: Long)

/**
 * Queued NAS deletes. Every change is compare-and-set on the state (and the owner where one holds it), so a cancel and
 * the SENT step can never both win. Every query is limited to this installation. The blocking methods are for a SENT
 * transaction only ([runDurableTransaction]).
 */
@Dao
interface NasDeleteDao {
    @Insert
    suspend fun insertIntents(rows: List<NasDeleteIntentEntity>)

    @Insert
    suspend fun insertMembers(rows: List<NasDeleteMemberEntity>)

    @Query("SELECT * FROM nas_delete_intents WHERE install_id = :install ORDER BY created_at, id")
    fun observeIntents(install: String): Flow<List<NasDeleteIntentEntity>>

    @Query("SELECT * FROM nas_delete_members WHERE intent_id IN (SELECT id FROM nas_delete_intents WHERE install_id = :install)")
    fun observeMembers(install: String): Flow<List<NasDeleteMemberEntity>>

    @Query("SELECT * FROM nas_delete_intents WHERE id = :id AND install_id = :install")
    suspend fun get(id: String, install: String): NasDeleteIntentEntity?

    @Query("SELECT * FROM nas_delete_members WHERE intent_id = :id ORDER BY phone_key")
    suspend fun members(id: String): List<NasDeleteMemberEntity>

    @Query(
        "SELECT * FROM nas_delete_members WHERE request_id = :request AND intent_id IN " +
            "(SELECT id FROM nas_delete_intents WHERE install_id = :install AND state = 'ARMED') ORDER BY intent_id, phone_key",
    )
    suspend fun armedMembers(install: String, request: String): List<NasDeleteMemberEntity>

    /** A request paused for a restore ([pause]) does not run until the restore ended ([unpause]). */
    @Query(
        "SELECT * FROM nas_delete_intents WHERE install_id = :install AND state IN ('WAITING', 'BLOCKED') " +
            "AND NOT (state = 'BLOCKED' AND IFNULL(note, '') = 'RESTORE_QUEUED') ORDER BY created_at, id",
    )
    suspend fun runnable(install: String): List<NasDeleteIntentEntity>

    @Query(
        "SELECT EXISTS(SELECT 1 FROM nas_delete_intents WHERE install_id = :install AND nas_path = :path " +
            "AND state IN ('ARMED', 'WAITING', 'CLAIMED', 'SENT', 'BLOCKED', 'NEEDS_REVIEW'))",
    )
    suspend fun activeOn(install: String, path: String): Boolean

    @Query("UPDATE nas_delete_members SET proven_at = :at WHERE intent_id = :id AND phone_key = :key AND proven_at IS NULL")
    suspend fun prove(id: String, key: String, at: Long): Int

    @Query(
        "UPDATE nas_delete_intents SET state = :to, note = :note, updated_at = :at " +
            "WHERE id = :id AND install_id = :install AND state = :from",
    )
    suspend fun move(id: String, install: String, from: IntentState, to: IntentState, note: IntentNote?, at: Long): Int

    @Query(
        "UPDATE nas_delete_intents SET state = 'CLAIMED', owner = :owner, note = NULL, updated_at = :at " +
            "WHERE id = :id AND install_id = :install AND state IN ('WAITING', 'BLOCKED') " +
            "AND NOT (state = 'BLOCKED' AND IFNULL(note, '') = 'RESTORE_QUEUED')",
    )
    suspend fun claim(id: String, install: String, owner: String, at: Long): Int

    @Query(
        "UPDATE nas_delete_intents SET state = :to, note = :note, owner = NULL, updated_at = :at " +
            "WHERE id = :id AND install_id = :install AND state = 'CLAIMED' AND owner = :owner",
    )
    suspend fun release(id: String, install: String, owner: String, to: IntentState, note: IntentNote?, at: Long): Int

    @Query(
        "UPDATE nas_delete_intents SET state = :to, note = :note, updated_at = :at " +
            "WHERE id = :id AND install_id = :install AND state = 'SENT' AND owner = :owner",
    )
    suspend fun afterSent(id: String, install: String, owner: String, to: IntentState, note: IntentNote?, at: Long): Int

    @Query(
        "UPDATE nas_delete_intents SET state = 'CANCELLED', note = :note, owner = NULL, updated_at = :at " +
            "WHERE id = :id AND install_id = :install AND sent_at IS NULL " +
            "AND state IN ('ARMED', 'WAITING', 'CLAIMED', 'BLOCKED', 'NEEDS_REVIEW')",
    )
    suspend fun cancel(id: String, install: String, note: IntentNote, at: Long): Int

    @Query(
        "UPDATE nas_delete_intents SET state = 'KEPT', updated_at = :at " +
            "WHERE id = :id AND install_id = :install AND sent_at IS NULL AND state IN ('BLOCKED', 'NEEDS_REVIEW')",
    )
    suspend fun keep(id: String, install: String, at: Long): Int

    @Query(
        "UPDATE nas_delete_intents SET state = 'CLOSED', updated_at = :at " +
            "WHERE id = :id AND install_id = :install AND sent_at <= :sentBefore AND state = 'NEEDS_REVIEW'",
    )
    suspend fun close(id: String, install: String, sentBefore: Long, at: Long): Int

    @Query(
        "UPDATE nas_delete_intents SET state = 'WAITING', owner = NULL, updated_at = :at " +
            "WHERE install_id = :install AND state = 'CLAIMED' AND (owner IS NULL OR owner NOT LIKE :ownPattern)",
    )
    suspend fun releaseForeignClaims(install: String, ownPattern: String, at: Long): Int

    @Query(
        "UPDATE nas_delete_intents SET state = 'NEEDS_REVIEW', note = 'SENT_UNKNOWN', updated_at = :at " +
            "WHERE install_id = :install AND state = 'SENT' AND (owner IS NULL OR owner NOT LIKE :ownPattern)",
    )
    suspend fun reviewForeignSent(install: String, ownPattern: String, at: Long): Int

    /** Requests on [paths] that a restore may still stop: not sent, not ended, not already paused. */
    @Query(
        "SELECT * FROM nas_delete_intents WHERE install_id = :install AND nas_path IN (:paths) AND sent_at IS NULL " +
            "AND (state IN ('WAITING', 'CLAIMED') OR (state = 'BLOCKED' AND IFNULL(note, '') != 'RESTORE_QUEUED'))",
    )
    suspend fun pausable(install: String, paths: List<String>): List<NasDeleteIntentEntity>

    /** Pauses a request for a restore; also takes it from a worker that has not sent its remove yet. */
    @Query(
        "UPDATE nas_delete_intents SET state = 'BLOCKED', note = 'RESTORE_QUEUED', owner = NULL, updated_at = :at " +
            "WHERE id = :id AND install_id = :install AND sent_at IS NULL " +
            "AND (state IN ('WAITING', 'CLAIMED') OR (state = 'BLOCKED' AND IFNULL(note, '') != 'RESTORE_QUEUED'))",
    )
    suspend fun pause(id: String, install: String, at: Long): Int

    @Query(
        "UPDATE nas_delete_intents SET state = 'WAITING', note = NULL, updated_at = :at " +
            "WHERE id = :id AND install_id = :install AND state = 'BLOCKED' AND note = 'RESTORE_QUEUED'",
    )
    suspend fun unpause(id: String, install: String, at: Long): Int

    /** Open requests on [path] that never sent a remove. */
    @Query(
        "SELECT id FROM nas_delete_intents WHERE install_id = :install AND nas_path = :path AND sent_at IS NULL " +
            "AND state IN ('ARMED', 'WAITING', 'CLAIMED', 'BLOCKED', 'NEEDS_REVIEW')",
    )
    suspend fun openOn(install: String, path: String): List<String>

    @Insert
    fun insertNow(row: NasDeleteIntentEntity)

    @Query("SELECT * FROM nas_delete_intents WHERE id = :id AND install_id = :install")
    fun getNow(id: String, install: String): NasDeleteIntentEntity?

    @Query("SELECT * FROM nas_delete_members WHERE intent_id = :id ORDER BY phone_key")
    fun membersNow(id: String): List<NasDeleteMemberEntity>

    @Query("SELECT `key`, status, sha256, size FROM backup_files WHERE remote_path = :path")
    fun refsAt(path: String): List<NasRef>

    @Query("SELECT sha256 FROM content_index WHERE remote_path = :path")
    fun indexShasAt(path: String): List<String>

    @Query("SELECT EXISTS(SELECT 1 FROM locks WHERE scope = 'NAS' AND id = :path)")
    fun nasLocked(path: String): Boolean

    @Query(
        "SELECT EXISTS(SELECT 1 FROM nas_delete_intents WHERE install_id = :install AND nas_path = :path AND id != :id " +
            "AND state IN ('ARMED', 'WAITING', 'CLAIMED', 'SENT', 'BLOCKED', 'NEEDS_REVIEW'))",
    )
    fun othersActiveOn(install: String, path: String, id: String): Boolean

    @Query(
        "UPDATE nas_delete_intents SET state = 'SENT', sent_at = :at, updated_at = :at " +
            "WHERE id = :id AND install_id = :install AND state = 'CLAIMED' AND owner = :owner AND sent_at IS NULL",
    )
    fun sentNow(id: String, install: String, owner: String, at: Long): Int

    @Query(
        "UPDATE nas_delete_intents SET state = :to, note = :note, owner = NULL, updated_at = :at " +
            "WHERE id = :id AND install_id = :install AND state = 'CLAIMED' AND owner = :owner",
    )
    fun releaseNow(id: String, install: String, owner: String, to: IntentState, note: IntentNote, at: Long): Int
}
