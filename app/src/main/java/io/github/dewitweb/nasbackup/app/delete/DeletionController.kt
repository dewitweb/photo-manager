// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
    /** Shown with one undo action for the whole group until it runs; sent again for the same ticket after it waited for the app. */
    data class Scheduled(val ticket: Long, val plan: BatchPlan) : BatchNotice

    /** Shown when the group did not go as announced. */
    data class Finished(val plan: BatchPlan, val report: BatchReport) : BatchNotice
}

sealed interface DeletionNotice {
    /** Shown with an undo action until the deletion runs; sent again for the same ticket after it waited for the app. */
    data class Scheduled(val ticket: Long, val plan: DeletePlan) : DeletionNotice

    /** Shown when the deletion did not go as announced (failed, cancelled, locked, NAS copy kept after all). */
    data class Finished(val result: DeleteResult) : DeletionNotice
}

/** A phone item is not proven to be the same after the delete waited for the app to be visible; nothing was deleted. */
class ChangedWhileWaiting : IllegalStateException("A phone file changed, is gone or could not be read while the delete waited")

/**
 * Runs deletions after an undo window. App-scoped, so a deletion still runs after the viewer was closed.
 * Items are hidden from the gallery as soon as they are scheduled and shown again on undo or failure.
 * Android can only ask to move phone files to the trash while the app is visible, so a deletion with phone files whose
 * undo window ends while it is not waits; see [awaitEnd]. A waiting deletion is not stored: it ends with the process.
 */
