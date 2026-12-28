// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.IntentNote
import io.github.dewitweb.nasbackup.app.data.IntentState
import io.github.dewitweb.nasbackup.app.delete.CancelResult
import io.github.dewitweb.nasbackup.app.delete.EnqueueResult
import io.github.dewitweb.nasbackup.app.delete.NasOnlyItem
import io.github.dewitweb.nasbackup.app.delete.PendingNasDelete
import io.github.dewitweb.nasbackup.app.delete.ReviewDecision
import io.github.dewitweb.nasbackup.app.delete.WaitReason
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * What the user asked for the shown item of a differences group. [DELETE_PHONE] hands the phone file to the usual phone
 * delete, which may also delete the NAS copy, as the delete settings and its own questions decide.
 */
enum class DiffAction { KEEP, RESTORE, BACK_UP, QUEUE_NAS_DELETE, DELETE_PHONE }

/** Which copy the viewer shows of an item. */
enum class ViewSource { PHONE, NAS }

/** An action asked for one item; [failed] when it did not start or was refused (with the queue's [note]), so nothing changed. */
data class DiffMark(val action: DiffAction, val failed: Boolean = false, val note: IntentNote? = null)

/** The result of a queue action, told once: a cancel too late, a request that is gone, or a failed call. */
enum class QueueNote { TOO_LATE, NOT_FOUND, FAILED }

/** A NAS delete the user is asked to confirm: the shown item and the request exactly as it will be queued. */
data class QueueConfirm(val id: String, val item: NasOnlyItem)

data class DifferencesUiState(
    val snapshot: DiffSnapshot? = null,
    val refresh: DiffRefresh? = null,
    val intents: List<PendingNasDelete> = emptyList(),
    /** Why the queued NAS deletes wait now, as the last run found. */
    val wait: WaitReason? = null,
    val filter: DiffSide? = null,
    val note: QueueNote? = null,
) {
    fun intentOf(entry: DiffEntry): PendingNasDelete? = entry.intentId?.let { id -> intents.firstOrNull { it.id == id } }
}

/**
 * One side opened from the overview. [group] is the fixed snapshot; [scope] the NAS of the snapshot it was opened from;
 * [previews] the NAS copies as read when shown; [confirm] a NAS delete waiting for the user's confirmation.
 */
data class DifferenceGroupState(
    val group: DifferenceGroup,
    val scope: String?,
    val sources: Map<String, ViewSource> = emptyMap(),
    val previews: Map<String, NasPreview> = emptyMap(),
    val marks: Map<String, DiffMark> = emptyMap(),
    val block: Pair<String, MissingBlock>? = null,
    val confirm: QueueConfirm? = null,
    val working: String? = null,
) {
    fun source(item: DifferenceItem): ViewSource = when {
        item.row.remotePath == null -> ViewSource.PHONE
        group.side == DiffSide.NAS_ONLY -> ViewSource.NAS
        group.side == DiffSide.PHONE_ONLY -> ViewSource.PHONE
        else -> sources[item.id]
            ?: if (item.entry.deletedInApp || item.row.status == BackupStatus.PHONE_GONE) ViewSource.NAS else ViewSource.PHONE
    }

    /** Whether the user can choose between the phone file and the NAS copy. */
    fun canSwitch(item: DifferenceItem): Boolean =
        item.row.remotePath != null && (group.side == DiffSide.BOTH || group.side == DiffSide.UNKNOWN)

    /**
     * The NAS delete of [item] as it would be queued now: only for a file proven only on the NAS in this group's snapshot,
     * for the NAS of that snapshot, bound to this one backup record and to the NAS copy as read when shown. Null when any
     * of it is missing; the queue checks it all again.
     */
    fun queueItem(item: DifferenceItem): NasOnlyItem? {
        if (group.side != DiffSide.NAS_ONLY || item.entry.intentId != null || source(item) != ViewSource.NAS) return null
        val row = item.row
        val path = row.remotePath ?: return null
        val sha = row.sha256 ?: return null
        val scope = scope ?: return null
        val pin = previews[item.id]?.pin ?: return null
        return NasOnlyItem(path, sha, row.size, row.name, row.capturedAt, setOf(row.key), pin, scope)
    }

    /**
     * The actions offered for [item]. Unknown items are never deleted; an item already queued is not queued again; a file
     * on the phone only goes through the usual phone delete, which decides about the NAS copy itself.
     */
    fun actions(item: DifferenceItem): List<DiffAction> {
        val mark = marks[item.id]
        val queued = item.entry.intentId != null || (mark?.action == DiffAction.QUEUE_NAS_DELETE && !mark.failed)
        val phone = DiffAction.DELETE_PHONE.takeIf { item.row.source == MediaStoreScanner.SOURCE }
        return when (group.side) {
            DiffSide.NAS_ONLY -> listOfNotNull(DiffAction.KEEP, DiffAction.RESTORE, DiffAction.QUEUE_NAS_DELETE.takeUnless { queued })
            DiffSide.PHONE_ONLY -> listOfNotNull(DiffAction.KEEP, DiffAction.BACK_UP, phone)
            DiffSide.BOTH -> listOfNotNull(DiffAction.KEEP, phone)
            DiffSide.UNKNOWN -> listOf(DiffAction.KEEP)
        }
    }

    /** A NAS delete needs the NAS copy as read when shown; nothing starts while another action or question is open. */
    fun enabled(item: DifferenceItem, action: DiffAction): Boolean {
        val mark = marks[item.id]
        return working == null && confirm == null && (mark == null || mark.failed || mark.action == DiffAction.KEEP) &&
            (action != DiffAction.QUEUE_NAS_DELETE || queueItem(item) != null)
    }
}

