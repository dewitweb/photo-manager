// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import io.github.dewitweb.nasbackup.app.backup.VerifyResult
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.ContentIndexEntity
import io.github.dewitweb.nasbackup.app.data.DELETED_IN_APP
import io.github.dewitweb.nasbackup.app.data.IMPORTED_PREFIX
import io.github.dewitweb.nasbackup.app.data.IMPORT_UNSETTLED
import io.github.dewitweb.nasbackup.app.data.deletedInApp
import io.github.dewitweb.nasbackup.app.data.hasOlderCopy
import io.github.dewitweb.nasbackup.app.delete.PendingNasDelete
import io.github.dewitweb.nasbackup.app.gallery.PhonePresence
import io.github.dewitweb.nasbackup.app.gallery.PhonePresenceIndex
import io.github.dewitweb.nasbackup.app.source.MediaExclusions
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner

/**
 * Which copies of one photo/video a refresh in this process proved; UNKNOWN whenever that proof is missing, old or for
 * other content. NOT_BACKED_UP is no proof: the last phone scan saw the file and the app knows no backup of it. It is
 * derived for display only, never saved, and allows no action on the file.
 */
enum class DiffSide { PHONE_ONLY, NAS_ONLY, BOTH, NOT_BACKED_UP, UNKNOWN }

enum class DiffReason {
    NOT_BACKED_UP, BACKUP_FAILED, EXCLUDED, NOT_VERIFIED, PHONE_UNKNOWN, IMPORT_UNSETTLED, NO_PHONE_RECORD, NAS_MISSING,
    PHONE_MISSING, BOTH_MISSING,
}

/**
 * One compared item. [id] is the backup key, or `nas:<path>` for a NAS file known only from the content index (no row).
 * [deletedInApp]: a phone file the app trashed itself. [intentId]: the open queued NAS delete of [nasPath], shown apart
 * from [reason].
 */
data class DiffEntry(
    val id: String,
    val side: DiffSide,
    val reason: DiffReason?,
    val row: BackupFileEntity?,
    val nasPath: String?,
    val deletedInApp: Boolean,
    val intentId: String?,
    val viewOnly: Boolean = false,
    /** The user excluded this file from the backup. Display only: it changes no proof or saved comparison; see [marked]. */
    val excluded: Boolean = false,
) {
    /** [reason] as told to the user: a file without a NAS copy that the user excluded is not reported as a problem. */
    val shownReason: DiffReason?
        get() = reason.takeUnless { excluded && (it == DiffReason.NOT_BACKED_UP || it == DiffReason.BACKUP_FAILED || it == DiffReason.NAS_MISSING) }
}

/**
 * The comparison of the tracked files. [checkedAt] and [scannedAt]: the NAS check and phone scan of this process used,
 * null until a refresh. NAS files outside the backup records and the content index are not listed, so the NAS inventory
 * is never complete. [scope]: the NAS that check was for; a NAS-only delete chosen from this snapshot carries it.
 */
data class DiffSnapshot(
    val checkedAt: Long?,
    val scannedAt: Long?,
    val entries: List<DiffEntry>,
    val nasInventoryComplete: Boolean = false,
    val scope: String? = null,
    val cached: Boolean = false,
    val cacheProblem: DiffCacheProblem? = null,
    val inventoryScope: String? = null,
) {
    fun count(side: DiffSide): Int = entries.count { it.side == side }

    val intentionalNasOnly: Int get() = entries.count { it.side == DiffSide.NAS_ONLY && it.deletedInApp }
}

/**
 * This snapshot with the files that [exclusions] leave out of the backup marked. NOT_BACKED_UP says that a file still has to
 * be backed up, so an excluded file is not in it; it is UNKNOWN, like every other file without a proven side.
 */
fun DiffSnapshot.marked(exclusions: MediaExclusions): DiffSnapshot =
    if (exclusions.isEmpty) this else copy(
        entries = entries.map { entry ->
            when {
                entry.row == null || !exclusions.excludes(entry.row) -> entry
                entry.side == DiffSide.NOT_BACKED_UP ->
                    entry.copy(side = DiffSide.UNKNOWN, reason = entry.reason ?: DiffReason.NOT_BACKED_UP, excluded = true)
                else -> entry.copy(excluded = true)
            }
        },
    )

