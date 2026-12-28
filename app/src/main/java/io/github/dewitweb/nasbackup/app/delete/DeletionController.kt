// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

sealed interface DeleteOutcome {
    /**
     * [nasKept] tells why the NAS copy stayed, also when that was only decided at execution time. [nasQueued]: the NAS
     * file waits in the NAS delete queue ([NasDeleteQueue]); it is not deleted yet.
     */
    data class Done(
        val phoneTrashed: Boolean,
        val nasDeleted: Boolean,
        val nasKept: NasKeepReason? = null,
        val nasQueued: Boolean = false,
    ) : DeleteOutcome

    /** The item was locked before the deletion ran; nothing was deleted. */
    data object Locked : DeleteOutcome

    /** The user declined Android's confirmation to move the phone files to the trash; nothing was deleted. */
    data object Cancelled : DeleteOutcome

    /** E.g. the NAS was unreachable; the NAS file is kept. [phoneTrashed] when the phone part was already done. */
    data class Failed(val phoneTrashed: Boolean, val cause: Throwable? = null) : DeleteOutcome
}

data class DeleteResult(val plan: DeletePlan, val outcome: DeleteOutcome) {
    val phoneTrashed: Boolean
        get() = when (outcome) {
            is DeleteOutcome.Done -> outcome.phoneTrashed
            is DeleteOutcome.Failed -> outcome.phoneTrashed
            else -> false
        }

    val nasDeleted: Boolean get() = outcome is DeleteOutcome.Done && outcome.nasDeleted
}

/** What happened to one phone item of a grouped delete. */
enum class PhoneFate {
    /** MediaStore reports it in the trash. */
    TRASHED,

    /** Left out before Android was asked; see the note. */
    SKIPPED,

    /** Android's confirmation was declined, given up or failed; the item is not in the trash. */
    DECLINED,

    /** Android answered, but MediaStore does not report the item in the trash (or could not be read). */
    UNCONFIRMED,

    /** Not asked: an earlier request of the group was declined, or the deletion could not start. */
    NOT_RUN,
}

/**
 * Why a phone item or a NAS file of a grouped delete did not go as planned. RECORD_FAILED: the item was deleted, but the
 * database could not record it. UNKNOWN: the delete stopped unexpectedly, so what it did is not known. NAS_DELETING: the NAS copy of
 * the item is being deleted now. NAS_DELETE_OPEN: a queued delete of its NAS copy did not end yet.
 */
enum class BatchNote {
    LOCKED, NOT_ON_NAS, GONE, CHANGED, SHARED, NOT_BACKED_UP, NOT_CONFIGURED, PHONE_NOT_TRASHED, NAS_CHANGED,
    REQUEST_FAILED, QUERY_FAILED, UPDATE_PENDING, UNAVAILABLE, FAILED, RECORD_FAILED, UNKNOWN, NAS_DELETING,
    NAS_DELETE_OPEN,
}

data class PhoneItemReport(val key: String, val fate: PhoneFate, val note: BatchNote? = null)

/**
 * A NAS file a grouped delete planned to delete; [note] tells why it was kept, or with [deleted] what went wrong after.
 * With [BatchNote.UNKNOWN], [deleted] is not known. [queued]: every phone file is in the trash and the NAS file waits in
 * the NAS delete queue; it is not deleted yet.
 */
data class NasFileReport(val path: String, val deleted: Boolean, val note: BatchNote? = null, val queued: Boolean = false)

/**
 * The honest result of a grouped delete, per phone item and per planned NAS file. [results] are the parts that ran, as
 * single deletion results for the galleries; [causes] are the errors met on the way.
 */
data class BatchReport(
    val phone: List<PhoneItemReport>,
    val nas: List<NasFileReport>,
    val results: List<DeleteResult> = emptyList(),
    val causes: List<Throwable> = emptyList(),
) {
    fun count(fate: PhoneFate): Int = phone.count { it.fate == fate }

    /**
     * Every phone item that was not skipped is in the trash and every planned NAS file is deleted or queued. An item
     * skipped because its backup was not proven was announced as deleted, so the user must be told.
     */
    val complete: Boolean
        get() = phone.all { (it.fate == PhoneFate.SKIPPED && it.note !in UNPROVEN) || (it.fate == PhoneFate.TRASHED && it.note == null) } &&
            nas.all { it.deleted || it.queued }

    companion object {
        /** Why a phone item was left out because its backup is not proven to be of the current file. */
        internal val UNPROVEN = setOf(BatchNote.CHANGED, BatchNote.NOT_BACKED_UP, BatchNote.NAS_DELETING, BatchNote.NAS_DELETE_OPEN)

        /** Nothing is known to have run: every item of [plan] is reported with [fate] and [note]. */
        fun none(plan: BatchPlan, fate: PhoneFate, note: BatchNote, cause: Throwable? = null) = BatchReport(
            phone = plan.skipped.map { (key, why) -> PhoneItemReport(key, PhoneFate.SKIPPED, why.note) } +
                plan.plans.flatMap { p -> p.phone.map { PhoneItemReport(it.key, fate, note) } },
            nas = plan.plans.mapNotNull { p -> p.nasPath?.let { NasFileReport(it, deleted = false, note = note) } },
            causes = listOfNotNull(cause),
        )

        /** The delete stopped unexpectedly: items may or may not be deleted, so none is reported as untouched or done. */
        fun unknown(plan: BatchPlan, cause: Throwable) = none(plan, PhoneFate.UNCONFIRMED, BatchNote.UNKNOWN, cause)
    }
}

internal val BatchSkip.note: BatchNote
    get() = when (this) {
        BatchSkip.LOCKED -> BatchNote.LOCKED
        BatchSkip.NOT_ON_NAS -> BatchNote.NOT_ON_NAS
    }

