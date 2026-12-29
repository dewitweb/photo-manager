// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.dbbackup

import androidx.room.withTransaction
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.runDurableTransaction
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.ContentIndexEntity
import io.github.dewitweb.nasbackup.app.data.IMPORTED_PREFIX
import io.github.dewitweb.nasbackup.app.data.IMPORT_UNSETTLED
import io.github.dewitweb.nasbackup.app.data.LockEntity
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import java.io.IOException

/** The rows of an imported database backup, after its migration to the current version. */
data class ImportedRows(
    val files: List<BackupFileEntity>,
    val index: List<ContentIndexEntity>,
    val locks: List<LockEntity>,
    val originals: List<io.github.dewitweb.nasbackup.app.indexing.NasOriginal> = emptyList(),
)

/** What an import added. Rows already known on this phone are kept as they are. */
data class ImportResult(
    /** Photos/videos not found on this phone yet whose NAS copy is there. */
    val onNas: Int,
    /** Photos/videos whose NAS copy is gone. */
    val goneFromNas: Int,
    val exclusions: Int,
    val index: Int,
    val locks: Int,
    /** Rows that were not taken over: chosen folders, unknown paths, or content this phone already knows. */
    val skipped: Int,
)

/**
 * Takes over a verified database backup into the live database without replacing it: the backup's photos/videos become
 * imported rows (key [IMPORTED_PREFIX] + old key, no phone URI) that the usual scan compares by content with this phone's
 * files ([io.github.dewitweb.nasbackup.app.data.settleMoves], [ImportReconciler]). Old MediaStore IDs and URIs mean nothing
 * on another phone, and name or size alone never carries over a backup or an exclusion.
 */
class DbImporter(private val database: BackupDatabase) {
    /** Reads the rows from [copy], an imported backup opened (and so migrated) by Room. */
    suspend fun read(copy: BackupDatabase): ImportedRows {
        val imports = copy.imports()
        return ImportedRows(imports.allFiles(), imports.allIndex(), imports.allLocks(), copy.nasOriginals().all())
    }

    /** NAS paths (with their size) whose presence [merge] needs: backed-up photos/videos and the content index. */
    fun nasChecks(rows: ImportedRows, photoBaseDir: String): Map<String, Long> {
        val base = RemotePaths.normalizeBaseDir(photoBaseDir)
        return buildMap {
            rows.index.filter { isUnder(it.remotePath, base) }.forEach { put(it.remotePath, it.size) }
            evidence(rows, base).forEach { put(it.remotePath!!, it.size) }
        }
    }

    /**
     * Adds the backup to the live database in one transaction. [present] tells for each path of [nasChecks] whether the
     * NAS has it. Only index entries on the NAS are added; existing rows, index entries and locks win. A NAS file proves no
     * backup of a row when another row, here or in the backup, has it as the copy of other content: the check knows only
     * its name and size.
     */
    suspend fun merge(rows: ImportedRows, photoBaseDir: String, present: Map<String, Boolean>): ImportResult {
        val base = RemotePaths.normalizeBaseDir(photoBaseDir)
        val imports = database.imports()
        if (rows.originals.isNotEmpty()) {
            database.runDurableTransaction { database.nasOriginals().importRestrictions(rows.originals) }
        }
        return database.withTransaction {
            val known = imports.knownSha256().toHashSet()
            val contents = (imports.allFiles() + rows.files).filter { it.status in PROVEN && it.remotePath != null }.groupBy({ it.remotePath!! }, { it.sha256 })
            val evidence = evidence(rows, base).filter { it.sha256 !in known }.map { row ->
                val onNas = present[row.remotePath] ?: throw IOException("NAS copy not checked")
                val otherContent = contents[row.remotePath].orEmpty().any { it != row.sha256 }
                row.imported(if (onNas && !otherContent) BackupStatus.PHONE_GONE else BackupStatus.BOTH_GONE, IMPORT_UNSETTLED)
                    .let { if (otherContent) it.copy(remotePath = null) else it }
            }
            val exclusions = rows.files
                .filter { it.source == MediaStoreScanner.SOURCE && it.status == BackupStatus.EXCLUDED && (it.sha256 == null || it.sha256 !in known) }
                .distinctBy { it.sha256 ?: it.key }
                .map { it.imported(BackupStatus.EXCLUDED, null).copy(remotePath = null) }
            val added = (evidence + exclusions).zip(imports.insertFiles(evidence + exclusions)).filter { it.second != -1L }.map { it.first }
            val index = imports.insertIndex(rows.index.filter { isUnder(it.remotePath, base) && present[it.remotePath] == true }).count { it != -1L }
            val addedKeys = added.mapTo(HashSet()) { it.key }
            val locks = rows.locks.mapNotNull { lock ->
                when (lock.scope) {
                    LockScope.NAS -> lock.takeIf { isUnder(it.id, base) }
                    LockScope.PHONE -> LockEntity(LockScope.PHONE, IMPORTED_PREFIX + lock.id).takeIf { it.id in addedKeys }
                }
            }
            val lockCount = imports.insertLocks(locks).count { it != -1L }
            ImportResult(
                onNas = added.count { it.status == BackupStatus.PHONE_GONE },
                goneFromNas = added.count { it.status == BackupStatus.BOTH_GONE },
                exclusions = added.count { it.status == BackupStatus.EXCLUDED },
                index = index,
                locks = lockCount,
                skipped = rows.files.size - added.size,
            )
        }
    }