/** A refresh running, or why the last one did not check the NAS. */
data class DiffRefresh(val running: Boolean = false, val error: VerifyResult? = null, val phoneFailed: Boolean = false)

/** A row as a refresh saw it; its evidence counts only while the row is still exactly this. */
data class RowFingerprint(
    val source: String, val uri: String, val relativePath: String, val size: Long, val modifiedAt: Long, val capturedAt: Long,
    val status: BackupStatus, val remotePath: String?, val sha256: String?, val marker: String?,
) {
    companion object {
        fun of(row: BackupFileEntity) = RowFingerprint(
            row.source, row.uri, row.relativePath, row.size, row.modifiedAt, row.capturedAt, row.status, row.remotePath, row.sha256,
            if (row.deletedInApp) DELETED_IN_APP else row.lastError?.takeIf { it == IMPORT_UNSETTLED },
        )
    }
}

/** What one NAS check found for row [key]: [present] at [remotePath]; [status] is the row's status right after that check. */
data class NasFact(val key: String, val remotePath: String, val sha256: String?, val status: BackupStatus, val present: Boolean)

/**
 * The facts of one successful NAS check in this process, for the NAS set up as [scope]. [outside]: the rows (key to NAS
 * path) that check says nothing about because their copy is not in the NAS folder set up now; they stay UNKNOWN.
 */
data class NasEvidence(val scope: String, val at: Long, val facts: Map<String, NasFact>, val outside: Map<String, String> = emptyMap())

/** One applied phone scan of this process ([generation]) with the rows as they were then. */
data class PhoneEvidence(val generation: Long, val at: Long, val presence: PhonePresenceIndex, val rows: Map<String, RowFingerprint>)

/** The statuses a NAS check moves between; it never changes whether the phone file is there. */
private val CHECKED = setOf(BackupStatus.DONE, BackupStatus.NAS_GONE, BackupStatus.PHONE_GONE, BackupStatus.BOTH_GONE)

/** The statuses of a file that still has to be backed up; a failed upload and a retry move between them. */
private val WAITING = setOf(BackupStatus.PENDING, BackupStatus.FAILED)

private val BackupStatus.phoneGone get() = this == BackupStatus.PHONE_GONE || this == BackupStatus.BOTH_GONE

/**
 * This scan after a NAS check of the same refresh moved rows between DONE and NAS_GONE, or PHONE_GONE and BOTH_GONE. A
 * row keeps the scan's proof only when the check itself made that move ([nas] has its fact with the new status) and its
 * phone file, NAS path and content are still the ones of [scanned], the rows taken together with this scan. Every other
 * row keeps its old fingerprint, so a row changed in any other way, or not in the scan, stays UNKNOWN.
 */
fun PhoneEvidence.afterNasCheck(scanned: List<BackupFileEntity>, now: List<BackupFileEntity>, nas: NasEvidence): PhoneEvidence {
    val before = scanned.associateBy { it.key }
    val moved = now.mapNotNull { row ->
        val old = before[row.key] ?: return@mapNotNull null
        val fact = nas.facts[row.key] ?: return@mapNotNull null
        val byCheck = old.status != row.status && old.status in CHECKED && row.status in CHECKED &&
            old.status.phoneGone == row.status.phoneGone && fact.status == row.status
        val samePhysical = rows[row.key] == RowFingerprint.of(old) &&
            RowFingerprint.of(old).copy(status = row.status) == RowFingerprint.of(row) &&
            fact.remotePath == row.remotePath && fact.sha256 == row.sha256
        if (byCheck && samePhysical) row.key to RowFingerprint.of(row) else null
    }
    return if (moved.isEmpty()) this else copy(rows = rows + moved)
}

object DifferencesIndex {
    fun completePhoneScan(rows: List<BackupFileEntity>, phone: PhoneEvidence): Boolean =
        phone.rows == rows.filter { it.source == MediaStoreScanner.SOURCE }.associate { it.key to RowFingerprint.of(it) }

    fun completeNasCheck(rows: List<BackupFileEntity>, nas: NasEvidence): Boolean =
        rows.filter { it.status in CHECKED && it.remotePath != null }.all { row ->
            nas.outside[row.key] == row.remotePath ||
                nas.facts[row.key]?.let { it.remotePath == row.remotePath && it.sha256 == row.sha256 && it.status == row.status } == true
        }

