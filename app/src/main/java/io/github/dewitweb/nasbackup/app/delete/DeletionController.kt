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
    /** [nasKept] tells why the NAS copy stayed, also when that was only decided at execution time. */
    data class Done(val phoneTrashed: Boolean, val nasDeleted: Boolean, val nasKept: NasKeepReason? = null) : DeleteOutcome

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
) {
    private val lock = Any()
    private val plans = mutableMapOf<Long, DeletePlan>()
    private val undoable = mutableMapOf<Long, Job>()
    private var lastTicket = 0L

    private val _hidden = MutableStateFlow(emptySet<String>())
    val hidden: StateFlow<Set<String>> = _hidden.asStateFlow()

    private val _notices = Channel<DeletionNotice>(Channel.UNLIMITED)
    val notices: Flow<DeletionNotice> = _notices.receiveAsFlow()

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

    /** Returns false when the deletion already ran (or is running). */
    fun undo(ticket: Long): Boolean = synchronized(lock) {
        val job = undoable.remove(ticket) ?: return false
        job.cancel()
        plans.remove(ticket)
        updateHidden()
        true
    }

    private fun updateHidden() {
        _hidden.value = plans.values.flatMapTo(HashSet()) { it.ids }
    }

    companion object {
        const val UNDO_MILLIS = 5_000L
    }
}