/** Notices of grouped deletes: one per group, never one per item. */
sealed interface BatchNotice {
    /** Shown with one undo action for the whole group until it runs. */
    data class Scheduled(val ticket: Long, val plan: BatchPlan) : BatchNotice

    /** Shown when the group did not go as announced. */
    data class Finished(val plan: BatchPlan, val report: BatchReport) : BatchNotice
}

sealed interface DeletionNotice {
    /** Shown with an undo action until the deletion runs. */
    data class Scheduled(val ticket: Long, val plan: DeletePlan) : DeletionNotice

    /** Shown when the deletion did not go as announced (failed, cancelled, locked, NAS copy kept after all). */
    data class Finished(val result: DeleteResult) : DeletionNotice
}

/**
 * Runs deletions after an undo window. App-scoped, so a deletion still runs after the viewer was closed.
 * Items are hidden from the gallery as soon as they are scheduled and shown again on undo or failure.
 */
class DeletionController(
    private val scope: CoroutineScope,
    private val execute: suspend (DeletePlan) -> DeleteOutcome,
    private val undoMillis: Long = UNDO_MILLIS,
    /** Called for every failed deletion, e.g. to log its cause. */
    private val onFailed: (Throwable?) -> Unit = {},
    /** Runs a grouped delete ([scheduleBatch]); null when grouped deletes are not wired. */
    private val executeBatch: (suspend (BatchPlan) -> BatchReport)? = null,
) {
    private val lock = Any()
    private val plans = mutableMapOf<Long, DeletePlan>()
    private val batches = mutableMapOf<Long, BatchPlan>()
    private val undoable = mutableMapOf<Long, Job>()
    private var lastTicket = 0L

    private val _hidden = MutableStateFlow(emptySet<String>())
    val hidden: StateFlow<Set<String>> = _hidden.asStateFlow()

    private val _notices = Channel<DeletionNotice>(Channel.UNLIMITED)
    val notices: Flow<DeletionNotice> = _notices.receiveAsFlow()

    private val _batchNotices = Channel<BatchNotice>(Channel.UNLIMITED)
    val batchNotices: Flow<BatchNotice> = _batchNotices.receiveAsFlow()

    private val _executed = MutableSharedFlow<DeleteResult>(extraBufferCapacity = 64)
    /** Every deletion that ran, so the galleries can drop what was deleted. */
    val executed: SharedFlow<DeleteResult> = _executed.asSharedFlow()

    fun schedule(plan: DeletePlan): Long = synchronized(lock) {
        val ticket = ++lastTicket
        plans[ticket] = plan
        updateHidden()
        _notices.trySend(DeletionNotice.Scheduled(ticket, plan))
        undoable[ticket] = scope.launch {
            delay(undoMillis)
            if (synchronized(lock) { undoable.remove(ticket) } == null) return@launch
            val outcome = try {
                execute(plan)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DeleteOutcome.Failed(phoneTrashed = false, cause = e)
            }
            if (outcome is DeleteOutcome.Failed) onFailed(outcome.cause)
            val result = DeleteResult(plan, outcome)
            _executed.emit(result)
            if (outcome !is DeleteOutcome.Done || outcome.nasKept != plan.nasKept) _notices.trySend(DeletionNotice.Finished(result))
            synchronized(lock) {
                plans.remove(ticket)
                updateHidden()
            }
        }
        ticket
    }

    /**
     * Schedules a grouped delete with one undo window and one notice for all its items; [undo] of the ticket cancels all
     * of them. Only one grouped delete runs at a time: returns null while another one is scheduled or running. Fails when
     * grouped deletes are not wired.
     */
    fun scheduleBatch(plan: BatchPlan): Long? {
        val run = checkNotNull(executeBatch) { "Grouped deletes are not wired" }
        return synchronized(lock) {
            if (batches.isNotEmpty()) return null
            val ticket = ++lastTicket
            batches[ticket] = plan
            updateHidden()
            _batchNotices.trySend(BatchNotice.Scheduled(ticket, plan))
            undoable[ticket] = scope.launch {
                try {
                    delay(undoMillis)
                    if (synchronized(lock) { undoable.remove(ticket) } == null) return@launch
                    val report = try {
                        run(plan)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // The executor reports its own partial results; this is only for an error it did not expect.
                        BatchReport.unknown(plan, e)
                    }
                    report.causes.forEach(onFailed)
                    report.results.forEach { _executed.emit(it) }
                    if (!report.complete) _batchNotices.trySend(BatchNotice.Finished(plan, report))
                } finally {
                    // Only this ticket: a later grouped delete keeps its own items hidden.
                    synchronized(lock) {
                        batches.remove(ticket)
                        updateHidden()
                    }
                }
            }
            ticket
        }
    }

    /**
     * Whether a deletion holds back app updates now: a single delete until it finished (it holds the operation gate
     * across Android's confirmation), a grouped delete only during its undo time. A running grouped delete enters the
     * gate itself for each step and never while Android asks; items hidden from the gallery alone do not count.
     */
    val reserved: Boolean get() = synchronized(lock) { plans.isNotEmpty() || batches.keys.any { it in undoable } }

    /** Returns false when the deletion already ran (or is running). */
    fun undo(ticket: Long): Boolean = synchronized(lock) {
        val job = undoable.remove(ticket) ?: return false
        job.cancel()
        plans.remove(ticket)
        batches.remove(ticket)
        updateHidden()
        true
    }

    private fun updateHidden() {
        _hidden.value = plans.values.flatMapTo(HashSet()) { it.ids } + batches.values.flatMap { it.ids }
    }

    companion object {
        const val UNDO_MILLIS = 5_000L
    }
}
