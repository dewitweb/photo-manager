// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import io.github.dewitweb.nasbackup.app.delete.AfterNasDelete

/**
 * EXCLUDED: the file stays on the phone, but the user chose not to back it up again after deleting its NAS copy.
 * PHONE_GONE, NAS_GONE and BOTH_GONE: another app removed the phone file, the NAS copy, or both. These rows keep their
 * NAS path and content hash as evidence, are never uploaded on their own, and change only with the user's consent or
 * when the file comes back. Only when their NAS path is known to hold other content do they lose path and hash
 * ([BackupFileDao.disproveOthers]). A PHONE_GONE row can also be a file the app trashed itself ([DELETED_IN_APP]). [BackupFileEntity.lastError] is [GONE_ACKNOWLEDGED] after the user saw the warning.
 */
enum class BackupStatus {
    PENDING, DONE, FAILED, EXCLUDED, PHONE_GONE, NAS_GONE, BOTH_GONE;

    val isGone: Boolean get() = this == PHONE_GONE || this == NAS_GONE || this == BOTH_GONE

    val isGoneFromPhone: Boolean get() = this == PHONE_GONE || this == BOTH_GONE
}

/** Marks a gone row as seen by the user; every new move into a gone status clears it, so that case is shown again. */
const val GONE_ACKNOWLEDGED = "acknowledged"

/**
 * Marks a PHONE_GONE row whose phone file the app itself moved to the trash: kept only as restore evidence for its NAS
 * copy, never shown as missing.
 */
const val DELETED_IN_APP = "deleted-in-app"

/**
 * Backup state of one local file. [key] is `<source>:<localId>`, e.g. `media:1234` or `folder:<treeId>:<docId>`.
 * [size] and [modifiedAt] are the local values at the last scan, used to detect changes.
 */
@Entity(
    tableName = "backup_files",
    indices = [Index("status"), Index("source"), Index("remote_path")],
)
data class BackupFileEntity(
    @PrimaryKey val key: String,
    val source: String,
    /** Content URI to read the local file (MediaStore or SAF document). */
    val uri: String,
    val name: String,
    @ColumnInfo(name = "relative_path") val relativePath: String,
    val size: Long,
    @ColumnInfo(name = "modified_at") val modifiedAt: Long,
    @ColumnInfo(name = "captured_at") val capturedAt: Long,
    val status: BackupStatus = BackupStatus.PENDING,
    val sha256: String? = null,
    @ColumnInfo(name = "remote_path") val remotePath: String? = null,
    val attempts: Int = 0,
    @ColumnInfo(name = "last_error") val lastError: String? = null,
    @ColumnInfo(name = "backed_up_at") val backedUpAt: Long? = null,
)

/**
 * A changed file from a chosen folder that waits for its backup: [BackupFileEntity.sha256] and [BackupFileEntity.remotePath]
 * are of the NAS copy of its older version, which only that backup may replace. They prove nothing about the file itself.
 */
val BackupFileEntity.hasOlderCopy: Boolean
    get() = (status == BackupStatus.PENDING || status == BackupStatus.FAILED) && sha256 != null && remotePath != null

/** Content known to be on the NAS (photos/videos only), so moved or renamed files are not uploaded twice. */
@Entity(tableName = "content_index", indices = [Index("remote_path")])
data class ContentIndexEntity(
    @PrimaryKey val sha256: String,
    @ColumnInfo(name = "remote_path") val remotePath: String,
    val size: Long,
    /** Capture date (epoch millis) of the photo/video, used to order the NAS timeline. */
    @ColumnInfo(name = "captured_at") val capturedAt: Long? = null,
)

/** A capture date found for a NAS path; [priority] 0 comes from the content index, 1 from the backed-up phone files. */
data class PathDate(val path: String, val capturedAt: Long, val priority: Int)

/** [count] files of [source] with [status] whose NAS copies are in one NAS folder; [remotePath] is one of them. */
data class StatusCount(val status: BackupStatus, val source: String, val remotePath: String?, val count: Int)

data class KeyStatus(val key: String, val status: BackupStatus, val remotePath: String?)

/** Where a lock applies: a phone photo (by its backup key) or a NAS file (by its NAS path). */
enum class LockScope { PHONE, NAS }

/** A photo/video the user locked against deleting from the gallery. */
@Entity(tableName = "locks", primaryKeys = ["scope", "id"])
data class LockEntity(val scope: LockScope, val id: String)

/**
 * Where a queued NAS delete is; see [io.github.dewitweb.nasbackup.app.delete.NasDeleteQueue]. Only a durably committed
 * SENT lets the one remove go out, and after SENT nothing is sent again. DONE needs the NAS's acknowledgement.
 */
enum class IntentState {
    ARMED, WAITING, CLAIMED, SENT, BLOCKED, NEEDS_REVIEW, DONE, CANCELLED, KEPT, ABSENT_NO_REMOVE, CLOSED;

    val terminal: Boolean get() = this == DONE || this == CANCELLED || this == KEPT || this == ABSENT_NO_REMOVE || this == CLOSED
}

/** Why a queued NAS delete waits, stopped or needs the user. */
enum class IntentNote {
    DECLINED, PHONE_NOT_TRASHED, PHONE_RESTORED, ARM_STALE, ABSENT_NO_REMOVE, HASH_CHANGED, NAS_CHANGED, SCOPE_CHANGED,
    REF_CHANGED, SHARED, LOCKED, RESTORE_QUEUED, ALREADY_QUEUED, NOT_CONFIGURED, NEEDS_USER, SENT_UNKNOWN, ACK_UNRECORDED,
    USER_CANCELLED, NOT_DURABLE, IN_SHARED_FOLDER,
}

