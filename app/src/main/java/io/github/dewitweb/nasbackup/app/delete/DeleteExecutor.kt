// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import androidx.room.withTransaction
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.DELETED_IN_APP
import io.github.dewitweb.nasbackup.app.data.IntentNote
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.data.hasOlderCopy
import io.github.dewitweb.nasbackup.app.settings.BackupTargetState
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.isInNasRoot
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.media.RemoveResultUnknown
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import io.github.dewitweb.nasbackup.core.remote.RemoveRefusedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * How long the delete of a last NAS copy waits for the NAS lock. A NAS check only lists folders, so it mostly ends well
 * within this time; a longer one, such as with a NAS that does not answer, should not keep the user's delete undecided.
 */
private const val NAS_LOCK_WAIT_MS = 30_000L

/** What the user swiped away: a phone item or a NAS file, with the user's answer if the dialog asked one. */
sealed interface DeleteTarget {
    /** [shownOnNas]: the question that [choice] answers told the user that the file is on the NAS. */
    data class Phone(val target: PhoneTarget, val choice: PhoneChoice? = null, val shownOnNas: Boolean = false) : DeleteTarget

    /** [confirmed]: the user confirmed the delete of this NAS file in a dialog; [choice] is the answer about its phone copies. */
    data class Nas(val path: String, val choice: PhoneCopyChoice? = null, val confirmed: Boolean = false) : DeleteTarget
}

/**
 * Enters the app's operation gate for one short step of a grouped delete; null while an app update holds it. The gate is
 * never held while Android's confirmation is on screen.
 */
fun interface DeleteGate {
    fun tryEnter(): AutoCloseable?
}

/**
 * Loads the facts for [DeletePolicy] and carries out a [DeletePlan]: phone files to the Android trash first, then the
 * NAS file, then the database. A NAS file deleted with its phone files is never deleted here: it is armed in the
 * [NasDeleteQueue] before Android is asked and waits there once every phone file is proven in the trash
 * ([NasDeleteRunner] deletes it when the NAS can be reached). Locks, shared NAS files and whether a NAS is set up are
 * checked again right before deleting.
 * The app's own deletes update the database right away, under the same locks as the scans and the NAS check, so they are
 * never reported as files removed by another app. A trashed phone file that was backed up keeps its row as restore
 * evidence for the NAS copy ([io.github.dewitweb.nasbackup.app.data.BackupFileDao.forgetTrashed]).
 */
