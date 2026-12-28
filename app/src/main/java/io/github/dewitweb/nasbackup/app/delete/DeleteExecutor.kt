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
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** What the user swiped away: a phone item or a NAS file, with the user's answer if the dialog asked one. */
sealed interface DeleteTarget {
    data class Phone(val target: PhoneTarget, val choice: PhoneChoice? = null) : DeleteTarget
    data class Nas(val path: String, val choice: PhoneCopyChoice? = null) : DeleteTarget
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
    /** The actual MediaStore state of phone items ([PhoneTrash.state]); grouped deletes need it. */
    private val phoneState: (suspend (uris: List<String>) -> Map<String, PhoneItemState>)? = null,
    /** A fresh look at a NAS file, null when it does not exist; grouped deletes need it. */
    private val statOnNas: (suspend (path: String) -> RemoteEntry?)? = null,
    private val maxUrisPerRequest: Int = PhoneTrash.MAX_URIS_PER_REQUEST,
    /**
     * Builds Android's confirmation for one request of a grouped delete and returns the step that shows it and waits for
     * the answer ([PhoneTrash.request]); built under the gate, awaited outside it.
     */
    private val requestTrash: (uris: List<String>) -> (suspend () -> Boolean) = { uris -> { trashPhone(uris) } },
    /** Held by a backup run; the NAS copy of a missing file is only deleted while no backup runs. */
    private val runLock: Mutex? = null,
    /** NAS paths in restore lists; such a NAS copy is not deleted. Read under [mediaScanLock]. */
    private val restoring: () -> Set<String> = { emptySet() },
    /**
     * Removes the last NAS copy of a missing file; true only when the NAS acknowledged the remove
     * ([io.github.dewitweb.nasbackup.core.media.NasDeleter.deleteSoleCopy]). Without it such a copy is kept.
     */
    private val deleteSoleOnNas: (suspend (path: String) -> Boolean)? = null,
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

    /**
     * Deletes the NAS copy of a file another app removed from the phone ([DeletePlan.soleRef]). It runs only when no backup
     * runs and the scan and NAS locks are free (in that order, none waited for), so no upload, search save, restore record
     * or NAS check can tie a row to the file meanwhile. Right before the delete: the row is still that missing file and the
     * only use of the NAS file, no restore of it is queued, its base folder is there and the NAS file is unchanged since the
     * user saw it. The NAS file is deleted first and forgotten only when the NAS acknowledged the remove; a file that looks
     * gone (an unmounted share) is never taken as deleted. A failed record is reported ([NasCopyUnrecorded]).
     */
    private suspend fun deleteSoleCopy(plan: DeletePlan, ref: String, path: String): DeleteOutcome {
        fun kept(why: String) = DeleteOutcome.Failed(phoneTrashed = false, cause = IllegalStateException(why))
        val pin = plan.nasPin ?: return kept("The NAS copy was not read when it was shown")
        val stat = statOnNas ?: return kept("NAS checks are not set up")
        val run = runLock
        if (run != null && !run.tryLock()) return kept("A backup runs")
        try {
            if (!mediaScanLock.tryLock()) return kept("A scan runs")
            try {
                if (!nasLock.tryLock()) return kept("A NAS check runs")
                try {
                    soleCopyProblem(ref, path, pin, stat)?.let { return kept(it) }
                    val remove = deleteSoleOnNas ?: return kept("The NAS delete cannot be confirmed")
                    currentCoroutineContext().ensureActive()
                    // All checks passed: a remove once sent gets its answer and its record, also when the caller cancels.
                    return withContext(NonCancellable) {
                        val removed = try {
                            remove(path)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            return@withContext DeleteOutcome.Failed(phoneTrashed = false, cause = e)
                        }
                        if (!removed) return@withContext kept("The NAS did not confirm the delete")
                        try {
                            forgetNasCopy(path, plan.afterNas)
                            DeleteOutcome.Done(phoneTrashed = false, nasDeleted = true)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            DeleteOutcome.Failed(phoneTrashed = false, cause = NasCopyUnrecorded(e))
                        }
                    }
                } finally {
                    nasLock.unlock()
                }
            } finally {
                mediaScanLock.unlock()
            }
        } finally {
            run?.unlock()
        }
    }