/**
 * How the user asked for a NAS delete: with the phone files (BOTH), or of the NAS file only, as the last copy of files
 * already gone or deleted at once ([io.github.dewitweb.nasbackup.app.delete.DirectNasDelete]).
 */
enum class IntentOrigin { PHONE_AND_NAS, NAS_ONLY }

/**
 * One NAS file the user chose to delete when the NAS can be reached. [sha256] and [size] are those of its original
 * backup; the NAS file must still have that content. [scope] is the NAS it was meant for (no secrets). Only this
 * installation ([installId]) runs it; database backups never carry it. A NAS file deleted at once has a row from SENT on;
 * it is never run again, so its [sha256] may be empty and its [size] 0 when no backup record uses the file.
 */
@Entity(tableName = "nas_delete_intents", indices = [Index("approval_id"), Index("nas_path")])
data class NasDeleteIntentEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "install_id") val installId: String,
    @ColumnInfo(name = "approval_id") val approvalId: String,
    val origin: IntentOrigin,
    @ColumnInfo(name = "nas_path") val nasPath: String,
    val sha256: String,
    val size: Long,
    val scope: String,
    @ColumnInfo(name = "after_nas") val afterNas: AfterNasDelete,
    val name: String,
    @ColumnInfo(name = "captured_at") val capturedAt: Long,
    val state: IntentState,
    val note: IntentNote? = null,
    /** The worker run that claimed it: `<process id>:<run id>`. */
    val owner: String? = null,
    @ColumnInfo(name = "sent_at") val sentAt: Long? = null,
    /** Size and time of the NAS file as the user saw it, when known. */
    @ColumnInfo(name = "pin_size") val pinSize: Long? = null,
    @ColumnInfo(name = "pin_modified_at") val pinModifiedAt: Long? = null,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "original_approved", defaultValue = "0") val originalApproved: Boolean = false,
)

/**
 * A phone file chosen with a queued NAS delete; [requestId] is the Android trash request that asked for it. [provenAt]
 * is set once MediaStore showed this item in the trash with its content after Android's OK (or, for a NAS-only delete,
 * when the user chose it as already gone).
 */
@Entity(tableName = "nas_delete_members", primaryKeys = ["intent_id", "phone_key"], indices = [Index("request_id")])
data class NasDeleteMemberEntity(
    @ColumnInfo(name = "intent_id") val intentId: String,
    @ColumnInfo(name = "phone_key") val phoneKey: String,
    @ColumnInfo(name = "request_id") val requestId: String,
    val uri: String,
    @ColumnInfo(name = "phone_size") val phoneSize: Long,
    @ColumnInfo(name = "phone_modified_at") val phoneModifiedAt: Long,
    @ColumnInfo(name = "proven_at") val provenAt: Long? = null,
)

/**
 * Where a shared copy is; see [SharedCopyDao]. FAILED can be tried again. SOURCE_GONE: the source is gone or no longer has
 * the approved content, or a later approval of the same content replaced this one before it was copied. Only a new approval
 * queues it again.
 */
enum class SharedCopyState { PENDING, DONE, FAILED, SOURCE_GONE }

/**
 * One copy the user approved for the shared folder [sharedDir] on [host], in [yearFolder]/[folder]. It is never evidence
 * of a backup: nothing that decides on uploads, "safe on the NAS" or deletes may read this table. DONE means copied at
 * that moment; somebody else may have removed the copy since. Database backups never carry it.
 */
@Entity(tableName = "shared_copies", indices = [Index("state", "created_at"), Index("sha256"), Index("part_id", unique = true)])
data class SharedCopyEntity(
    /** A UUID, never an automatic number: that creates the table sqlite_sequence, which no database backup may hold. */
    @PrimaryKey val id: String,
    /** Names the `.part` file on the NAS; stays the same between attempts so that an upload can resume. No two rows share one. */
    @ColumnInfo(name = "part_id") val partId: String,
    /** [BackupFileEntity.key] of the phone file to copy from; null when there is none. */
    @ColumnInfo(name = "source_key") val sourceKey: String?,
    /** The NAS and the account on it: [io.github.dewitweb.nasbackup.app.sharedcopy.ShareTarget.host]. */
    val host: String,
    @ColumnInfo(name = "shared_dir") val sharedDir: String,
    val sha256: String,
    val size: Long,
    val name: String,
    /** Capture date (epoch millis) as approved; becomes the file time of the copy. */
    @ColumnInfo(name = "captured_at") val capturedAt: Long?,
    @ColumnInfo(name = "year_folder") val yearFolder: String,
    val folder: String,
    @ColumnInfo(name = "final_path") val finalPath: String? = null,
    val state: SharedCopyState = SharedCopyState.PENDING,
    val error: String? = null,
    /** Why the file time of a DONE copy could not be set. */
    @ColumnInfo(name = "time_problem") val timeProblem: String? = null,
    /** Runs in a row in which this copy lost every connection while its part did not grow. */
    @ColumnInfo(name = "lost_runs", defaultValue = "0") val lostRuns: Int = 0,
    /** The size of the part on the NAS as the last run that lost its connections saw it; only used to tell whether it grows. */
    @ColumnInfo(name = "part_bytes", defaultValue = "0") val partBytes: Long = 0,
    /** How often such a run found a smaller part than the one before. */
    @ColumnInfo(name = "part_restarts", defaultValue = "0") val partRestarts: Int = 0,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)