    fun comparison(
        rows: List<BackupFileEntity>, index: List<ContentIndexEntity>, phone: PhoneEvidence, nas: NasEvidence, scope: String?,
    ): SavedComparison? {
        if (scope == null || scope != nas.scope || !completePhoneScan(rows, phone) || !completeNasCheck(rows, nas)) return null
        return SavedComparison.of(build(rows, index, phone, nas, scope, emptyList()))
    }

    fun currentProof(
        scope: String?, checkedAt: Long?, scannedAt: Long?, side: DiffSide, row: BackupFileEntity,
        phone: PhoneEvidence?, nas: NasEvidence?, provenRows: Map<String, RowFingerprint>,
        currentRows: List<BackupFileEntity>, latestPhone: PhoneEvidence?,
    ): Boolean {
        if (scope == null || phone == null || nas == null || latestPhone == null ||
            nas.scope != scope || nas.at != checkedAt || phone.at != scannedAt ||
            provenRows != currentRows.associate { it.key to RowFingerprint.of(it) }
        ) return false
        val path = row.remotePath ?: return false
        if (phone.rows[row.key] != RowFingerprint.of(row) ||
            (latestPhone.generation != phone.generation && latestPhone.rows[row.key] != RowFingerprint.of(row)) ||
            latestPhone.presence.of(path) != phone.presence.of(path)
        ) return false
        return build(currentRows, emptyList(), phone, nas, scope, emptyList()).entries.any {
            it.id == row.key && it.side == side && it.row?.let { row -> RowFingerprint.of(row) } == RowFingerprint.of(row)
        }
    }

    fun saved(
        rows: List<BackupFileEntity>,
        index: List<ContentIndexEntity>,
        scope: String?,
        intents: List<PendingNasDelete>,
        saved: SavedComparison,
        physicalPaths: List<String> = emptyList(),
        seen: Map<String, RowFingerprint> = emptyMap(),
        physicalSizes: Set<Long> = emptySet(),
    ): DiffSnapshot {
        val unknown = build(rows, index, null, null, scope, intents, physicalPaths, seen, physicalSizes)
        if (scope == null || scope != saved.scope) return unknown.copy(cacheProblem = DiffCacheProblem.SCOPE_CHANGED)
        return unknown.copy(
            checkedAt = saved.checkedAt, scannedAt = saved.scannedAt, scope = saved.scope, cached = true,
            entries = unknown.entries.map { entry ->
                val row = entry.row
                val previous = row?.let { saved.rows[it.key] }
                if (entry.side == DiffSide.UNKNOWN && row != null && previous != null && previous.fingerprint == RowFingerprint.of(row)) {
                    entry.copy(side = previous.side, reason = previous.reason)
                } else entry
            },
        )
    }

    /**
     * Compares every row with the evidence of this process. BOTH, PHONE_ONLY and NAS_ONLY need a NAS fact and a phone scan
     * for this very row (same status, NAS path and content) and, for the NAS, the NAS set up now ([scope]). Imports not
     * compared yet and NAS files without a row are always UNKNOWN. Files not backed up are NOT_BACKED_UP when [seen], the
     * rows whose files the last phone scan really saw, has this very row and no known NAS file ([index], [physicalSizes])
     * has its size; else UNKNOWN.
     */
    fun build(
        rows: List<BackupFileEntity>,
        index: List<ContentIndexEntity>,
        phone: PhoneEvidence?,
        nas: NasEvidence?,
        scope: String?,
        intents: List<PendingNasDelete>,
        physicalPaths: List<String> = emptyList(),
        seen: Map<String, RowFingerprint> = emptyMap(),
        physicalSizes: Set<Long> = emptySet(),
    ): DiffSnapshot {
        val checked = nas?.takeIf { scope != null && it.scope == scope }
        val open = intents.filterNot { it.state.terminal }.associateBy({ it.nasPath }, { it.id })
        val notBackedUp = notBackedUp(rows, seen, index.mapTo(HashSet(physicalSizes)) { it.size })
        val entries = rows.mapTo(ArrayList()) { row ->
            val entry = entry(row, phone, checked, open)
            if (row.key !in notBackedUp) entry
            else entry.copy(side = DiffSide.NOT_BACKED_UP, reason = entry.reason.takeIf { it == DiffReason.BACKUP_FAILED })
        }
        val tracked = rows.mapNotNullTo(HashSet()) { it.remotePath }
        (index.map { it.remotePath } + physicalPaths).distinct().filter { it !in tracked }.forEach { path ->
            entries += DiffEntry("nas:$path", DiffSide.UNKNOWN, DiffReason.NO_PHONE_RECORD, null, path, false, open[path])
        }
        return DiffSnapshot(checked?.at, phone?.at, entries, scope = checked?.scope, inventoryScope = scope)
    }