class DeleteExecutor(
    private val db: BackupDatabase,
    /**
     * Sends the remove at most once, right after [beforeRemove] returned; when that throws, nothing is sent. Throws
     * [RemoveRefusedException] when the NAS refused the remove and [RemoveResultUnknown] when it failed in another way. A
     * file that is already gone needs no remove. It ends within a time limit.
     */
    private val deleteOnNas: suspend (path: String, beforeRemove: () -> Unit) -> Unit,
    /** Looks after a remove with an unknown result whether the NAS file is still there, only to tell the user; it ends within a time limit. */
    private val existsOnNas: suspend (path: String) -> Boolean,
    private val trashPhone: suspend (uris: List<String>) -> Boolean,
    private val settings: suspend () -> NasSettings,
    /** Held by the media scan; held here while phone files are trashed and forgotten. */
    private val mediaScanLock: Mutex = Mutex(),
    /** Held by the NAS check and NAS moves; held here while a NAS file is deleted and forgotten. */
    private val nasLock: Mutex = Mutex(),
    /** The actual MediaStore state of phone items ([PhoneTrash.state]); grouped deletes need it. */
    private val phoneState: (suspend (uris: List<String>) -> Map<String, PhoneItemState>)? = null,
    /** A fresh look at a NAS file, null when it does not exist; the last phone copy of a missing NAS file needs it. */
    private val statOnNas: (suspend (path: String) -> RemoteEntry?)? = null,
    private val maxUrisPerRequest: Int = PhoneTrash.MAX_URIS_PER_REQUEST,
    /**
     * Builds Android's confirmation for trash request [id] and returns the step that shows it and waits for the answer
     * ([PhoneTrash.request]); built under the gate, awaited outside it.
     */
    private val requestTrash: (id: String, uris: List<String>) -> (suspend () -> Boolean) = { _, uris -> { trashPhone(uris) } },
    /** Held by a backup run; the NAS copy of a missing file is only deleted while no backup runs. */
    private val runLock: Mutex? = null,
    /** NAS paths in restore lists; such a NAS copy is not deleted. Read under [mediaScanLock]. */
    private val restoring: () -> Set<String> = { emptySet() },
    /**
     * Removes the last NAS copy of a missing file; true only when the NAS acknowledged the remove. Like [deleteOnNas] it
     * calls [beforeRemove] and tells a refused or unknown remove
     * ([io.github.dewitweb.nasbackup.core.media.NasDeleter.deleteSoleCopy]). Without it such a copy is kept.
     */
    private val deleteSoleOnNas: (suspend (path: String, beforeRemove: () -> Unit) -> Boolean)? = null,
    /** Where a NAS file deleted with its phone files waits, and where every other remove is recorded; without it NAS files are kept. */
    private val queue: NasDeleteQueue? = null,
    /** A new approval or trash request id. */
    private val newRequestId: () -> String = { UUID.randomUUID().toString() },
    private val originalContent: suspend (String) -> OriginalContent? = { null },
    /** Shared by all deletes of this executor. */
    private val claims: DeleteClaims = DeleteClaims(),
    /** Whether an exclusion rule leaves this phone file out of the backup; null when the rules cannot be read. */
    private val excluded: suspend (BackupFileEntity) -> Boolean? = { false },
    /**
     * Called after each delete of a last NAS copy that held the NAS lock, also a failed one, once its locks are free: a
     * run of the [queue] may have found them taken. It must not suspend or throw.
     */
    private val soleCopyEnded: () -> Unit = {},
) {
    private val files get() = db.files()
    private val locks get() = db.locks()

    suspend fun isOriginal(path: String): Boolean = withContext(Dispatchers.IO) {
        db.nasOriginals().blocks(path, false)
    }

    /** Called only after the user confirmed the original warning. */
    suspend fun approveOriginal(plan: DeletePlan): DeletePlan? = withContext(Dispatchers.IO) {
        val path = plan.nasPath ?: return@withContext plan
        nasLock.withLock {
            if (!db.nasOriginals().blocks(path, false)) return@withLock plan
            val before = files.byRemotePath(path).sortedBy { it.key }
            val content = originalContent(path) ?: return@withLock null
            if (content.path != path || settings().deleteScope() != content.scope ||
                locks.isLocked(LockScope.NAS, path) || path in restoring() ||
                db.contentIndex().shasAt(path).any { it != content.sha256 } ||
                files.byRemotePath(path).sortedBy { it.key } != before
            ) return@withLock null
            plan.copy(original = OriginalApproval(content, before))
        }
    }

    private suspend fun originalStillApproved(plan: DeletePlan, path: String): Boolean {
        if (!db.nasOriginals().blocks(path, false)) return true
        val approved = plan.original ?: return false
        if (approved.content.path != path || settings().deleteScope() != approved.content.scope ||
            locks.isLocked(LockScope.NAS, path) || path in restoring() ||
            db.contentIndex().shasAt(path).any { it != approved.content.sha256 } ||
            files.byRemotePath(path).sortedBy { it.key } != approved.references
        ) return false
        return originalContent(path) == approved.content && settings().deleteScope() == approved.content.scope &&
            files.byRemotePath(path).sortedBy { it.key } == approved.references
    }

    /** A plan that deletes phone files and their NAS file gets the user's approval with the NAS set up now. */
    suspend fun decide(target: DeleteTarget): DeleteDecision = when (target) {
        is DeleteTarget.Phone -> settings().let { current ->
            DeletePolicy.phone(phoneFacts(target.target, current), effectiveDeleteMode(current), target.choice, target.shownOnNas)
        }
        is DeleteTarget.Nas -> nasFacts(target.path).let { facts ->
            target.choice?.let { DeletePolicy.nas(facts, it) } ?: DeletePolicy.nas(facts, target.confirmed)
        }
    }.let { decision ->
        if (decision is DeleteDecision.Delete && decision.plan.needsApproval) {
            DeleteDecision.Delete(decision.plan.copy(approval = approval()))
        } else {
            decision
        }
    }

    private val DeletePlan.needsApproval get() = phone.isNotEmpty() && nasPath != null && soleRef == null

    /** The approval of a delete the user chooses now; null (the NAS file is kept) when no valid NAS is set up. */
    private suspend fun approval(): NasApproval? = try {
        NasApproval(newRequestId(), settings().deleteScope())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    suspend fun phoneFacts(target: PhoneTarget, current: NasSettings): PhoneFacts {
        val row = files.get(target.key)
        val remote = row?.remotePath
        return PhoneFacts(
            target = target,
            locked = locks.isLocked(LockScope.PHONE, target.key),
            status = row?.status,
            remotePath = remote,
            inNasRoot = row?.isInNasRoot(current) == true,
            nasLocked = remote != null && locks.isLocked(LockScope.NAS, remote),
            // Every other row counts, also the evidence of a file trashed in the app: its restore needs the NAS file.
            nasSharedWithOthers = remote != null && files.byRemotePath(remote).any { it.key != target.key },
        )
    }

    suspend fun nasFacts(path: String): NasFacts = NasFacts(
        path = path,
        locked = locks.isLocked(LockScope.NAS, path),
        // A file changed since this backup is no phone copy of it.
        phoneCopies = files.byRemotePath(path).filterNot { it.status == BackupStatus.PHONE_GONE || it.status == BackupStatus.BOTH_GONE || it.hasOlderCopy }.map {
            PhoneCopy(
                PhoneTarget(it.key, it.uri), locks.isLocked(LockScope.PHONE, it.key),
                inMediaStore = it.source == MediaStoreScanner.SOURCE, excluded = excluded(it),
            )
        },
    )

    suspend fun execute(plan: DeletePlan): DeleteOutcome {
        if (plan.soleRef != null && plan.phone.isEmpty()) {
            return deleteSoleCopy(plan, plan.soleRef, plan.nasPath ?: return DeleteOutcome.Failed(phoneTrashed = false))
        }
        val keys = plan.phone.mapTo(HashSet()) { it.key }
        if (keys.any { locks.isLocked(LockScope.PHONE, it) }) return DeleteOutcome.Locked
        var nasPath = plan.nasPath
        var kept = plan.nasKept
        if (nasPath != null) {
            val keepReason = when {
                settings().targetState == BackupTargetState.NONE -> NasKeepReason.NOT_CONFIGURED
                keys.isNotEmpty() && plan.approval == null -> NasKeepReason.NOT_CONFIGURED
                keys.isNotEmpty() && !allBackedUpTo(keys, nasPath) -> NasKeepReason.NOT_BACKED_UP
                locks.isLocked(LockScope.NAS, nasPath) -> NasKeepReason.LOCKED
                keys.isNotEmpty() && files.byRemotePath(nasPath).any { it.key !in keys } -> NasKeepReason.SHARED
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
        // With phone files the NAS file is never deleted here: it waits in the queue once they are proven in the trash.
        // Phone files that need their backup are checked against it right before Android asks and after its answer.
        if (keys.isNotEmpty() && (nasPath != null || plan.requireBackup)) return executeQueued(plan)
        if (keys.isNotEmpty()) {
            val trashed = mediaScanLock.withLock {
                trashPhone(plan.phone.map { it.uri }).also { if (it) forgetTrashed(keys.toList()) }
            }
            if (!trashed) return DeleteOutcome.Cancelled
        }
        if (nasPath != null) nasLock.withLock {
            if (!originalStillApproved(plan, nasPath)) return DeleteOutcome.Failed(phoneTrashed = false)
            claims.nas().use { claim ->
                nasRefusal(plan, nasPath, claim)?.let { return it }
                currentCoroutineContext().ensureActive()
                // All checks passed: a remove once sent gets its answer and its record, also when the caller cancels.
                withContext(NonCancellable) {
                    removeFromNas(nasPath, plan.afterNas) { beforeRemove ->
                        deleteOnNas(nasPath, beforeRemove)
                        true
                    }
                }?.let { return it }
            }
        }
        return DeleteOutcome.Done(phoneTrashed = keys.isNotEmpty(), nasDeleted = nasPath != null, nasKept = kept)
    }

    /**
     * Sends the one remove of the NAS file at [path] with [send] and updates its rows; null when both are done. The remove
     * is recorded durably right before it goes out ([NasDeleteQueue.markDirectSent]); without that record nothing is sent.
     * The record stays open, and so blocks what needs this NAS file, until the NAS told what it did or the user closes it.
     * Runs under [nasLock] and is not cancellable, so [send] and [existsOnNas] must end by themselves.
     */
    private suspend fun removeFromNas(
        path: String, after: AfterNasDelete, send: suspend (beforeRemove: () -> Unit) -> Boolean,
    ): DeleteOutcome.Failed? {
        fun failed(cause: Throwable) = DeleteOutcome.Failed(phoneTrashed = false, cause = cause)
        val requests = queue ?: return failed(IllegalStateException("The NAS delete cannot be recorded"))
        val waiting: Set<String>
        val request = try {
            val rows = files.byRemotePath(path)
            waiting = rows.filter { excluded(it) == true }.mapTo(HashSet()) { it.key }
            requests.directDelete(path, after, rows.firstOrNull())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return failed(e)
        }
        var sent = false
        val removed = try {
            send {
                requests.markDirectSent(request)
                sent = true
            }
        } catch (e: Exception) {
            if (!sent) {
                if (e is CancellationException) throw e
                return failed(e)
            }
            if (e is RemoveRefusedException) {
                try {
                    requests.directRefused(request)
                } catch (r: Exception) {
                    // The request stays open: the phone file is kept until the user closes it.
                    e.addSuppressed(r)
                }
                return failed(e)
            }
            val unknown = recordUnknown(requests, request, path, e)
            if (e is CancellationException) throw e
            return failed(if (stillOnNas(path) == true) e as? RemoveResultUnknown ?: RemoveResultUnknown(e) else unknown)
        }
        if (!removed) {
            val unconfirmed = IllegalStateException("The NAS did not confirm the delete")
            return failed(if (sent) recordUnknown(requests, request, path, unconfirmed) else unconfirmed)
        }
        // The file was already gone: no remove was sent, so there is no request to end.
        if (!sent) return try {
            forgetNasCopy(path, after, waiting)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed(NasCopyUnrecorded(e))
        }
        return when (val outcome = requests.directAcked(request) { forgetNasCopy(path, after, waiting) }) {
            AckOutcome.Done -> null
            is AckOutcome.Unrecorded -> failed(NasCopyUnrecorded(outcome.cause))
            is AckOutcome.Unknown -> failed(NasCopyUnrecorded(outcome.cause))
        }
    }

    /** Whether the NAS file at [path] is there after a remove without an answer; null when the NAS does not tell. */
    private suspend fun stillOnNas(path: String): Boolean? = try {
        existsOnNas(path)
    } catch (_: Exception) {
        null
    }

    /** No row may prove a backup with the NAS file at [path] any more until a NAS check finds it. */
    private suspend fun recordUnknown(requests: NasDeleteQueue, request: DirectNasDelete, path: String, cause: Exception): NasDeleteUnknown {
        val unknown = NasDeleteUnknown(cause)
        // Each on its own: the open request alone already blocks a phone delete that needs this NAS file.
        try {
            requests.directUnknown(request)
        } catch (e: Exception) {
            unknown.addSuppressed(e)
        }
        try {
            files.nasCopyUnknown(path)
        } catch (e: Exception) {
            unknown.addSuppressed(e)
        }
        return unknown
    }

    /**
     * Why the NAS file at [path] must stay now, or null with everything it is used for in [claim]. Runs under [nasLock],
     * which it may have waited for during a whole backup, so its lock and the rows are read again.
     */
    private suspend fun nasRefusal(plan: DeletePlan, path: String, claim: DeleteClaims.Claim): DeleteOutcome? {
        fun refused(phoneCopyGone: Boolean) = DeleteOutcome.Failed(phoneTrashed = false, cause = NasDeleteRefused(phoneCopyGone))
        if (!claim.path(path)) return refused(phoneCopyGone = false)
        if (locks.isLocked(LockScope.NAS, path)) return DeleteOutcome.Locked
        if (queue?.openOn(path) == true) return DeleteOutcome.Failed(phoneTrashed = false, cause = NasDeleteOpen())
        val keys = files.byRemotePath(path).map { it.key } + plan.keptOnPhone
        if (!keys.all(claim::key)) return refused(phoneCopyGone = false)
        val gone = plan.keptOnPhone.any { key ->
            val status = files.get(key)?.status
            status == null || status == BackupStatus.PHONE_GONE || status == BackupStatus.BOTH_GONE
        }
        return if (gone) refused(phoneCopyGone = true) else null
    }

    /**
     * One swipe that deletes phone files and their NAS file, or phone files that need their backup
     * ([DeletePlan.requireBackup]): the grouped delete of this one plan, under the operation ticket the caller holds.
     * Only a NAS file whose every phone file is proven in the trash is queued.
     */
    private suspend fun executeQueued(plan: DeletePlan): DeleteOutcome {
        val report = executeBatch(BatchPlan(listOf(plan))) { AutoCloseable {} }
        val cause = report.causes.firstOrNull()
        val result = report.results.singleOrNull()
        if (report.phone.any { it.fate == PhoneFate.UNCONFIRMED }) {
            return DeleteOutcome.Failed(phoneTrashed = result != null, cause = TrashUnknown(cause))
        }
        if (result == null) {
            val unproven = report.phone.firstOrNull { plan.requireBackup && it.fate == PhoneFate.SKIPPED && it.note in BatchReport.UNPROVEN }
            return when {
                unproven != null -> DeleteOutcome.Failed(phoneTrashed = false, cause = BackupUnproven(unproven.note!!))
                report.phone.any { it.note == BatchNote.LOCKED } -> DeleteOutcome.Locked
                report.causes.isEmpty() && report.phone.isNotEmpty() && report.phone.all { it.fate == PhoneFate.DECLINED } -> DeleteOutcome.Cancelled
                else -> DeleteOutcome.Failed(phoneTrashed = false, cause = cause ?: IllegalStateException("No phone file is in the trash"))
            }
        }
        val outcome = result.outcome
        if (outcome !is DeleteOutcome.Done) return outcome
        if (result.plan.phone.size != plan.phone.size) {
            return DeleteOutcome.Failed(phoneTrashed = true, cause = cause ?: IllegalStateException("Not every phone file is in the trash; the NAS file is kept"))
        }
        if (outcome.nasQueued || plan.nasPath == null) return outcome
        val kept = when (report.nas.singleOrNull()?.note) {
            BatchNote.SHARED -> NasKeepReason.SHARED
            BatchNote.LOCKED -> NasKeepReason.LOCKED
            BatchNote.NOT_BACKED_UP, BatchNote.CHANGED -> NasKeepReason.NOT_BACKED_UP
            BatchNote.NOT_CONFIGURED -> NasKeepReason.NOT_CONFIGURED
            else -> null
        }
        return if (kept != null) {
            DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false, nasKept = kept)
        } else {
            DeleteOutcome.Failed(phoneTrashed = true, cause = cause ?: IllegalStateException("The NAS file is kept"))
        }
    }

    /**
     * Deletes the NAS copy of a file another app removed from the phone ([DeletePlan.soleRef]). It runs only when no backup
     * and no scan runs and under the NAS lock, so no upload, search save, restore record or NAS check can tie a row to the
     * file meanwhile. Only the NAS lock is waited for, up to [NAS_LOCK_WAIT_MS] as a NAS check often follows a delete. It is
     * taken first, so nothing else is held while waiting; the others are only tried, so their other order elsewhere cannot
     * block. Everything is read after the wait. Right before the delete: the row is still that missing file and the
     * only use of the NAS file, no restore of it is queued, its base folder is there and the NAS file is unchanged since the
     * user saw it. The NAS file is deleted first and forgotten only when the NAS acknowledged the remove; a file that looks
     * gone (an unmounted share) is never taken as deleted. A remove without a known result, and a failed record: see
     * [removeFromNas].
     */
    private suspend fun deleteSoleCopy(plan: DeletePlan, ref: String, path: String): DeleteOutcome {
        fun kept(why: String) = DeleteOutcome.Failed(phoneTrashed = false, cause = IllegalStateException(why))
        fun busy(why: String) = DeleteOutcome.Failed(phoneTrashed = false, cause = NasDeleteBusy(why))
        val pin = plan.nasPin ?: return kept("The NAS copy was not read when it was shown")
        val stat = statOnNas ?: return kept("NAS checks are not set up")
        val run = runLock
        // A backup holds the NAS lock for long: no use to wait for it.
        if (run?.isLocked == true) return busy("A backup runs")
        // Set inside the time limit, which can end right after the lock was obtained.
        var nasLocked = false
        try {
            withTimeoutOrNull(NAS_LOCK_WAIT_MS) {
                nasLock.lock()
                nasLocked = true
            }
            if (!nasLocked) return busy("A NAS check runs")
            if (run != null && !run.tryLock()) return busy("A backup runs")
            try {
                if (!mediaScanLock.tryLock()) return busy("A scan runs")
                try {
                    soleCopyProblem(ref, path, pin, stat)?.let { return DeleteOutcome.Failed(phoneTrashed = false, cause = it) }
                    if (!originalStillApproved(plan, path)) {
                        return DeleteOutcome.Failed(phoneTrashed = false, cause = SoleCopyKept(SoleCopyKeep.ORIGINAL))
                    }
                    val remove = deleteSoleOnNas ?: return kept("The NAS delete cannot be confirmed")
                    currentCoroutineContext().ensureActive()
                    // All checks passed: a remove once sent gets its answer and its record, also when the caller cancels.
                    return withContext(NonCancellable) { removeFromNas(path, plan.afterNas) { beforeRemove -> remove(path, beforeRemove) } }
                        ?: DeleteOutcome.Done(phoneTrashed = false, nasDeleted = true)
                } finally {
                    mediaScanLock.unlock()
                }
            } finally {
                run?.unlock()
            }
        } finally {
            if (nasLocked) {
                nasLock.unlock()
                soleCopyEnded()
            }
        }
    }

    /** Why the NAS copy of [ref] must stay now, or null. Runs under the locks of [deleteSoleCopy]; takes none itself. */
    private suspend fun soleCopyProblem(ref: String, path: String, pin: NasPin, stat: suspend (String) -> RemoteEntry?): Exception? {
        val current = settings()
        val row = files.byRemotePath(path).singleOrNull()
        return when {
            current.targetState == BackupTargetState.NONE -> IllegalStateException("No NAS is set up")
            locks.isLocked(LockScope.NAS, path) -> SoleCopyKept(SoleCopyKeep.LOCKED)
            queue?.openOn(path) == true -> NasDeleteOpen()
            row == null || row.key != ref || row.status != BackupStatus.PHONE_GONE || row.sha256 == null ->
                SoleCopyKept(SoleCopyKeep.CHANGED)
            // Its own content is no other use; other content indexed at this path is.
            db.contentIndex().shasAt(path).any { it != row.sha256 } -> SoleCopyKept(SoleCopyKeep.CHANGED)
            path in restoring() -> SoleCopyKept(SoleCopyKeep.RESTORING)
            !nasBaseFolderThere(current, path, stat) -> IllegalStateException("The NAS base folder cannot be seen")
            else -> stat(path).let { e ->
                if (e == null || e.isDirectory || e.size != pin.size || e.modifiedAt?.toEpochMilli() != pin.modifiedAt) {
                    SoleCopyKept(SoleCopyKeep.CHANGED)
                } else {
                    null
                }
            }
        }
    }

    /**
     * Deleting the copy that is left of a file another app removed; [snapshot] is the row as the user saw it. Decided on
     * the current row, never on an older backed-up state. The NAS copy of a file gone from the phone is only deleted when
     * no other backup row uses it. The phone file of a missing NAS copy follows the swipe rules, so a lock or "only when
     * on the NAS" still blocks it; there is no NAS file left to delete.
     */
    suspend fun decideSurvivor(snapshot: BackupFileEntity): SurvivorDecision {
        val row = files.get(snapshot.key)
        if (row == null || row.status != snapshot.status || row.remotePath != snapshot.remotePath || row.sha256 != snapshot.sha256 || row.uri != snapshot.uri) {
            return SurvivorDecision.Blocked(SurvivorBlock.CHANGED)
        }
        return when (row.status) {
            BackupStatus.PHONE_GONE -> {
                val path = row.remotePath ?: return SurvivorDecision.Blocked(SurvivorBlock.CHANGED)
                when {
                    locks.isLocked(LockScope.NAS, path) -> SurvivorDecision.Blocked(SurvivorBlock.LOCKED)
                    files.byRemotePath(path).any { it.key != row.key } -> SurvivorDecision.Blocked(SurvivorBlock.SHARED)
                    else -> SurvivorDecision.Confirm(DeletePlan(nasPath = path, soleRef = row.key))
                }
            }
            BackupStatus.NAS_GONE -> {
                if (row.source != MediaStoreScanner.SOURCE) return SurvivorDecision.Blocked(SurvivorBlock.UNSUPPORTED)
                val target = PhoneTarget(row.key, row.uri)
                val current = settings()
                when (DeletePolicy.phone(phoneFacts(target, current), effectiveDeleteMode(current))) {
                    DeleteDecision.Locked -> SurvivorDecision.Blocked(SurvivorBlock.LOCKED)
                    DeleteDecision.NotOnNas -> SurvivorDecision.Blocked(SurvivorBlock.NOT_ON_NAS)
                    else -> SurvivorDecision.Confirm(DeletePlan(phone = listOf(target), soleRef = row.key, missingNasPath = row.remotePath))
                }
            }
            else -> SurvivorDecision.Blocked(SurvivorBlock.CHANGED)
        }
    }

    /**
     * The grouped Phone-tab delete of [targets]; see [DeletePolicy.phones]. Its NAS deletes share one approval.
     * [shownOnNas] comes from the question that [choice] answers.
     */
    suspend fun decide(targets: List<PhoneTarget>, choice: PhoneChoice? = null, shownOnNas: Set<String> = emptySet()): BatchDecision {
        val current = settings()
        val mode = effectiveDeleteMode(current)
        val facts = targets.distinctBy { it.key }.map { target ->
            val facts = phoneFacts(target, current)
            val refs = facts.remotePath?.let { path -> files.byRemotePath(path).mapTo(HashSet()) { it.key } }
            BatchPhoneFacts(facts, refs.orEmpty())
        }
        val decision = DeletePolicy.phones(facts, mode, choice, shownOnNas)
        if (decision !is BatchDecision.Delete || decision.plan.plans.none { it.needsApproval }) return decision
        val approval = approval()
        val plans = decision.plan.plans.map { if (it.needsApproval) it.copy(approval = approval) else it }
        return BatchDecision.Delete(decision.plan.copy(plans = plans))
    }

    /** A plan of a grouped delete as checked right before Android is asked. */
    private class Prepared(
        val plan: DeletePlan,
        val phone: List<PhoneTarget>,
        val before: Map<String, PhoneItemState>,
        /** The backup row per phone key; it proves the NAS copy. */
        val rows: Map<String, BackupFileEntity?>,
        val nasPath: String?,
        /** Why the NAS file is kept; set before Android is asked. */
        var nasNote: BatchNote?,
    ) {
        /** The queued NAS delete armed for [nasPath]. */
        var intentId: String? = null
    }

    /** One Android trash request [id] of a grouped delete with its items and their state before the request. */
    private class Chunk(val id: String, val items: List<Pair<PhoneTarget, PhoneItemState>>)

    /**
     * Runs a grouped delete: the same checks as [execute] per plan, phone files to the Android trash in requests of at
     * most [maxUrisPerRequest] items. A NAS file to delete with them is armed in the [queue] before the first request,
     * with every phone item and the request that asks for it; it waits for the NAS only when MediaStore reports every
     * one of them in the trash with the content it had. Anything less keeps the NAS file.
     *
     * Neither [gate] nor the scan lock is held while Android's confirmation is on screen; everything is checked again
     * after it. Each step (the first checks with the arming, each request with its checks, each record) enters [gate] on
     * its own; a closed gate stops the delete there. Only MediaStore's actual trash state counts, never the dialog's
     * answer. A request that was never asked cancels the queued NAS deletes that wait for it.
     *
     * A phone item of a [DeletePlan.requireBackup] plan is only asked for while its backup row is of the file on the
     * phone. When that no longer holds after Android's answer, the item is reported as in the trash without a backup.
     */
    suspend fun executeBatch(batch: BatchPlan, gate: DeleteGate): BatchReport {
        val readPhone = phoneState ?: return BatchReport.none(batch, PhoneFate.NOT_RUN, BatchNote.UNAVAILABLE)
        val causes = ArrayList<Throwable>()
        val fates = LinkedHashMap<String, PhoneItemReport>()
        batch.skipped.forEach { (key, why) -> fates[key] = PhoneItemReport(key, PhoneFate.SKIPPED, why.note) }

        val started = try {
            gate.enter {
                val prepared = prepare(batch, readPhone, fates, causes)
                val chunks = chunk(prepared)
                arm(prepared, chunks)
                prepared to chunks
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Nothing was asked or deleted yet; what was armed is cancelled again.
            return BatchReport.none(batch, PhoneFate.NOT_RUN, BatchNote.FAILED, e)
        } ?: return BatchReport.none(batch, PhoneFate.NOT_RUN, BatchNote.UPDATE_PENDING)
        val (prepared, chunks) = started

        val unrecorded = HashSet<String>()
        val unbacked = HashSet<String>()
        val waiting = trashInChunks(prepared, chunks, gate, readPhone, fates, unrecorded, unbacked, causes)

        val nas = prepared.mapNotNull { p ->
            val path = p.nasPath ?: return@mapNotNull null
            when {
                p.nasNote != null -> NasFileReport(path, deleted = false, note = p.nasNote)
                p.intentId in waiting -> NasFileReport(path, deleted = false, queued = true)
                else -> NasFileReport(path, deleted = false, note = keptNote(p, fates))
            }
        }

        val results = prepared.mapNotNull { p ->
            val trashed = p.phone.filter { fates[it.key]?.fate == PhoneFate.TRASHED }
            if (trashed.isEmpty()) return@mapNotNull null
            val plan = p.plan.copy(phone = trashed, nasPath = null)
            if (p.plan.soleRef != null && trashed.any { it.key in unrecorded }) {
                // In the trash, but the row still says missing NAS copy: never reported as done.
                DeleteResult(plan, DeleteOutcome.Failed(phoneTrashed = true, cause = PhoneCopyUnrecorded()))
            } else if (trashed.any { it.key in unbacked }) {
                DeleteResult(plan, DeleteOutcome.Failed(phoneTrashed = true, cause = TrashedWithoutBackup()))
            } else {
                DeleteResult(
                    plan,
                    DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false, nasKept = p.plan.nasKept, nasQueued = p.intentId in waiting),
                )
            }
        }
        val order = batch.skipped.keys + batch.plans.flatMap { plan -> plan.phone.map { it.key } }
        return BatchReport(
            phone = order.distinct().map { fates[it] ?: PhoneItemReport(it, PhoneFate.NOT_RUN) },
            nas = nas,
            results = results,
            causes = causes,
        )
    }

    private inline fun <T> DeleteGate.enter(block: () -> T): T? = tryEnter()?.use { block() }

    /** Why the NAS file of [p] did not get to wait for the NAS, from what happened to its phone items. */
    private fun keptNote(p: Prepared, fates: Map<String, PhoneItemReport>): BatchNote {
        val reports = p.phone.map { fates[it.key] }
        reports.firstNotNullOfOrNull { r ->
            r?.note?.takeIf { it == BatchNote.RECORD_FAILED || it == BatchNote.UPDATE_PENDING || it == BatchNote.QUERY_FAILED }
        }?.let { return it }
        return when {
            reports.any { it?.fate != PhoneFate.TRASHED } -> BatchNote.PHONE_NOT_TRASHED
            reports.any { it?.note == BatchNote.CHANGED } -> BatchNote.CHANGED
            else -> BatchNote.FAILED
        }
    }

    /** Checks each plan again like [execute] does; a plan that is no longer valid is dropped, the others stay. */
    private suspend fun prepare(
        batch: BatchPlan,
        readPhone: suspend (List<String>) -> Map<String, PhoneItemState>,
        fates: MutableMap<String, PhoneItemReport>,
        causes: MutableList<Throwable>,
    ): List<Prepared> {
        val current = settings()
        val configured = current.targetState != BackupTargetState.NONE
        var queryFailed = false
        val states = try {
            readPhone(batch.plans.flatMap { plan -> plan.phone.map { it.uri } })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            causes += e
            queryFailed = true
            emptyMap()
        }
        return batch.plans.mapNotNull { plan ->
            val phone = ArrayList<PhoneTarget>()
            val before = HashMap<String, PhoneItemState>()
            var dropped: BatchNote? = null
            for (target in plan.phone) {
                val state = states[target.uri]
                val note = when {
                    locks.isLocked(LockScope.PHONE, target.key) -> BatchNote.LOCKED
                    state == null && queryFailed -> BatchNote.QUERY_FAILED
                    state == null || state.trashed -> BatchNote.GONE
                    plan.requireBackup -> backupNote(target, state, files.get(target.key), current)
                    else -> null
                }
                if (note != null) {
                    fates[target.key] = PhoneItemReport(target.key, PhoneFate.SKIPPED, note)
                    if (dropped == null || note == BatchNote.LOCKED) dropped = note
                } else {
                    phone += target
                    before[target.key] = state!!
                }
            }
            val path = plan.nasPath
            if (phone.isEmpty()) {
                return@mapNotNull path?.let { Prepared(plan, phone, before, emptyMap(), it, BatchNote.PHONE_NOT_TRASHED) }
            }
            if (path == null) return@mapNotNull Prepared(plan, phone, before, emptyMap(), null, null)
            val rows = phone.associate { it.key to files.get(it.key) }
            val note = when {
                !configured -> BatchNote.NOT_CONFIGURED
                // A phone file of this NAS copy stays on the phone, so the NAS copy stays too.
                dropped != null -> if (dropped == BatchNote.LOCKED) BatchNote.LOCKED else BatchNote.PHONE_NOT_TRASHED
                rows.values.any { it == null || it.status != BackupStatus.DONE || it.remotePath != path || it.sha256 == null || !it.isInNasRoot(current) } ->
                    BatchNote.NOT_BACKED_UP
                phone.any { t -> rows[t.key]!!.let { it.size != before[t.key]!!.size || it.modifiedAt != before[t.key]!!.modifiedAt } } -> BatchNote.CHANGED
                locks.isLocked(LockScope.NAS, path) -> BatchNote.LOCKED
                files.byRemotePath(path).any { it.key !in rows } -> BatchNote.SHARED
                else -> null
            }
            Prepared(plan, phone, before, rows, path, note)
        }
    }

    /** Why [row] does not prove that [target], as MediaStore reports it in [state], is safe on the NAS; null when it does. */
    private fun backupNote(target: PhoneTarget, state: PhoneItemState, row: BackupFileEntity?, current: NasSettings): BatchNote? = when {
        row == null || row.status != BackupStatus.DONE || row.remotePath == null || row.sha256 == null || !row.isInNasRoot(current) ->
            BatchNote.NOT_BACKED_UP
        row.uri != target.uri || row.size != state.size || row.modifiedAt != state.modifiedAt -> BatchNote.CHANGED
        else -> null
    }

    /** The trash requests, NAS groups kept together where they fit; each gets its own id before anything is armed. */
    private fun chunk(prepared: List<Prepared>): List<Chunk> {
        val chunks = ArrayList<List<Pair<PhoneTarget, PhoneItemState>>>()
        var current = ArrayList<Pair<PhoneTarget, PhoneItemState>>()
        for (p in prepared) {
            val unit = p.phone.map { it to p.before.getValue(it.key) }
            if (unit.isEmpty()) continue
            if (current.size + unit.size > maxUrisPerRequest && current.isNotEmpty()) {
                chunks += current
                current = ArrayList()
            }
            for (part in unit.chunked(maxUrisPerRequest)) {
                if (current.size + part.size > maxUrisPerRequest) {
                    chunks += current
                    current = ArrayList()
                }
                current += part
            }
        }
        if (current.isNotEmpty()) chunks += current
        return chunks.map { Chunk(newRequestId(), it) }
    }

    /**
     * Arms the NAS delete of each plan whose checks passed, once, before the first request: per approval, with every
     * phone item and the id of the request that asks for it. A NAS file that is not armed is kept ([Prepared.nasNote]).
     * On an error what was armed is cancelled again.
     */
    private suspend fun arm(prepared: List<Prepared>, chunks: List<Chunk>) {
        val ready = prepared.filter { it.nasPath != null && it.nasNote == null }
        if (ready.isEmpty()) return
        val q = queue
        if (q == null) {
            ready.forEach { it.nasNote = BatchNote.UNAVAILABLE }
            return
        }
        val requestOf = chunks.flatMap { c -> c.items.map { it.first.key to c.id } }.toMap()
        val armed = ArrayList<String>()
        try {
            for ((approval, group) in ready.groupBy { it.plan.approval }) {
                if (approval == null) {
                    group.forEach { it.nasNote = BatchNote.NOT_CONFIGURED }
                    continue
                }
                val items = LinkedHashMap<Prepared, ArmItem>()
                for (p in group) {
                    val item = armItem(p, requestOf)
                    if (item == null) p.nasNote = BatchNote.CHANGED else items[p] = item
                }
                val result = q.arm(approval.id, approval.scope, items.values.toList())
                armed += result.armed.values
                for ((p, item) in items) {
                    val id = result.armed[item.nasPath]
                    if (id != null) {
                        p.intentId = id
                    } else {
                        p.nasNote = when (result.skipped[item.nasPath]) {
                            IntentNote.SCOPE_CHANGED -> BatchNote.NAS_CHANGED
                            IntentNote.ALREADY_QUEUED -> BatchNote.SHARED
                            IntentNote.REF_CHANGED -> BatchNote.CHANGED
                            else -> BatchNote.FAILED
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                try {
                    q.cancelArmed(armed, IntentNote.PHONE_NOT_TRASHED)
                } catch (c: Exception) {
                    e.addSuppressed(c)
                }
            }
            throw e
        }
    }

    /** The queued delete of [p]'s NAS file; null when its phone files do not all have one backup with the same content. */
    private fun armItem(p: Prepared, requestOf: Map<String, String>): ArmItem? {
        val path = p.nasPath ?: return null
        val rows = p.phone.map { p.rows[it.key] ?: return null }
        val first = rows.firstOrNull() ?: return null
        val sha = first.sha256 ?: return null
        if (rows.any { it.sha256 != sha || it.size != first.size }) return null
        val members = p.phone.map { t -> ArmMember(t.key, t.uri, requestOf[t.key] ?: return null, p.before.getValue(t.key)) }
        val original = p.plan.original?.content
        val approved = original != null && original.path == path && original.sha256 == sha && original.size == first.size &&
            original.scope == p.plan.approval?.scope
        return ArmItem(
            path, sha, first.size, path.substringAfterLast('/'), first.capturedAt, p.plan.afterNas, members,
            pin = original?.let { NasPin(it.size, it.modifiedAt) }, originalApproved = approved,
        )
    }

    /**
     * Asks Android per chunk and reads back the actual trash state of every item. Each chunk enters [gate] only to check
     * its items again and to build its request; Android's answer is awaited outside it. A closed gate builds no request
     * and asks no later chunk. After a declined or failed request the later chunks are not asked either. Each answer is
     * given to the [queue] with what MediaStore reports, in the same transaction as the record of the trashed items.
     * Returns the queued NAS deletes that now wait for the NAS; one that waits for a request never asked is cancelled.
     */
    private suspend fun trashInChunks(
        prepared: List<Prepared>,
        chunks: List<Chunk>,
        gate: DeleteGate,
        readPhone: suspend (List<String>) -> Map<String, PhoneItemState>,
        fates: MutableMap<String, PhoneItemReport>,
        /** Trashed phone keys whose rows could not be updated; their NAS files are kept. */
        unrecorded: MutableSet<String>,
        /** Trashed phone keys that needed their backup, but without proof of it after Android's answer. */
        unbacked: MutableSet<String>,
        causes: MutableList<Throwable>,
    ): Set<String> {
        val needBackup = prepared.filter { it.plan.requireBackup }.flatMapTo(HashSet()) { p -> p.phone.map { it.key } }
        // The backup rows that allowed each request.
        val approved = HashMap<String, BackupFileEntity>()
        // The claims of the chunk that runs, on the NAS copies its items rely on.
        val held = ArrayList<DeleteClaims.Claim>()
        fun release() {
            held.forEach { it.close() }
            held.clear()
        }
        // Last phone copies of missing NAS files, with the NAS path as the user saw it.
        val survivors = prepared.filter { it.plan.soleRef != null }.flatMap { p -> p.phone.map { it.key to p.plan.missingNasPath } }.toMap()
        val armed = prepared.filter { it.intentId != null }
        val intentOf = armed.flatMap { p -> p.phone.map { it.key to p.intentId!! } }.toMap()
        val requestOf = chunks.flatMap { c -> c.items.map { it.first.key to c.id } }.toMap()
        val asked = HashSet<String>()
        val waiting = HashSet<String>()
        try {
            var stopped = false
            var stopNote: BatchNote? = null
            for (c in chunks) {
                // The chunk before this one ended, however it did; the last one is released below.
                release()
                val planned = c.items
                if (stopped) {
                    planned.forEach { (t, _) -> fates[t.key] = PhoneItemReport(t.key, PhoneFate.NOT_RUN, stopNote) }
                    continue
                }
                var chunk = planned
                var ask: (suspend () -> Boolean)? = null
                var requestNote: BatchNote? = null
                var checkNote: BatchNote? = null
                val entered = gate.enter {
                    try {
                        chunk = recheck(planned, readPhone, fates, survivors, needBackup, approved, held)
                        // A NAS file whose phone item is left out stays: its queued delete ends before Android is asked.
                        val left = chunk.mapTo(HashSet()) { it.first.key }
                        val dropped = planned.mapNotNull { (t, _) -> intentOf[t.key]?.takeIf { t.key !in left } }.distinct()
                        if (dropped.isNotEmpty()) queue?.cancelArmed(dropped, IntentNote.PHONE_NOT_TRASHED)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        causes += e
                        checkNote = if (e is QueryFailed) BatchNote.QUERY_FAILED else BatchNote.FAILED
                    }
                    if (checkNote == null && chunk.isNotEmpty()) {
                        ask = try {
                            requestTrash(c.id, chunk.map { it.first.uri })
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            causes += e
                            requestNote = BatchNote.REQUEST_FAILED
                            null
                        }
                        if (ask != null) asked += c.id
                    }
                }
                val notAsked = if (entered == null) BatchNote.UPDATE_PENDING else checkNote
                if (notAsked != null) {
                    planned.forEach { (t, _) -> fates[t.key] = PhoneItemReport(t.key, PhoneFate.NOT_RUN, notAsked) }
                    stopped = true
                    stopNote = notAsked
                    continue
                }
                if (chunk.isEmpty()) continue
                val uris = chunk.map { it.first.uri }
                val answered = try {
                    ask?.invoke() ?: false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    causes += e
                    requestNote = BatchNote.REQUEST_FAILED
                    false
                }
                val states = try {
                    readPhone(uris)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    causes += e
                    null
                }
                val trashed = ArrayList<String>()
                for ((target, before) in chunk) {
                    val state = states?.get(target.uri)
                    fates[target.key] = when {
                        states == null -> PhoneItemReport(target.key, PhoneFate.UNCONFIRMED, BatchNote.QUERY_FAILED)
                        state?.trashed == true -> {
                            trashed += target.key
                            PhoneItemReport(target.key, PhoneFate.TRASHED, if (state.sameContent(before)) null else BatchNote.CHANGED)
                        }
                        // Asked, and MediaStore does not tell: not even a decline proves where the item is.
                        answered || (state == null && ask != null) ->
                            PhoneItemReport(target.key, PhoneFate.UNCONFIRMED, if (state == null) BatchNote.GONE else null)
                        else -> PhoneItemReport(target.key, PhoneFate.DECLINED, requestNote)
                    }
                }
                val q = queue
                val hasIntents = q != null && chunk.any { it.first.key in intentOf }
                if (trashed.isNotEmpty()) {
                    // Without proof until the rows were read again.
                    var unproven = trashed.filter { it in needBackup }
                    val recordNote = try {
                        val recorded = gate.enter {
                            if (hasIntents) keepOutside(prepared, chunk.mapTo(HashSet()) { it.first.key })
                            mediaScanLock.withLock {
                                // One transaction, so no row can lose its proof between the check and the record. The
                                // rows of unproven items stay as they are: they may be the only trace of a loss.
                                var failed = emptyList<String>()
                                val record: suspend () -> Unit = {
                                    db.withTransaction {
                                        if (unproven.isNotEmpty()) {
                                            val current = settings()
                                            failed = unproven.filterNot { key ->
                                                fates.getValue(key).note == null && stillBackedUp(approved[key], current)
                                            }
                                        }
                                        recordTrashed(trashed - failed.toSet())
                                    }
                                }
                                if (hasIntents) {
                                    waiting += q!!.onTrashResult(c.id, answered, states.orEmpty()) { record() }.waiting
                                } else {
                                    record()
                                }
                                unproven = failed
                            }
                        }
                        if (recorded == null) BatchNote.UPDATE_PENDING else null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        causes += e
                        BatchNote.RECORD_FAILED
                    }
                    unbacked += unproven
                    unproven.forEach { key -> fates[key] = fates.getValue(key).let { it.copy(note = it.note ?: BatchNote.NOT_BACKED_UP) } }
                    if (recordNote != null) {
                        // The items are in the trash all the same; only the database does not know it. Its queued NAS
                        // deletes stay ARMED: without a recorded proof only the user can let them go on.
                        unrecorded += trashed
                        trashed.forEach { key -> fates[key] = fates.getValue(key).copy(note = recordNote) }
                        stopped = true
                        stopNote = recordNote
                        continue
                    }
                } else if (hasIntents && (states != null || !answered)) {
                    // Nothing is in the trash: its queued NAS deletes end (declined, or not trashed). Without a readable
                    // state after an OK they stay ARMED for the user.
                    try {
                        q!!.onTrashResult(c.id, answered, states.orEmpty()) {}
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        causes += e
                    }
                }
                if (!answered) {
                    stopped = true
                    stopNote = requestNote
                }
            }
        } finally {
            // First and without suspending, so that no claim stays after an error or a cancellation.
            release()
            // A request that was never asked can prove nothing: the NAS deletes that wait for it end now.
            val never = armed.mapNotNull { p -> p.intentId?.takeIf { p.phone.any { requestOf[it.key] !in asked } } }
            val q = queue
            if (never.isNotEmpty() && q != null) {
                withContext(NonCancellable) {
                    try {
                        q.cancelArmed(never, IntentNote.PHONE_NOT_TRASHED)
                    } catch (e: Exception) {
                        causes += e
                    }
                }
            }
        }
        return waiting
    }

    /**
     * The NAS folder may have changed while Android asked about the phone files [asked]. A NAS copy that is not in the
     * folder set up now is kept: its queued delete ends.
     */
    private suspend fun keepOutside(prepared: List<Prepared>, asked: Set<String>) {
        val q = queue ?: return
        val current = settings()
        val outside = prepared.filter { p ->
            p.intentId != null && p.nasNote == null && p.phone.any { it.key in asked } &&
                p.rows.values.any { it == null || !current.isInNasRoot(it.source, p.nasPath) }
        }
        q.cancelArmed(outside.mapNotNull { it.intentId }, IntentNote.SCOPE_CHANGED)
        outside.forEach { it.nasNote = BatchNote.NOT_BACKED_UP }
    }

    /** Thrown by [recheck] when MediaStore could not be read; nothing of the chunk is asked then. */
    private class QueryFailed(cause: Throwable) : Exception(cause)

    /**
     * The items of a chunk that may still be asked for, under the gate right before the request is built. A locked,
     * vanished, already trashed or changed item is left out (and so keeps its NAS file). An item in [needBackup] is also
     * left out without a proven backup; see [claimBackup] for [approved] and [held].
     */
    private suspend fun recheck(
        chunk: List<Pair<PhoneTarget, PhoneItemState>>,
        readPhone: suspend (List<String>) -> Map<String, PhoneItemState>,
        fates: MutableMap<String, PhoneItemReport>,
        survivors: Map<String, String?>,
        needBackup: Set<String>,
        approved: MutableMap<String, BackupFileEntity>,
        held: MutableList<DeleteClaims.Claim>,
    ): List<Pair<PhoneTarget, PhoneItemState>> {
        val states = try {
            readPhone(chunk.map { it.first.uri })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw QueryFailed(e)
        }
        val current = settings()
        return chunk.filter { (target, before) ->
            val state = states[target.uri]
            val note = when {
                locks.isLocked(LockScope.PHONE, target.key) -> BatchNote.LOCKED
                state == null || state.trashed -> BatchNote.GONE
                !state.sameContent(before) -> BatchNote.CHANGED
                target.key in survivors -> survivorNote(target, state, survivors[target.key])
                target.key in needBackup -> claimBackup(target, state, current, approved, held)
                else -> null
            }
            if (note != null) fates[target.key] = PhoneItemReport(target.key, PhoneFate.SKIPPED, note)
            note == null
        }
    }

    /**
     * Why [target] has no backup to rely on now, or null: then its row is in [approved], and its key and NAS path stay
     * claimed in [held] against a delete of that NAS file. The key is claimed before the row is read: a NAS delete that
     * starts later finds it, and one under way (its rows stay DONE until the NAS answers) refuses it here.
     */
    private suspend fun claimBackup(
        target: PhoneTarget,
        state: PhoneItemState,
        current: NasSettings,
        approved: MutableMap<String, BackupFileEntity>,
        held: MutableList<DeleteClaims.Claim>,
    ): BatchNote? {
        val claim = claims.phone().also { held += it }
        if (!claim.key(target.key)) return BatchNote.NAS_DELETING
        // Read together: the user may close the open request now, which takes the proof from the row.
        val (row, deleteOpen) = db.withTransaction {
            val row = files.get(target.key)
            row to (row?.remotePath?.let { queue?.openOn(it) } == true)
        }
        val path = row?.remotePath
        val note = backupNote(target, state, row, current) ?: when {
            path == null || !claim.path(path) -> BatchNote.NAS_DELETING
            deleteOpen -> BatchNote.NAS_DELETE_OPEN
            else -> null
        }
        if (note != null) claim.close() else approved[target.key] = row!!
        return note
    }

    /**
     * Whether the content of [approved], the row before Android asked, still has a NAS copy. The app may have moved that
     * copy, and a scan may have seen the phone file go: then its row is PHONE_GONE, or resolved by another file with the
     * same content. A copy outside the NAS folder of [current], which may have changed while Android asked, is none.
     */
    private suspend fun stillBackedUp(approved: BackupFileEntity?, current: NasSettings): Boolean {
        val sha = approved?.sha256 ?: return false
        val now = files.get(approved.key) ?: return files.otherDone(sha, approved.key).any { it.isInNasRoot(current) }
        return (now.status == BackupStatus.DONE || now.status == BackupStatus.PHONE_GONE) && now.sha256 == sha && now.isInNasRoot(current)
    }

    /**
     * Why the last phone copy [target] must not be asked for now, or null: its row is no longer the missing NAS copy at
     * [missingPath] with this phone file, the NAS base folder cannot be seen, or the NAS copy is there again.
     */
    private suspend fun survivorNote(target: PhoneTarget, state: PhoneItemState, missingPath: String?): BatchNote? {
        val row = files.get(target.key)
        if (missingPath == null || row == null || row.status != BackupStatus.NAS_GONE || row.uri != target.uri ||
            row.remotePath != missingPath || row.size != state.size || row.modifiedAt != state.modifiedAt
        ) {
            return BatchNote.CHANGED
        }
        val stat = statOnNas ?: return BatchNote.UNAVAILABLE
        return try {
            when {
                !nasBaseFolderThere(settings(), missingPath, stat) -> BatchNote.UNKNOWN
                stat(missingPath) != null -> BatchNote.NAS_CHANGED
                else -> null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            BatchNote.UNKNOWN
        }
    }

    /**
     * [DeleteExecutor.execute] forgets trashed files under the scan lock it held across the dialog. A grouped delete does
     * not hold it, so a scan may have marked a trashed backed-up file as removed by another app meanwhile; such a row
     * gets the in-app marker too, so no warning is shown for a file the user deleted here. Also records a late answer
     * proven by the [NasDeleteQueue] after the delete itself ended.
     */
    internal suspend fun recordTrashed(keys: List<String>) {
        forgetTrashed(keys)
        keys.forEach { key ->
            val row = files.get(key) ?: return@forEach
            if (row.status == BackupStatus.PHONE_GONE && row.lastError == null && row.sha256 != null && row.remotePath != null) {
                files.upsert(listOf(row.copy(attempts = 0, lastError = DELETED_IN_APP)))
            }
        }
    }

    private suspend fun forgetTrashed(keys: List<String>) {
        val current = settings()
        files.forgetTrashed(keys) { it.isInNasRoot(current) }
    }

    /** The NAS file is only deleted with phone files that are safe on it right now; the facts may have changed since the swipe. */
    private suspend fun allBackedUpTo(keys: Set<String>, nasPath: String): Boolean {
        val current = settings()
        return keys.all { key ->
            files.get(key)?.let { it.status == BackupStatus.DONE && it.remotePath == nasPath && it.isInNasRoot(current) } == true
        }
    }

    /**
     * No backup row may keep pointing at the deleted file: identical photos share one NAS file. The rows [waiting] are
     * excluded by a rule: unless [after] says that no backup may follow, they become like new files, so the rule alone
     * keeps them from being uploaded and ending it is enough to back them up.
     */
    private suspend fun forgetNasCopy(path: String, after: AfterNasDelete, waiting: Set<String> = emptySet()) = db.withTransaction {
        db.contentIndex().deleteByPath(path)
        files.byRemotePath(path).forEach { row ->
            when {
                // Not on the phone any more: with the NAS copy deleted on purpose, nothing is left to restore.
                row.status == BackupStatus.PHONE_GONE || row.status == BackupStatus.BOTH_GONE -> files.delete(listOf(row.key))
                row.hasOlderCopy -> files.forgetOlderCopy(row.key)
                after == AfterNasDelete.EXCLUDE -> files.markExcluded(row.key)
                row.key in waiting -> {
                    files.markPending(row.key)
                    files.forgetOlderCopy(row.key)
                }
                else -> files.markPending(row.key)
            }
        }
        locks.unlock(LockScope.NAS, path)
    }

    /**
     * Forgets the NAS copy at [path] after the NAS acknowledged a queued remove; called inside the transaction that
     * completes the request. False (nothing forgotten) when the rows using it are no longer exactly [keys], gone from
     * the phone with content [sha256].
     */
    internal suspend fun forgetSent(path: String, after: AfterNasDelete, keys: Set<String>, sha256: String): Boolean {
        val rows = files.byRemotePath(path)
        if (rows.size != keys.size || rows.any { it.key !in keys || it.status != BackupStatus.PHONE_GONE || it.sha256 != sha256 }) return false
        forgetNasCopy(path, after)
        return true
    }
}

/** The phone file stays: [note] tells why its NAS copy cannot be relied on. */
class BackupUnproven(val note: BatchNote) : IllegalStateException("The phone file is kept: its backup is not proven ($note)")

/** Android was asked, but MediaStore does not tell whether the phone file is in the trash; reported, never hidden. */
class TrashUnknown(cause: Throwable?) : IllegalStateException("It is not known whether the phone file is in the trash", cause)

/**
 * The NAS file stays: a phone copy the user kept is gone ([phoneCopyGone]), or a phone delete that relies on this NAS
 * copy is under way.
 */
class NasDeleteRefused(val phoneCopyGone: Boolean) : IllegalStateException("The NAS file is kept (kept phone copy gone: $phoneCopyGone)")

/** Why the last NAS copy of a missing file stays; CHANGED: it changed since it was shown, or something else uses it now. */
enum class SoleCopyKeep { LOCKED, CHANGED, RESTORING, ORIGINAL }

/** The last NAS copy stays, for a reason found right before the remove. Nothing was sent. */
class SoleCopyKept(val reason: SoleCopyKeep) : IllegalStateException("The last NAS copy is kept: $reason")

/** The NAS file stays: a backup, a scan or other work with the NAS runs. Nothing was sent. */
class NasDeleteBusy(why: String) : IllegalStateException("The NAS file is kept: $why")

/** A remove was sent, but the NAS does not tell whether the file is gone; only a NAS check can. Reported, never hidden. */
class NasDeleteUnknown(cause: Throwable) : IllegalStateException("It is not known whether the NAS file was deleted", cause)

/** The phone file is in the trash, but the NAS copy is not proven to be of this version; reported, never hidden. */
class TrashedWithoutBackup : IllegalStateException("The phone file is in the trash without a proven backup of this version")

/** The NAS copy was deleted, but its backup row could not be updated; reported, never hidden. */
class NasCopyUnrecorded(cause: Throwable) : IllegalStateException("The NAS copy was deleted, but its backup row was not updated", cause)

/** The last phone copy is in the trash, but its backup row could not be updated; reported, never hidden. */
class PhoneCopyUnrecorded : IllegalStateException("The phone file is in the trash, but its backup row was not updated")

/**
 * Whether the base folder (photos or folders) that holds the NAS file [path] is there now: a share that is not mounted
 * shows no files, which must never count as deleted.
 */
internal suspend fun nasBaseFolderThere(settings: NasSettings, path: String, stat: suspend (String) -> RemoteEntry?): Boolean {
    val root = listOf(settings.photoBaseDir, settings.folderBaseDir).filter { it.isNotBlank() }.map(RemotePaths::normalizeBaseDir)
        .firstOrNull { path.startsWith("$it/") } ?: return false
    return stat(root)?.isDirectory == true
}