class DeletionController(
    private val scope: CoroutineScope,
    private val execute: suspend (DeletePlan) -> DeleteOutcome,
    /** Whether Android's confirmation can be shown now ([PhoneTrash.visible]). */
    private val visible: StateFlow<Boolean>,
    /** The actual MediaStore state of phone items ([PhoneTrash.state]); an item that cannot be read is missing. */
    private val phoneState: suspend (uris: List<String>) -> Map<String, PhoneItemState>,
    private val undoMillis: Long = UNDO_MILLIS,
    /** Called for every failed deletion, e.g. to log its cause. */
    private val onFailed: (Throwable?) -> Unit = {},
    /** Runs a grouped delete ([scheduleBatch]); null when grouped deletes are not wired. */
    private val executeBatch: (suspend (BatchPlan) -> BatchReport)? = null,
) {
    private val lock = Any()

    /** Held by the one waiting deletion that is announced again after the return; the others follow in order. */
    private val returning = Mutex()
    private val plans = mutableMapOf<Long, DeletePlan>()
    private val batches = mutableMapOf<Long, BatchPlan>()
    private val undoable = mutableMapOf<Long, Job>()
    private var lastTicket = 0L

    private val _hidden = MutableStateFlow(emptySet<String>())
    val hidden: StateFlow<Set<String>> = _hidden.asStateFlow()

    private val _undoableTickets = MutableStateFlow(emptySet<Long>())
    /** The tickets [undo] can still cancel; a message that offers undo goes away with its ticket. */
    val undoableTickets: StateFlow<Set<Long>> = _undoableTickets.asStateFlow()

    /** The last announcement of each ticket that can still be undone, in the order of announcing. */
    private val announced = LinkedHashMap<Long, Any>()

    /** The newest notice when it tells a result that was not shown to its end yet; see [seen]. */
    private var unseen: Any? = null

    private val singleOutbox = Outbox { it as? DeletionNotice }
    val notices: Flow<DeletionNotice> = singleOutbox.notices

    private val batchOutbox = Outbox { it as? BatchNotice }
    val batchNotices: Flow<BatchNotice> = batchOutbox.notices

    /**
     * Notices for the newest screen that collects them; when it ends, for the one before it. A screen whose turn it is,
     * such as a recreated one, first gets the message that was on the screen or came while there was none. That is the newest one of both kinds, as the screen shows one
     * message at a time: the result not shown to its end yet, else the last announced delete that can still be undone.
     */
    private inner class Outbox<T : Any>(private val own: (Any?) -> T?) {
        /** Oldest first: a second activity can cover the first one for a while. */
        private val screens = ArrayList<Channel<T>>()

        val notices: Flow<T> = flow {
            val live = Channel<T>(Channel.UNLIMITED)
            val missed = synchronized(lock) {
                screens += live
                missed()
            }
            try {
                missed?.let { emit(it) }
                for (notice in live) emit(notice)
            } finally {
                synchronized(lock) {
                    val newest = screens.lastOrNull() === live
                    screens -= live
                    if (newest) missed()?.let { screens.lastOrNull()?.trySend(it) }
                }
            }
        }

        private fun missed(): T? = own(unseen ?: announced.values.lastOrNull())

        fun announce(ticket: Long, notice: T) = synchronized(lock) {
            announced.remove(ticket)
            announced[ticket] = notice
            unseen = null
            screens.lastOrNull()?.trySend(notice)
        }

        fun finished(notice: T) = synchronized(lock) {
            unseen = notice
            screens.lastOrNull()?.trySend(notice)
        }
    }

    /** The user saw the result [notice] to its end, so a recreated screen does not show it again. */
    fun seen(notice: Any) = synchronized(lock) { if (unseen === notice) unseen = null }

    private val _executed = MutableSharedFlow<DeleteResult>(extraBufferCapacity = 64)
    /** Every deletion that ran, so the galleries can drop what was deleted. */
    val executed: SharedFlow<DeleteResult> = _executed.asSharedFlow()

    fun schedule(plan: DeletePlan): Long = synchronized(lock) {
        val ticket = ++lastTicket
        plans[ticket] = plan
        updateHidden()
        undoable[ticket] = scope.launch {
            try {
                val run = awaitEnd(
                    ticket,
                    plan.phone,
                    announce = { singleOutbox.announce(ticket, DeletionNotice.Scheduled(ticket, plan)) },
                    changed = { finish(ticket, plan, DeleteOutcome.Failed(phoneTrashed = false, cause = ChangedWhileWaiting())) },
                )
                if (!run) return@launch
                val outcome = try {
                    execute(plan)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    DeleteOutcome.Failed(phoneTrashed = false, cause = e)
                }
                finish(ticket, plan, outcome)
            } finally {
                drop(ticket)
            }
        }
        updateUndoable()
        singleOutbox.announce(ticket, DeletionNotice.Scheduled(ticket, plan))
        ticket
    }

    private suspend fun finish(ticket: Long, plan: DeletePlan, outcome: DeleteOutcome) {
        if (outcome is DeleteOutcome.Failed) onFailed(outcome.cause)
        val result = DeleteResult(plan, outcome)
        _executed.emit(result)
        if (outcome !is DeleteOutcome.Done || outcome.nasKept != plan.nasKept) singleOutbox.finished(DeletionNotice.Finished(result))
        drop(ticket)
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
            undoable[ticket] = scope.launch {
                try {
                    val go = awaitEnd(
                        ticket,
                        plan.plans.flatMap { it.phone },
                        announce = { batchOutbox.announce(ticket, BatchNotice.Scheduled(ticket, plan)) },
                        changed = { finish(ticket, plan, BatchReport.none(plan, PhoneFate.NOT_RUN, BatchNote.CHANGED, ChangedWhileWaiting())) },
                    )
                    if (!go) return@launch
                    val report = try {
                        run(plan)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // The executor reports its own partial results; this is only for an error it did not expect.
                        BatchReport.unknown(plan, e)
                    }
                    finish(ticket, plan, report)
                } finally {
                    drop(ticket)
                }
            }
            updateUndoable()
            batchOutbox.announce(ticket, BatchNotice.Scheduled(ticket, plan))
            ticket
        }
    }

    private suspend fun finish(ticket: Long, plan: BatchPlan, report: BatchReport) {
        report.causes.forEach(onFailed)
        report.results.forEach { _executed.emit(it) }
        if (!report.complete) batchOutbox.finished(BatchNotice.Finished(plan, report))
        drop(ticket)
    }

    /** Forgets [ticket] and shows its items again. Only this ticket: another delete keeps its own items hidden. */
    private fun drop(ticket: Long) = synchronized(lock) {
        endUndo(ticket)
        plans.remove(ticket)
        batches.remove(ticket)
        updateHidden()
    }

    /**
     * Suspends until the undo window of [ticket] ended; true when the deletion must run now and can no longer be undone.
     * With [phone] files the window must end while the app is visible. Otherwise this waits, with undo still possible,
     * until the app is visible again and the waiting deletions before it had their turn ([returning]). When every phone
     * file is then still the same as at the start, [announce] tells the user again and a new full undo window starts;
     * when not, nothing of the deletion runs and [changed] tells the user.
     */
    private suspend fun CoroutineScope.awaitEnd(
        ticket: Long,
        phone: List<PhoneTarget>,
        announce: () -> Unit,
        changed: suspend () -> Unit,
    ): Boolean {
        val uris = phone.map { it.uri }
        if (uris.isEmpty()) {
            delay(undoMillis)
            return claim(ticket)
        }
        // Next to the undo window, so a slow read delays only a deletion that really waited.
        val before = async { readPhone(uris) }
        try {
            delay(undoMillis)
            if (visible.value) return claim(ticket)
            returning.withLock {
                do {
                    visible.first { it }
                    val first = before.await()
                    val now = readPhone(uris)
                    if (!uris.all { unchanged(first[it], now[it]) }) {
                        if (claim(ticket)) {
                            changed()
                            // Time to read the notice before the next waiting deletion replaces it.
                            delay(undoMillis)
                        }
                        return false
                    }
                    synchronized(lock) {
                        if (ticket !in undoable) return false
                        announce()
                    }
                    delay(undoMillis)
                } while (!visible.value)
                return claim(ticket)
            }
        } finally {
            before.cancel()
        }
    }

    /** Ends the undo of [ticket]; exactly one of this and [undo] wins. */
    private fun claim(ticket: Long): Boolean = synchronized(lock) { endUndo(ticket) } != null

    private fun unchanged(before: PhoneItemState?, now: PhoneItemState?): Boolean =
        before != null && now != null && !before.trashed && !now.trashed && before.sameContent(now)

    /** A failed read proves nothing: it counts as unreadable for every item. No error may stop a deletion that already runs. */
    private suspend fun readPhone(uris: List<String>): Map<String, PhoneItemState> = try {
        phoneState(uris)
    } catch (_: Throwable) {
        currentCoroutineContext().ensureActive()
        emptyMap()
    }

    /**
     * Whether a deletion holds back app updates now: a single delete until it finished (it holds the operation gate
     * across Android's confirmation), a grouped delete only during its undo time, also while it waits for the app. A
     * running grouped delete enters the gate itself for each step and never while Android asks; items hidden from the
     * gallery alone do not count.
     */
    val reserved: Boolean get() = synchronized(lock) { plans.isNotEmpty() || batches.keys.any { it in undoable } }

    /** Returns false when the deletion already ran (or is running). */
    fun undo(ticket: Long): Boolean = synchronized(lock) {
        val job = endUndo(ticket) ?: return false
        job.cancel()
        plans.remove(ticket)
        batches.remove(ticket)
        updateHidden()
        true
    }

    private fun endUndo(ticket: Long): Job? {
        announced.remove(ticket)
        return undoable.remove(ticket).also { updateUndoable() }
    }

    private fun updateUndoable() {
        _undoableTickets.value = undoable.keys.toSet()
    }

    private fun updateHidden() {
        _hidden.value = plans.values.flatMapTo(HashSet()) { it.ids } + batches.values.flatMap { it.ids }
    }

    companion object {
        const val UNDO_MILLIS = 5_000L
    }
}
