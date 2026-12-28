// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import androidx.room.withTransaction
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.DELETED_IN_APP
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.settings.BackupTargetState
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What the user swiped away: a phone item or a NAS file, with the user's answer if the dialog asked one. */
sealed interface DeleteTarget {
    data class Phone(val target: PhoneTarget, val choice: PhoneChoice? = null) : DeleteTarget
    data class Nas(val path: String, val choice: PhoneCopyChoice? = null) : DeleteTarget
}

/**
 * Loads the facts for [DeletePolicy] and carries out a [DeletePlan]: phone files to the Android trash first, then the
 * NAS file, then the database. Locks, shared NAS files and whether a NAS is set up are checked again right before deleting.
 * The app's own deletes update the database right away, under the same locks as the scans and the NAS check, so they are
 * never reported as files removed by another app. A trashed phone file that was backed up keeps its row as restore
 * evidence for the NAS copy ([io.github.dewitweb.nasbackup.app.data.BackupFileDao.forgetTrashed]).
 */
class DeleteExecutor(
    private val db: BackupDatabase,
    private val deleteOnNas: suspend (path: String) -> Unit,
    /** Checks after a failed delete whether the NAS file is gone anyway, so its rows can be updated. */
    private val existsOnNas: suspend (path: String) -> Boolean,
    private val trashPhone: suspend (uris: List<String>) -> Boolean,
    private val settings: suspend () -> NasSettings,
    /** Held by the media scan; held here while phone files are trashed and forgotten. */
    private val mediaScanLock: Mutex = Mutex(),
    /** Held by the NAS check and NAS moves; held here while a NAS file is deleted and forgotten. */
    private val nasLock: Mutex = Mutex(),
) {
    private val files get() = db.files()
    private val locks get() = db.locks()

    suspend fun decide(target: DeleteTarget): DeleteDecision = when (target) {
        is DeleteTarget.Phone -> DeletePolicy.phone(phoneFacts(target.target), effectiveDeleteMode(settings()), target.choice)
        is DeleteTarget.Nas -> nasFacts(target.path).let { facts ->
            target.choice?.let { DeletePolicy.nas(facts, it) } ?: DeletePolicy.nas(facts)
        }
    }

    suspend fun phoneFacts(target: PhoneTarget): PhoneFacts {
        val row = files.get(target.key)
        val remote = row?.remotePath
        return PhoneFacts(
            target = target,
            locked = locks.isLocked(LockScope.PHONE, target.key),
            status = row?.status,
            remotePath = remote,
            nasLocked = remote != null && locks.isLocked(LockScope.NAS, remote),
            nasSharedWithOthers = remote != null && files.byRemotePath(remote).any { it.key != target.key && !it.deletedInApp },
        )
    }

    suspend fun nasFacts(path: String): NasFacts = NasFacts(
        path = path,
        locked = locks.isLocked(LockScope.NAS, path),
        phoneCopies = files.byRemotePath(path).filterNot { it.status == BackupStatus.PHONE_GONE || it.status == BackupStatus.BOTH_GONE }.map {
            PhoneCopy(PhoneTarget(it.key, it.uri), locks.isLocked(LockScope.PHONE, it.key), inMediaStore = it.source == MediaStoreScanner.SOURCE)
        },
    )

    suspend fun execute(plan: DeletePlan): DeleteOutcome {
        val keys = plan.phone.mapTo(HashSet()) { it.key }
        if (keys.any { locks.isLocked(LockScope.PHONE, it) }) return DeleteOutcome.Locked
        var nasPath = plan.nasPath
        var kept = plan.nasKept
        if (nasPath != null) {
            val keepReason = when {
                settings().targetState == BackupTargetState.NONE -> NasKeepReason.NOT_CONFIGURED
                keys.isNotEmpty() && !allBackedUpTo(keys, nasPath) -> NasKeepReason.NOT_BACKED_UP
                locks.isLocked(LockScope.NAS, nasPath) -> NasKeepReason.LOCKED
                keys.isNotEmpty() && files.byRemotePath(nasPath).any { it.key !in keys && !it.deletedInApp } -> NasKeepReason.SHARED
                else -> null
            }
            if (keepReason != null) {
                if (keys.isEmpty()) {
                    return if (keepReason == NasKeepReason.NOT_CONFIGURED) DeleteOutcome.Failed(phoneTrashed = false) else DeleteOutcome.Locked
                }
                nasPath = null
                kept = keepReason
            }
        }
        if (keys.isNotEmpty()) {
            val trashed = mediaScanLock.withLock {
                trashPhone(plan.phone.map { it.uri }).also { if (it) files.forgetTrashed(keys.toList()) }
            }
            if (!trashed) return DeleteOutcome.Cancelled
        }
        if (nasPath != null) nasLock.withLock {
            try {
                deleteOnNas(nasPath)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val gone = try {
                    !existsOnNas(nasPath)
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Exception) {
                    false
                }
                if (!gone) return DeleteOutcome.Failed(phoneTrashed = keys.isNotEmpty(), cause = e)
            }
            forgetNasCopy(nasPath, plan.afterNas)
        }
        return DeleteOutcome.Done(phoneTrashed = keys.isNotEmpty(), nasDeleted = nasPath != null, nasKept = kept)
    }

    /** The NAS file is only deleted with phone files that are safe on it right now; the facts may have changed since the swipe. */
    private suspend fun allBackedUpTo(keys: Set<String>, nasPath: String) =
        keys.all { key -> files.get(key)?.let { it.status == BackupStatus.DONE && it.remotePath == nasPath } == true }

    /** Evidence of a file the user trashed in the app; it does not hold the NAS copy for a phone file. */
    private val BackupFileEntity.deletedInApp get() = status.isGone && lastError == DELETED_IN_APP

    /** No backup row may keep pointing at the deleted file: identical photos share one NAS file. */
    private suspend fun forgetNasCopy(path: String, after: AfterNasDelete) = db.withTransaction {
        db.contentIndex().deleteByPath(path)
        files.byRemotePath(path).forEach { row ->
            when {
                // Not on the phone any more: with the NAS copy deleted on purpose, nothing is left to restore.
                row.status == BackupStatus.PHONE_GONE || row.status == BackupStatus.BOTH_GONE -> files.delete(listOf(row.key))
                after == AfterNasDelete.EXCLUDE -> files.markExcluded(row.key)
                else -> files.markPending(row.key)
            }
        }
        locks.unlock(LockScope.NAS, path)
    }
}