/** Not sent and not ended: the queue can still cancel it, and the NAS file stays. */
val PendingNasDelete.cancellable: Boolean get() = !sent && !state.terminal

/** Sent with an unknown outcome: closing only ends it; it undoes nothing and never retries. */
val PendingNasDelete.acknowledgeable: Boolean get() = sent && state == IntentState.NEEDS_REVIEW

/** Waiting too long for Android's trash answer: only the user decides, by checking the phone trash again. */
val PendingNasDelete.staleArm: Boolean get() = state == IntentState.ARMED && note == IntentNote.ARM_STALE

/**
 * The differences overview and one fixed group of it. Opening, paging, switching the shown copy and closing change
 * nothing; only an explicit action on the shown item does. A NAS delete is only queued after its own confirmation of
 * the current item with the NAS copy as read when shown; any change of item, copy or pin drops the confirmation.
 * All work of a group runs as a child of it: closing cancels it, and it never writes into a group opened later.
 */
class DifferencesViewModel(
    private val snapshots: Flow<DiffSnapshot?>,
    private val refreshes: Flow<DiffRefresh>,
    private val startRefresh: () -> Unit,
    private val intents: Flow<List<PendingNasDelete>>,
    private val waits: Flow<WaitReason?>,
    /** Queues NAS deletes; the queue makes the request ids and checks every item again. */
    private val enqueueNas: suspend (List<NasOnlyItem>) -> EnqueueResult,
    private val cancelIntent: suspend (String) -> CancelResult,
    /** Closes a request; it undoes nothing and never retries. False when it was not closed. */
    private val closeReview: suspend (String, ReviewDecision) -> Boolean,
    /** Checks the phone trash for a stale armed request again; it waits again or ends. */
    private val confirmArm: suspend (String) -> Boolean,
    /** Fresh check of both copies, the operation gate and running work; null when the action may start. */
    private val check: suspend (BackupFileEntity) -> MissingBlock?,
    private val restore: suspend (BackupFileEntity) -> MissingRestore,
    private val backUpAgain: suspend (BackupFileEntity) -> MissingBlock?,
    private val previewNas: suspend (BackupFileEntity) -> NasPreview,
    /** Hands the phone file to the usual phone delete, which asks its own questions and may also delete the NAS copy. */
    private val deletePhone: (BackupFileEntity) -> Unit,
) : ViewModel() {
    private val _state = MutableStateFlow(DifferencesUiState())
    val state: StateFlow<DifferencesUiState> = _state.asStateFlow()

    private val _group = MutableStateFlow<DifferenceGroupState?>(null)
    val group: StateFlow<DifferenceGroupState?> = _group.asStateFlow()

    /** Parent of all work of the open group; cancelled when it closes. */
    private var groupScope: CoroutineScope? = null
    private val previewing = HashSet<String>()

    /** Follows the comparison and the queue while the overview is shown; ends with the caller. */
    suspend fun watch(): Unit = coroutineScope {
        launch { snapshots.collect { s -> _state.update { it.copy(snapshot = s) } } }
        launch { refreshes.collect { r -> _state.update { it.copy(refresh = r) } } }
        launch { intents.collect { i -> _state.update { it.copy(intents = i) } } }
        launch { waits.collect { w -> _state.update { it.copy(wait = w) } } }
    }

    fun refresh() = startRefresh()

    fun filter(side: DiffSide?) = _state.update { it.copy(filter = side) }

    fun dismissNote() = _state.update { it.copy(note = null) }

    /** Opens the entries of [side] as listed now, at [startId]; entries listed later never join. */
    fun open(side: DiffSide, startId: String? = null) {
        val snapshot = _state.value.snapshot ?: return
        val group = DifferenceGroup.of(side, snapshot.entries, startId) ?: return
        close()
        groupScope = CoroutineScope(viewModelScope.coroutineContext + SupervisorJob(viewModelScope.coroutineContext[Job]))
        _group.value = DifferenceGroupState(group, snapshot.scope)
        preview(group.current)
    }

    /** Back to the overview; nothing is kept, queued or deleted by closing. */
    fun close() {
        groupScope?.cancel()
        groupScope = null
        previewing.clear()
        _group.value = null
    }

    fun select(id: String) {
        _group.update { it?.copy(group = it.group.select(id), confirm = it.confirm?.takeIf { c -> c.id == id }) }
        _group.value?.group?.current?.takeIf { it.id == id }?.let(::preview)
    }

    fun showSource(id: String, source: ViewSource) {
        val state = _group.value ?: return
        val item = state.group.items.firstOrNull { it.id == id } ?: return
        if (!state.canSwitch(item)) return
        _group.update { it?.copy(sources = it.sources + (id to source), confirm = null) }
        preview(item)
    }

    fun dismissConfirm() = _group.update { it?.copy(confirm = null) }

    fun act(id: String, action: DiffAction) {
        val state = _group.value ?: return
        val item = state.group.current.takeIf { it.id == id } ?: return
        if (action !in state.actions(item) || !state.enabled(item, action)) return
        when (action) {
            DiffAction.KEEP -> {
                _group.update { it?.copy(marks = it.marks + (id to DiffMark(DiffAction.KEEP)), group = it.group.moveNext(), block = null) }
                _group.value?.group?.current?.let(::preview)
            }
            DiffAction.QUEUE_NAS_DELETE -> {
                val queued = state.queueItem(item) ?: return
                _group.update { it?.copy(confirm = QueueConfirm(id, queued), block = null) }
            }
            DiffAction.DELETE_PHONE -> {
                _group.update { it?.copy(marks = it.marks + (id to DiffMark(DiffAction.DELETE_PHONE)), block = null) }
                deletePhone(item.row)
            }
            DiffAction.RESTORE -> work(id, action) {
                check(item.row) ?: run {
                    ensureActive()
                    val r = withContext(NonCancellable) { restore(item.row) }
                    r.block ?: if (r.workId != null) null else MissingBlock.FAILED
                }
            }
            DiffAction.BACK_UP -> work(id, action) {
                check(item.row) ?: run {
                    ensureActive()
                    withContext(NonCancellable) { backUpAgain(item.row) }
                }
            }
        }
    }

    /**
     * Queues the confirmed NAS delete once, only while the confirmed item is still shown exactly as confirmed (same item,
     * NAS copy, pin and NAS); otherwise the confirmation is dropped and nothing is queued. Never repeated by itself.
     */
    fun confirmQueue() {
        val state = _group.value ?: return
        val c = state.confirm ?: return
        val item = state.group.current
        _group.update { it?.copy(confirm = null) }
        if (state.working != null || item.id != c.id || state.queueItem(item) != c.item) return
        _group.update { it?.copy(working = c.id) }
        launchInGroup {
            val mark = try {
                when (val r = withContext(NonCancellable) { enqueueNas(listOf(c.item)) }) {
                    is EnqueueResult.Queued -> DiffMark(DiffAction.QUEUE_NAS_DELETE)
                    is EnqueueResult.Refused -> DiffMark(DiffAction.QUEUE_NAS_DELETE, failed = true, note = r.byKey[item.row.key])
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                DiffMark(DiffAction.QUEUE_NAS_DELETE, failed = true)
            }
            write { it.copy(working = null, marks = it.marks + (c.id to mark)) }
        }
    }

    fun cancel(intentId: String) = queueCall {
        when (cancelIntent(intentId)) {
            CancelResult.Cancelled -> null
            CancelResult.TooLate -> QueueNote.TOO_LATE
            CancelResult.NotFound -> QueueNote.NOT_FOUND
        }
    }

    fun acknowledge(intentId: String) = queueCall {
        if (closeReview(intentId, ReviewDecision.ACKNOWLEDGE)) null else QueueNote.FAILED
    }

    /** The list shows the outcome: waiting again, or ended because the phone files are not in the trash. */
    fun checkArm(intentId: String) = queueCall {
        confirmArm(intentId)
        null
    }

    private fun queueCall(call: suspend () -> QueueNote?) {
        viewModelScope.launch {
            val note = try {
                call()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                QueueNote.FAILED
            }
            _state.update { it.copy(note = note) }
        }
    }

    private fun work(id: String, action: DiffAction, task: suspend CoroutineScope.() -> MissingBlock?) {
        _group.update { it?.copy(working = id, block = null) }
        launchInGroup {
            val block = try {
                task()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                MissingBlock.FAILED
            }
            write {
                if (block == null) {
                    it.copy(working = null, marks = it.marks + (id to DiffMark(action)))
                } else {
                    it.copy(working = null, block = id to block, marks = it.marks + (id to DiffMark(action, failed = true)))
                }
            }
        }
    }

    /** Reads the NAS copy of [item] once, when it is first shown as its NAS copy. */
    private fun preview(item: DifferenceItem) {
        val state = _group.value ?: return
        if (state.source(item) != ViewSource.NAS || item.id in state.previews || !previewing.add(item.id)) return
        launchInGroup {
            val preview = try {
                previewNas(item.row)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                NasPreview(block = MissingBlock.UNKNOWN)
            }
            write { s ->
                s.copy(previews = s.previews + (item.id to preview), confirm = s.confirm?.takeUnless { it.id == item.id && it.item.pin != preview.pin })
            }
        }
    }

    private fun launchInGroup(block: suspend CoroutineScope.() -> Unit) {
        groupScope?.launch(block = block)
    }

    /** Writes into the group of this job only; a closed group's job ends here without writing. */
    private fun CoroutineScope.write(change: (DifferenceGroupState) -> DifferenceGroupState) {
        ensureActive()
        _group.update { it?.let(change) }
    }
}