    /** Why the NAS copy of [ref] must stay now, or null. Runs under the locks of [deleteSoleCopy]; takes none itself. */
    private suspend fun soleCopyProblem(ref: String, path: String, pin: NasPin, stat: suspend (String) -> RemoteEntry?): String? {
        val current = settings()
        val row = files.byRemotePath(path).singleOrNull()
        return when {
            current.targetState == BackupTargetState.NONE -> "No NAS is set up"
            locks.isLocked(LockScope.NAS, path) -> "The NAS copy is locked"
            row == null || row.key != ref || row.status != BackupStatus.PHONE_GONE || row.sha256 == null ->
                "The NAS copy is no longer only this missing file's"
            // Its own content is no other use; other content indexed at this path is.
            db.contentIndex().shasAt(path).any { it != row.sha256 } -> "Other content is indexed at this NAS path"
            path in restoring() -> "A restore of the NAS copy is queued"
            !nasBaseFolderThere(current, path, stat) -> "The NAS base folder cannot be seen"
            else -> stat(path).let { e ->
                if (e == null || e.isDirectory || e.size != pin.size || e.modifiedAt?.toEpochMilli() != pin.modifiedAt) {
                    "The NAS copy changed since it was shown"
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
                when (DeletePolicy.phone(phoneFacts(target), effectiveDeleteMode(settings()))) {
                    DeleteDecision.Locked -> SurvivorDecision.Blocked(SurvivorBlock.LOCKED)
                    DeleteDecision.NotOnNas -> SurvivorDecision.Blocked(SurvivorBlock.NOT_ON_NAS)
                    else -> SurvivorDecision.Confirm(DeletePlan(phone = listOf(target), soleRef = row.key, missingNasPath = row.remotePath))
                }
            }
            else -> SurvivorDecision.Blocked(SurvivorBlock.CHANGED)
        }
    }

    /** The grouped Phone-tab delete of [targets]; see [DeletePolicy.phones]. */
    suspend fun decide(targets: List<PhoneTarget>, choice: PhoneChoice? = null): BatchDecision {
        val mode = effectiveDeleteMode(settings())
        val facts = targets.distinctBy { it.key }.map { target ->
            val facts = phoneFacts(target)
            val refs = facts.remotePath?.let { path -> files.byRemotePath(path).filterNot { it.deletedInApp }.mapTo(HashSet()) { it.key } }
            BatchPhoneFacts(facts, refs.orEmpty())
        }
        return DeletePolicy.phones(facts, mode, choice)
    }

    /** A plan of a grouped delete as checked right before Android is asked. */
    private class Prepared(
        val plan: DeletePlan,
        val phone: List<PhoneTarget>,
        val before: Map<String, PhoneItemState>,
        /** Content hash per phone key, from the backup row that proves the NAS copy. */
        val hashes: Map<String, String>,
        val nasPath: String?,
        val nasEntry: RemoteEntry?,
        val nasNote: BatchNote?,
    )

    /**
     * Runs a grouped delete: the same checks as [execute] per plan, phone files to the Android trash in requests of at
     * most [maxUrisPerRequest] items, then each NAS file whose every phone file is confirmed in the trash.
     *
     * Neither [gate] nor the scan or NAS locks are held while Android's confirmation is on screen; everything is checked
     * again after it. Each step (the first checks, each request with its checks, each record, the NAS step) enters [gate]
     * on its own; a closed gate stops the delete there and keeps every NAS file not yet deleted. Only MediaStore's actual
     * trash state counts, never the dialog's answer. A NAS file is only deleted
     * when every phone file that used it is in the trash with the content its backup row proves, no other row uses it,
     * and the NAS file is unchanged since before the confirmation. Anything less keeps the NAS file.
     */
    suspend fun executeBatch(batch: BatchPlan, gate: DeleteGate): BatchReport {
        val readPhone = phoneState ?: return BatchReport.none(batch, PhoneFate.NOT_RUN, BatchNote.UNAVAILABLE)
        val readNas = statOnNas ?: return BatchReport.none(batch, PhoneFate.NOT_RUN, BatchNote.UNAVAILABLE)
        val causes = ArrayList<Throwable>()
        val fates = LinkedHashMap<String, PhoneItemReport>()
        batch.skipped.forEach { (key, why) -> fates[key] = PhoneItemReport(key, PhoneFate.SKIPPED, why.note) }

        val prepared = try {
            gate.enter { prepare(batch, readPhone, readNas, fates, causes) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Nothing was asked or deleted yet.
            return BatchReport.none(batch, PhoneFate.NOT_RUN, BatchNote.FAILED, e)
        } ?: return BatchReport.none(batch, PhoneFate.NOT_RUN, BatchNote.UPDATE_PENDING)

        val unrecorded = HashSet<String>()
        trashInChunks(prepared, gate, readPhone, fates, unrecorded, causes)

        val nas = ArrayList<NasFileReport>()
        val deleted = HashSet<String>()
        val candidates = prepared.filter { it.nasPath != null }
        candidates.filter { it.nasNote != null }.forEach { nas += NasFileReport(it.nasPath!!, deleted = false, note = it.nasNote) }
        val ready = candidates.filter { it.nasNote == null }
        if (ready.isNotEmpty()) {
            val ran = gate.enter {
                // Read again under the gate: only what MediaStore reports in the trash now lets a NAS file go.
                val now = trashedNow(ready, readPhone, fates, causes)
                ready.forEach { p ->
                    val step = if (now == null) {
                        NasFileReport(p.nasPath!!, deleted = false, note = BatchNote.QUERY_FAILED)
                    } else {
                        deleteNasAfterTrash(p, now, unrecorded, readNas, causes)
                    }
                    if (step.deleted) deleted += p.nasPath!!
                    nas += step
                }
            }
            if (ran == null) ready.forEach { nas += NasFileReport(it.nasPath!!, deleted = false, note = BatchNote.UPDATE_PENDING) }
        }

        val results = prepared.mapNotNull { p ->
            val trashed = p.phone.filter { fates[it.key]?.fate == PhoneFate.TRASHED }
            val nasDeleted = p.nasPath != null && p.nasPath in deleted
            if (trashed.isEmpty() && !nasDeleted) return@mapNotNull null
            val plan = p.plan.copy(phone = trashed, nasPath = p.nasPath.takeIf { nasDeleted })
            if (p.plan.soleRef != null && trashed.any { it.key in unrecorded }) {
                // In the trash, but the row still says missing NAS copy: never reported as done.
                DeleteResult(plan, DeleteOutcome.Failed(phoneTrashed = true, cause = PhoneCopyUnrecorded()))
            } else {
                DeleteResult(plan, DeleteOutcome.Done(phoneTrashed = trashed.isNotEmpty(), nasDeleted = nasDeleted, nasKept = p.plan.nasKept))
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

    /** Checks each plan again like [execute] does; a plan that is no longer valid is dropped, the others stay. */
    private suspend fun prepare(
        batch: BatchPlan,
        readPhone: suspend (List<String>) -> Map<String, PhoneItemState>,
        readNas: suspend (String) -> RemoteEntry?,
        fates: MutableMap<String, PhoneItemReport>,
        causes: MutableList<Throwable>,
    ): List<Prepared> {
        val configured = settings().targetState != BackupTargetState.NONE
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
                return@mapNotNull path?.let { Prepared(plan, phone, before, emptyMap(), it, null, BatchNote.PHONE_NOT_TRASHED) }
            }
            if (path == null) return@mapNotNull Prepared(plan, phone, before, emptyMap(), null, null, null)
            val rows = phone.associate { it.key to files.get(it.key) }
            val hashes = rows.mapNotNull { (key, row) -> row?.sha256?.let { key to it } }.toMap()
            var entry: RemoteEntry? = null
            val note = when {
                !configured -> BatchNote.NOT_CONFIGURED
                // A phone file of this NAS copy stays on the phone, so the NAS copy stays too.
                dropped != null -> if (dropped == BatchNote.LOCKED) BatchNote.LOCKED else BatchNote.PHONE_NOT_TRASHED
                rows.values.any { it == null || it.status != BackupStatus.DONE || it.remotePath != path || it.sha256 == null } -> BatchNote.NOT_BACKED_UP
                phone.any { t -> rows[t.key]!!.let { it.size != before[t.key]!!.size || it.modifiedAt != before[t.key]!!.modifiedAt } } -> BatchNote.CHANGED
                locks.isLocked(LockScope.NAS, path) -> BatchNote.LOCKED
                files.byRemotePath(path).any { it.key !in rows && !it.deletedInApp } -> BatchNote.SHARED
                else -> try {
                    entry = readNas(path)
                    if (entry == null || entry.isDirectory || entry.modifiedAt == null) BatchNote.NAS_CHANGED else null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    causes += e
                    BatchNote.FAILED
                }
            }
            Prepared(plan, phone, before, hashes, path, entry, note)
        }
    }

    /**
     * Asks Android per chunk, NAS groups kept together where they fit, and reads back the actual trash state of every
     * item. Each chunk enters [gate] only to check its items again and to build its request; Android's answer is awaited
     * outside it. A closed gate builds no request and asks no later chunk. After a declined or failed request the later
     * chunks are not asked either.
     */
    private suspend fun trashInChunks(
        prepared: List<Prepared>,
        gate: DeleteGate,
        readPhone: suspend (List<String>) -> Map<String, PhoneItemState>,
        fates: MutableMap<String, PhoneItemReport>,
        /** Trashed phone keys whose rows could not be updated; their NAS files are kept. */
        unrecorded: MutableSet<String>,
        causes: MutableList<Throwable>,
    ) {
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
        // Last phone copies of missing NAS files, with the NAS path as the user saw it.
        val survivors = prepared.filter { it.plan.soleRef != null }.flatMap { p -> p.phone.map { it.key to p.plan.missingNasPath } }.toMap()

        var stopped = false
        var stopNote: BatchNote? = null
        for (planned in chunks) {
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
                    chunk = recheck(planned, readPhone, fates, survivors)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    causes += e
                    checkNote = if (e is QueryFailed) BatchNote.QUERY_FAILED else BatchNote.FAILED
                }
                if (checkNote == null && chunk.isNotEmpty()) {
                    ask = try {
                        requestTrash(chunk.map { it.first.uri })
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        causes += e
                        requestNote = BatchNote.REQUEST_FAILED
                        null
                    }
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
                    answered -> PhoneItemReport(target.key, PhoneFate.UNCONFIRMED, if (state == null) BatchNote.GONE else null)
                    else -> PhoneItemReport(target.key, PhoneFate.DECLINED, requestNote)
                }
            }
            if (trashed.isNotEmpty()) {
                val recordNote = try {
                    if (gate.enter { mediaScanLock.withLock { forgetTrashedInBatch(trashed) } } == null) BatchNote.UPDATE_PENDING else null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    causes += e
                    BatchNote.RECORD_FAILED
                }
                if (recordNote != null) {
                    // The items are in the trash all the same; only the database does not know it.
                    unrecorded += trashed
                    trashed.forEach { key -> fates[key] = fates.getValue(key).copy(note = recordNote) }
                    stopped = true
                    stopNote = recordNote
                    continue
                }
            }
            if (!answered) {
                stopped = true
                stopNote = requestNote
            }
        }
    }

    /** Thrown by [recheck] when MediaStore could not be read; nothing of the chunk is asked then. */
    private class QueryFailed(cause: Throwable) : Exception(cause)

    /**
     * The items of a chunk that may still be asked for, under the gate right before the request is built. A locked,
     * vanished, already trashed or changed item is left out (and so keeps its NAS file).
     */
    private suspend fun recheck(
        chunk: List<Pair<PhoneTarget, PhoneItemState>>,
        readPhone: suspend (List<String>) -> Map<String, PhoneItemState>,
        fates: MutableMap<String, PhoneItemReport>,
        survivors: Map<String, String?>,
    ): List<Pair<PhoneTarget, PhoneItemState>> {
        val states = try {
            readPhone(chunk.map { it.first.uri })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw QueryFailed(e)
        }
        return chunk.filter { (target, before) ->
            val state = states[target.uri]
            val note = when {
                locks.isLocked(LockScope.PHONE, target.key) -> BatchNote.LOCKED
                state == null || state.trashed -> BatchNote.GONE
                !state.sameContent(before) -> BatchNote.CHANGED
                target.key in survivors -> survivorNote(target, state, survivors[target.key])
                else -> null
            }
            if (note != null) fates[target.key] = PhoneItemReport(target.key, PhoneFate.SKIPPED, note)
            note == null
        }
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

    /** What MediaStore reports now for the phone items of [ready] that the trash step confirmed; null when it cannot be read. */
    private suspend fun trashedNow(
        ready: List<Prepared>,
        readPhone: suspend (List<String>) -> Map<String, PhoneItemState>,
        fates: Map<String, PhoneItemReport>,
        causes: MutableList<Throwable>,
    ): Map<String, PhoneItemState>? {
        val confirmed = ready.flatMap { it.phone }.filter { fates[it.key]?.fate == PhoneFate.TRASHED }
        val states = try {
            readPhone(confirmed.map { it.uri })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            causes += e
            return null
        }
        return confirmed.mapNotNull { t -> states[t.uri]?.let { t.key to it } }.toMap()
    }

    /**
     * [DeleteExecutor.execute] forgets trashed files under the scan lock it held across the dialog. A grouped delete does
     * not hold it, so a scan may have marked a trashed backed-up file as removed by another app meanwhile; such a row
     * gets the in-app marker too, so no warning is shown for a file the user deleted here.
     */
    private suspend fun forgetTrashedInBatch(keys: List<String>) {
        files.forgetTrashed(keys)
        keys.forEach { key ->
            val row = files.get(key) ?: return@forEach
            if (row.status == BackupStatus.PHONE_GONE && row.lastError == null && row.sha256 != null && row.remotePath != null) {
                files.upsert(listOf(row.copy(attempts = 0, lastError = DELETED_IN_APP)))
            }
        }
    }

    /**
     * Deletes the NAS file of [p] when every check still holds after the trash. A failed check keeps it; a database error
     * after the NAS file was deleted still reports it deleted.
     */
    private suspend fun deleteNasAfterTrash(
        p: Prepared,
        after: Map<String, PhoneItemState>,
        unrecorded: Set<String>,
        readNas: suspend (String) -> RemoteEntry?,
        causes: MutableList<Throwable>,
    ): NasFileReport {
        val path = p.nasPath!!
        fun kept(note: BatchNote) = NasFileReport(path, deleted = false, note = note)
        for (t in p.phone) {
            val state = after[t.key]
            if (state == null || !state.trashed) return kept(BatchNote.PHONE_NOT_TRASHED)
            if (!state.sameContent(p.before.getValue(t.key))) return kept(BatchNote.CHANGED)
            if (t.key in unrecorded) return kept(BatchNote.RECORD_FAILED)
        }
        return nasLock.withLock {
            val note = try {
                deleteCheckedNas(p, path, readNas, causes)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                causes += e
                return@withLock kept(BatchNote.FAILED)
            }
            if (note != null) return@withLock kept(note)
            try {
                forgetNasCopy(path, p.plan.afterNas)
                NasFileReport(path, deleted = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                causes += e
                NasFileReport(path, deleted = true, note = BatchNote.RECORD_FAILED)
            }
        }
    }

    /** The last checks and the NAS delete itself; null when the NAS file is gone, otherwise why it was kept. Runs under [nasLock]. */
    private suspend fun deleteCheckedNas(
        p: Prepared,
        path: String,
        readNas: suspend (String) -> RemoteEntry?,
        causes: MutableList<Throwable>,
    ): BatchNote? {
        val keys = p.phone.mapTo(HashSet()) { it.key }
        val rows = files.byRemotePath(path)
        when {
            settings().targetState == BackupTargetState.NONE -> return BatchNote.NOT_CONFIGURED
            locks.isLocked(LockScope.NAS, path) -> return BatchNote.LOCKED
            rows.any { !it.deletedInApp } -> return BatchNote.SHARED
            // Each trashed phone file must still be recorded with the content its backup proved.
            keys.any { key -> rows.none { it.key == key && it.sha256 == p.hashes[key] } } -> return BatchNote.CHANGED
        }
        val fresh = try {
            readNas(path)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            causes += e
            return BatchNote.FAILED
        }
        val before = p.nasEntry
        if (fresh == null || before == null || fresh.isDirectory || fresh.size != before.size || fresh.modifiedAt != before.modifiedAt) {
            return BatchNote.NAS_CHANGED
        }
        try {
            deleteOnNas(path)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val gone = try {
                !existsOnNas(path)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                false
            }
            if (!gone) {
                causes += e
                return BatchNote.FAILED
            }
        }
        return null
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