    /** Backed-up photos/videos under the photo folder, one per content. */
    private fun evidence(rows: ImportedRows, base: String) = rows.files.filter {
        it.source == MediaStoreScanner.SOURCE && it.sha256 != null && it.status in WITH_NAS_COPY && it.remotePath?.let { p -> isUnder(p, base) } == true
    }.distinctBy { it.sha256 }

    private fun BackupFileEntity.imported(status: BackupStatus, lastError: String?) =
        copy(key = IMPORTED_PREFIX + key, uri = ImportedStorage.of(uri), status = status, attempts = 0, lastError = lastError)

    companion object {
        private val PROVEN = setOf(BackupStatus.DONE, BackupStatus.PHONE_GONE)
        private val WITH_NAS_COPY = setOf(BackupStatus.DONE, BackupStatus.PHONE_GONE, BackupStatus.NAS_GONE, BackupStatus.BOTH_GONE)

        /** A plain path below [base]: no empty, `.` or `..` parts. Paths from a backup are not trusted. */
        fun isUnder(path: String, base: String): Boolean {
            if (!path.startsWith("$base/") || path.any { it == '\u0000' || it == '\\' }) return false
            return path.removePrefix("$base/").split('/').none { it.isEmpty() || it == "." || it == ".." }
        }
    }
}

/** Whether NAS files are there, checked by name and size, listing each NAS folder once. Blocking. */
object NasPresence {
    /** Throws when [root] is not a folder on the NAS (e.g. an unmounted share): then nothing can be proven missing. */
    fun check(remote: RemoteFs, root: String, files: Map<String, Long>): Map<String, Boolean> {
        if (remote.stat(root)?.isDirectory != true) throw IOException("Photo folder not found on the NAS")
        return files.entries.groupBy { RemotePaths.parent(it.key) }.flatMap { (dir, items) ->
            val listed = if (remote.stat(dir)?.isDirectory == true) {
                remote.list(dir).filterNot { it.isDirectory }.associate { it.name to it.size }
            } else {
                emptyMap()
            }
            items.map { (path, size) -> path to (listed[path.substringAfterLast('/')] == size) }
        }.toMap()
    }
}

/**
 * The kind of storage of an imported photo/video, kept in its [BackupFileEntity.uri] instead of the phone's URI. A backup
 * stores no volume names or IDs: only whether the file was on the phone's own storage or on another volume (an SD card).
 * A file not found on this phone counts as missing only while that storage can be seen, see [ImportReconciler].
 */
object ImportedStorage {
    const val PRIMARY = "storage:primary"
    const val REMOVABLE = "storage:removable"

    /** The kind from a backup, which is not trusted; anything else is unknown (""). */
    fun of(uri: String): String = uri.takeIf { it == PRIMARY || it == REMOVABLE } ?: ""
}
