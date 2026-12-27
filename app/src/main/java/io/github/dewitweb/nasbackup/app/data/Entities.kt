package io.github.dewitweb.nasbackup.app.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** EXCLUDED: the file stays on the phone, but the user chose not to back it up again after deleting its NAS copy. */
enum class BackupStatus { PENDING, DONE, FAILED, EXCLUDED }

/**
 * Backup state of one local file. [key] is `<source>:<localId>`, e.g. `media:1234` or `folder:<treeId>:<docId>`.
 * [size] and [modifiedAt] are the local values at the last scan, used to detect changes.
 */
@Entity(
    tableName = "backup_files",
    indices = [Index("status"), Index("source")],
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
@Entity(tableName = "content_index")
data class ContentIndexEntity(
    @PrimaryKey val sha256: String,
    @ColumnInfo(name = "remote_path") val remotePath: String,
    val size: Long,
)

data class StatusCount(val status: BackupStatus, val count: Int)

data class KeyStatus(val key: String, val status: BackupStatus)

/** Where a lock applies: a phone photo (by its backup key) or a NAS file (by its NAS path). */
enum class LockScope { PHONE, NAS }

/** A photo/video the user locked against deleting from the gallery. */
@Entity(tableName = "locks", primaryKeys = ["scope", "id"])
data class LockEntity(val scope: LockScope, val id: String)