    /**
     * The keys of the photos/videos on the phone without a known backup. A file with a size of [nasSizes] (known NAS
     * files), of a restored record not compared yet, or of a backed-up file the scan did not see can be that same file, so
     * it is left out. A failed upload or a retry since the scan does not change which file it is.
     */
    private fun notBackedUp(rows: List<BackupFileEntity>, seen: Map<String, RowFingerprint>, nasSizes: Set<Long>): Set<String> {
        if (seen.isEmpty()) return emptySet()
        val maybeBackedUp = rows.filter { row ->
            row.lastError == IMPORT_UNSETTLED || row.key !in seen &&
                (row.remotePath != null && !row.hasOlderCopy || row.status == BackupStatus.DONE || row.status == BackupStatus.NAS_GONE)
        }.mapTo(HashSet(nasSizes)) { it.size }
        return rows.filter { row ->
            val now = RowFingerprint.of(row)
            val scanned = seen[row.key]
            row.source == MediaStoreScanner.SOURCE && row.status in WAITING && row.remotePath == null && now.marker == null &&
                scanned != null && scanned.status in WAITING && scanned.copy(status = row.status) == now && row.size !in maybeBackedUp
        }.mapTo(HashSet()) { it.key }
    }

    private fun entry(row: BackupFileEntity, phone: PhoneEvidence?, nas: NasEvidence?, open: Map<String, String>): DiffEntry {
        val path = row.remotePath
        val inApp = row.status == BackupStatus.PHONE_GONE && row.lastError == DELETED_IN_APP
        fun of(side: DiffSide, reason: DiffReason?) = DiffEntry(row.key, side, reason, row, path, inApp, path?.let { open[it] })
        when (row.status) {
            BackupStatus.PENDING -> return of(DiffSide.UNKNOWN, DiffReason.NOT_BACKED_UP)
            BackupStatus.FAILED -> return of(DiffSide.UNKNOWN, DiffReason.BACKUP_FAILED)
            BackupStatus.EXCLUDED -> return of(DiffSide.UNKNOWN, DiffReason.EXCLUDED)
            else -> {}
        }
        if (row.key.startsWith(IMPORTED_PREFIX) && row.lastError == IMPORT_UNSETTLED) return of(DiffSide.UNKNOWN, DiffReason.IMPORT_UNSETTLED)
        if (path == null) return of(DiffSide.UNKNOWN, DiffReason.NOT_BACKED_UP)
        val fact = nas?.facts?.get(row.key)?.takeIf { it.remotePath == path && it.sha256 == row.sha256 && it.status == row.status }
            ?: return of(DiffSide.UNKNOWN, DiffReason.NOT_VERIFIED)
        val presence = phone?.takeIf { it.rows[row.key] == RowFingerprint.of(row) }?.presence?.of(path) ?: PhonePresence.UNKNOWN
        if (presence == PhonePresence.UNKNOWN) return of(DiffSide.UNKNOWN, DiffReason.PHONE_UNKNOWN)
        val onPhone = presence == PhonePresence.PRESENT
        return when {
            row.status == BackupStatus.DONE && fact.present && onPhone -> of(DiffSide.BOTH, null)
            row.status == BackupStatus.NAS_GONE && !fact.present && onPhone -> of(DiffSide.PHONE_ONLY, DiffReason.NAS_MISSING)
            row.status == BackupStatus.PHONE_GONE && fact.present && !onPhone -> of(DiffSide.NAS_ONLY, DiffReason.PHONE_MISSING)
            row.status == BackupStatus.BOTH_GONE && !fact.present && !onPhone -> of(DiffSide.UNKNOWN, DiffReason.BOTH_MISSING)
            else -> of(DiffSide.UNKNOWN, DiffReason.NOT_VERIFIED)
        }
    }
}
