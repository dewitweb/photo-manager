// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * EXCLUDED: the file stays on the phone, but the user chose not to back it up again after deleting its NAS copy.
 * PHONE_GONE, NAS_GONE and BOTH_GONE: another app removed the phone file, the NAS copy, or both. These rows keep their
 * NAS path and content hash as evidence, are never uploaded on their own, and change only with the user's consent or
 * when the file comes back. A PHONE_GONE row can also be a file the app trashed itself ([DELETED_IN_APP]). [BackupFileEntity.lastError] is [GONE_ACKNOWLEDGED] after the user saw the warning.
 */
enum class BackupStatus {
    PENDING, DONE, FAILED, EXCLUDED, PHONE_GONE, NAS_GONE, BOTH_GONE;

    val isGone: Boolean get() = this == PHONE_GONE || this == NAS_GONE || this == BOTH_GONE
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

data class StatusCount(val status: BackupStatus, val count: Int)

data class KeyStatus(val key: String, val status: BackupStatus)

/** Where a lock applies: a phone photo (by its backup key) or a NAS file (by its NAS path). */
enum class LockScope { PHONE, NAS }

/** A photo/video the user locked against deleting from the gallery. */
@Entity(tableName = "locks", primaryKeys = ["scope", "id"])
data class LockEntity(val scope: LockScope, val id: String)
