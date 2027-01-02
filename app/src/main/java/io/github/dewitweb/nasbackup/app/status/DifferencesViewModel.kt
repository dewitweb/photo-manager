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
import io.github.dewitweb.nasbackup.app.delete.CloseResult
import io.github.dewitweb.nasbackup.app.delete.EnqueueResult
import io.github.dewitweb.nasbackup.app.delete.NasOnlyItem
import io.github.dewitweb.nasbackup.app.delete.PendingNasDelete
import io.github.dewitweb.nasbackup.app.delete.ReviewDecision
import io.github.dewitweb.nasbackup.app.delete.WaitReason
import io.github.dewitweb.nasbackup.app.gallery.PhonePresence
import io.github.dewitweb.nasbackup.app.indexing.IndexedPhoneCheck
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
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

/** The result of a queue action, told once: a cancel too late, a request that is gone, a close too early, or a failed call. */
enum class QueueNote { TOO_LATE, NOT_FOUND, TOO_EARLY, FAILED }

/** A NAS delete the user is asked to confirm: the shown item and the request exactly as it will be queued. */
data class QueueConfirm(val id: String, val item: NasOnlyItem)

data class DifferenceProof(
    val scope: String?, val checkedAt: Long?, val scannedAt: Long?, val side: DiffSide, val row: BackupFileEntity,
)

data class DifferencesUiState(
    val snapshot: DiffSnapshot? = null,
    val refresh: DiffRefresh? = null,
    val intents: List<PendingNasDelete> = emptyList(),
    /** Why the queued NAS deletes wait now, as the last run found. */
    val wait: WaitReason? = null,
    val filter: DiffSide? = null,
    val note: QueueNote? = null,
    val checkingIndexed: String? = null,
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
    val cached: Boolean = false,
    val checkedAt: Long? = null,
    val scannedAt: Long? = null,
    val currentSnapshot: DiffSnapshot? = null,
    val followSnapshot: Boolean = false,
    val liveIntents: List<PendingNasDelete>? = null,
    val sources: Map<String, ViewSource> = emptyMap(),
    val previews: Map<String, NasPreview> = emptyMap(),
    val marks: Map<String, DiffMark> = emptyMap(),
    val block: Pair<String, MissingBlock>? = null,
    val confirm: QueueConfirm? = null,
    val working: String? = null,
) {
    fun currentProof(item: DifferenceItem): Boolean {
        if (cached || group.side == DiffSide.NOT_BACKED_UP) return false
        if (!followSnapshot) return true
        val snapshot = currentSnapshot ?: return false
        if (snapshot.cached || snapshot.scope == null || snapshot.scope != scope ||
            snapshot.checkedAt == null || snapshot.scannedAt == null ||
            snapshot.checkedAt != checkedAt || snapshot.scannedAt != scannedAt
        ) return false
        val entry = snapshot.entries.firstOrNull { it.id == item.id } ?: return false
        return entry.side == group.side && entry.row?.let { RowFingerprint.of(it) } == RowFingerprint.of(item.row)
    }

    fun canPreview(item: DifferenceItem): Boolean {
        if (!followSnapshot) return true
        val snapshot = currentSnapshot ?: return false
        if (scope == null || snapshot.scope != scope) return false
        return snapshot.entries.firstOrNull { it.id == item.id }?.row?.let { RowFingerprint.of(it) } == RowFingerprint.of(item.row)
    }

    private fun queued(item: DifferenceItem): Boolean =
        liveIntents?.any { !it.state.terminal && it.nasPath == item.row.remotePath }
            ?: (item.entry.intentId != null)

    fun source(item: DifferenceItem): ViewSource = when {
        item.row.remotePath == null -> ViewSource.PHONE
        group.side == DiffSide.NAS_ONLY -> ViewSource.NAS
        group.side == DiffSide.PHONE_ONLY || group.side == DiffSide.NOT_BACKED_UP -> ViewSource.PHONE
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
        if (!currentProof(item) || group.side != DiffSide.NAS_ONLY || queued(item) || source(item) != ViewSource.NAS) return null
        val row = item.row
        val path = row.remotePath ?: return null
        val sha = row.sha256 ?: return null
        val scope = scope ?: return null
        val pin = previews[item.id]?.pin ?: return null
        return NasOnlyItem(path, sha, row.size, row.name, row.capturedAt, setOf(row.key), pin, scope)
    }

    /**
     * The actions offered for [item]. Unknown items and items not backed up are never deleted; an item already queued is not queued again; a file
     * on the phone only goes through the usual phone delete, which decides about the NAS copy itself. A file the user
     * excluded cannot be backed up again: that would drop its record while no upload follows.
     */
    fun actions(item: DifferenceItem): List<DiffAction> {
        if (!currentProof(item)) return listOf(DiffAction.KEEP)
        val mark = marks[item.id]
        val queued = queued(item) || (mark?.action == DiffAction.QUEUE_NAS_DELETE && !mark.failed)
        val phone = DiffAction.DELETE_PHONE.takeIf { item.row.source == MediaStoreScanner.SOURCE }
        return when (group.side) {
            DiffSide.NAS_ONLY -> listOfNotNull(DiffAction.KEEP, DiffAction.RESTORE, DiffAction.QUEUE_NAS_DELETE.takeUnless { queued })
            DiffSide.PHONE_ONLY -> listOfNotNull(DiffAction.KEEP, DiffAction.BACK_UP.takeUnless { item.entry.excluded }, phone)
            DiffSide.BOTH -> listOfNotNull(DiffAction.KEEP, phone)
            DiffSide.NOT_BACKED_UP, DiffSide.UNKNOWN -> listOf(DiffAction.KEEP)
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
    /** Closes a request; it undoes nothing and never retries. */
    private val closeReview: suspend (String, ReviewDecision) -> CloseResult,
    /** Checks the phone trash for a stale armed request again; it waits again or ends. */
    private val confirmArm: suspend (String) -> Boolean,
    /** Checks process-local evidence and the current rows and NAS, without relying on the display collector. */
    private val authoritative: suspend (String?, Long?, Long?, DiffSide, BackupFileEntity) -> Boolean,
    /** Fresh check of both copies, the operation gate and running work; null when the action may start. */
    private val check: suspend (BackupFileEntity) -> MissingBlock?,
    private val restore: suspend (BackupFileEntity) -> MissingRestore,
    private val backUpAgain: suspend (BackupFileEntity) -> MissingBlock?,
    private val previewNas: suspend (String?, BackupFileEntity) -> NasPreview,
    /** Hands the phone file to the usual phone delete, which asks its own questions and may also delete the NAS copy. */
    private val deletePhone: (BackupFileEntity) -> Unit,
    private val guardedEnqueue: suspend (DifferenceProof, List<NasOnlyItem>) -> EnqueueResult? = { _, items -> enqueueNas(items) },
    private val guardedRestore: suspend (DifferenceProof) -> MissingRestore = { restore(it.row) },
    private val guardedBackup: suspend (DifferenceProof) -> MissingBlock? = { backUpAgain(it.row) },
    private val guardedPhone: (DifferenceProof) -> Unit = { deletePhone(it.row) },
    private val checkIndexed: suspend (String) -> IndexedPhoneCheck = { IndexedPhoneCheck(PhonePresence.UNKNOWN) },
    private val phoneChanges: Flow<Unit> = emptyFlow(),
) : ViewModel() {
    private val _state = MutableStateFlow(DifferencesUiState())
    val state: StateFlow<DifferencesUiState> = _state.asStateFlow()

    private val _group = MutableStateFlow<DifferenceGroupState?>(null)
    val group: StateFlow<DifferenceGroupState?> = _group.asStateFlow()

    /** Parent of all work of the open group; cancelled when it closes. */
    private var groupScope: CoroutineScope? = null
    private val previewing = HashSet<String>()
    private var baseSnapshot: DiffSnapshot? = null
    private var indexedCheck: Job? = null

    /** Follows the comparison and the queue while the overview is shown; ends with the caller. */
    suspend fun watch(): Unit = coroutineScope {
        _state.update { it.copy(snapshot = baseSnapshot) }
        launch { snapshots.collect { s ->
            val base = baseSnapshot
            if (base != null && s != null && s != base && s.content() == base.content()) {
                // Only the queue badges changed; keep a phone check result and its running check.
                baseSnapshot = s
                val badges = s.entries.associate { it.id to it.intentId }
                _state.update { state ->
                    state.copy(snapshot = state.snapshot?.let { shown ->
                        shown.copy(entries = shown.entries.map { it.copy(intentId = badges[it.id]) })
                    })
                }
            } else if (s != base) {
                indexedCheck?.cancel()
                indexedCheck = null
                baseSnapshot = s
                _state.update { it.copy(snapshot = s, checkingIndexed = null) }
            }
            _group.update { group ->
                group?.copy(currentSnapshot = s)?.let { current ->
                    current.copy(previews = current.previews.filterKeys { id ->
                        current.group.items.firstOrNull { it.id == id }?.let(current::canPreview) == true
                    })
                }
            }
            _group.value?.group?.current?.let(::preview)
        } }
        launch { refreshes.collect { r -> _state.update { it.copy(refresh = r) } } }
        launch { intents.collect { i ->
            _state.update { it.copy(intents = i) }
            _group.update { it?.copy(liveIntents = i) }
        } }
        launch { waits.collect { w -> _state.update { it.copy(wait = w) } } }
        launch {
            phoneChanges.collect {
                cancelIndexed()
                _state.update { it.copy(snapshot = baseSnapshot) }
            }
        }
    }

    fun refresh() {
        cancelIndexed()
        _state.update { it.copy(snapshot = baseSnapshot) }
        startRefresh()
    }

    fun cancelIndexed() {
        indexedCheck?.cancel()
        indexedCheck = null
        _state.update { it.copy(checkingIndexed = null) }
    }

    fun checkIndexed(path: String) {
        val snapshot = _state.value.snapshot ?: return
        if (snapshot.entries.none { it.row == null && it.nasPath == path }) return
        cancelIndexed()
        _state.update { it.copy(checkingIndexed = path) }
        indexedCheck = viewModelScope.launch {
            val result = try {
                checkIndexed.invoke(path)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                IndexedPhoneCheck(PhonePresence.UNKNOWN)
            }
            _state.update { current ->
                if (current.checkingIndexed != path ||
                    baseSnapshot?.content() != snapshot.content() && current.snapshot?.content() != snapshot.content()
                ) current
                else {
                    val side = when (result.presence) {
                        PhonePresence.PRESENT -> DiffSide.BOTH
                        PhonePresence.ABSENT -> DiffSide.NAS_ONLY
                        PhonePresence.UNKNOWN -> DiffSide.UNKNOWN
                    }
                    val entries = current.snapshot?.entries.orEmpty()
                    val paired = if (side == DiffSide.BOTH) entries.firstOrNull { entry ->
                        val row = entry.row
                        row != null && !entry.viewOnly && result.matches.any { match ->
                            row.key == match.key && row.source == match.source && row.uri == match.uri &&
                                row.size == match.size && row.modifiedAt == match.modifiedAt
                        }
                    } else null
                    val updated = entries.mapNotNull { entry ->
                        when {
                            entry == paired -> entry.copy(side = DiffSide.BOTH, reason = null, nasPath = path, viewOnly = true)
                            entry.row == null && entry.nasPath == path && paired != null -> null
                            entry.row == null && entry.nasPath == path ->
                                entry.copy(side = side, reason = if (side == DiffSide.NAS_ONLY) DiffReason.PHONE_MISSING else null)
                            else -> entry
                        }
                    }
                    current.copy(checkingIndexed = null, snapshot = current.snapshot?.copy(entries = updated))
                }
            }
        }
    }

    fun filter(side: DiffSide?) = _state.update { it.copy(filter = side) }

    fun dismissNote() = _state.update { it.copy(note = null) }

    /** Opens the entries of [side] as listed now, at [startId]; entries listed later never join. */
    fun open(side: DiffSide, startId: String? = null) {
        val snapshot = _state.value.snapshot ?: return
        val group = DifferenceGroup.of(side, snapshot.entries, startId) ?: return
        close()
        groupScope = CoroutineScope(viewModelScope.coroutineContext + SupervisorJob(viewModelScope.coroutineContext[Job]))
        _group.value = DifferenceGroupState(
            group, snapshot.scope, cached = snapshot.cached, checkedAt = snapshot.checkedAt, scannedAt = snapshot.scannedAt,
            currentSnapshot = snapshot, followSnapshot = true, liveIntents = _state.value.intents,
        )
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
        if (action != DiffAction.KEEP && !state.currentProof(item)) {
            _group.update { it?.copy(block = id to MissingBlock.CHANGED) }
            return
        }
        if (action !in state.actions(item) || !state.enabled(item, action)) return
        when (action) {
            // Stays on this item: only paging selects another one, so the banner, the page and its buttons are about the same file.
            DiffAction.KEEP -> _group.update { it?.copy(marks = it.marks + (id to DiffMark(DiffAction.KEEP)), block = null) }
            DiffAction.QUEUE_NAS_DELETE -> {
                val queued = state.queueItem(item) ?: return
                _group.update { it?.copy(working = id, block = null) }
                launchInGroup {
                    val valid = authorized(state, item)
                    write { current ->
                        if (valid && current.queueItem(item) == queued) {
                            current.copy(working = null, confirm = QueueConfirm(id, queued))
                        } else {
                            current.copy(working = null, block = id to MissingBlock.CHANGED)
                        }
                    }
                }
            }
            DiffAction.DELETE_PHONE -> work(id, action) {
                if (!authorized(state, item)) MissingBlock.CHANGED else {
                    ensureActive()
                    guardedPhone(state.proof(item))
                    null
                }
            }
            DiffAction.RESTORE -> work(id, action) {
                if (!authorized(state, item)) return@work MissingBlock.CHANGED
                check(item.row) ?: run {
                    ensureActive()
                    if (!authorized(state, item)) return@work MissingBlock.CHANGED
                    val r = withContext(NonCancellable) { guardedRestore(state.proof(item)) }
                    r.block ?: if (r.workId != null) null else MissingBlock.FAILED
                }
            }
            DiffAction.BACK_UP -> work(id, action) {
                if (!authorized(state, item)) return@work MissingBlock.CHANGED
                check(item.row) ?: run {
                    ensureActive()
                    if (!authorized(state, item)) return@work MissingBlock.CHANGED
                    withContext(NonCancellable) { guardedBackup(state.proof(item)) }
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
        if (!state.currentProof(item) || state.working != null || item.id != c.id || state.queueItem(item) != c.item) {
            _group.update { it?.copy(block = c.id to MissingBlock.CHANGED) }
            return
        }
        _group.update { it?.copy(working = c.id) }
        launchInGroup {
            val mark = try {
                if (!authorized(state, item) || _group.value?.queueItem(item) != c.item) {
                    write { it.copy(working = null, block = c.id to MissingBlock.CHANGED) }
                    return@launchInGroup
                }
                when (val r = withContext(NonCancellable) { guardedEnqueue(state.proof(item), listOf(c.item.copy(originalApproved = true))) }) {
                    is EnqueueResult.Queued -> DiffMark(DiffAction.QUEUE_NAS_DELETE)
                    is EnqueueResult.Refused -> DiffMark(DiffAction.QUEUE_NAS_DELETE, failed = true, note = r.byKey[item.row.key])
                    null -> {
                        write { it.copy(working = null, block = c.id to MissingBlock.CHANGED) }
                        return@launchInGroup
                    }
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
        when (closeReview(intentId, ReviewDecision.ACKNOWLEDGE)) {
            CloseResult.CLOSED -> null
            CloseResult.TOO_EARLY -> QueueNote.TOO_EARLY
            CloseResult.NOT_CLOSED -> QueueNote.FAILED
        }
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

    private suspend fun authorized(state: DifferenceGroupState, item: DifferenceItem): Boolean {
        if (!state.currentProof(item)) return false
        val valid = try {
            authoritative(state.scope, state.checkedAt, state.scannedAt, state.group.side, item.row)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

        currentCoroutineContext().ensureActive()
        val current = _group.value ?: return false
        return valid && current.scope == state.scope && current.checkedAt == state.checkedAt && current.scannedAt == state.scannedAt &&
            current.group.side == state.group.side && current.group.current.id == item.id && current.currentProof(item)
    }

    private fun DifferenceGroupState.proof(item: DifferenceItem) =
        DifferenceProof(scope, checkedAt, scannedAt, group.side, item.row)

    /** Reads the NAS copy of [item] once, when it is first shown as its NAS copy. */
    private fun preview(item: DifferenceItem) {
        val state = _group.value ?: return
        if (!state.canPreview(item) || state.source(item) != ViewSource.NAS || item.id in state.previews || !previewing.add(item.id)) return
        launchInGroup {
            val preview = try {
                previewNas(state.scope, item.row)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                NasPreview(block = MissingBlock.UNKNOWN)
            }
            write { s ->
                if (!s.canPreview(item)) s else
                    s.copy(previews = s.previews + (item.id to preview), confirm = s.confirm?.takeUnless { it.id == item.id && it.item.pin != preview.pin })
            }
            previewing.remove(item.id)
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

/** The snapshot without its queue badges; a badge change does not end a phone check. */
private fun DiffSnapshot.content() = copy(entries = entries.map { it.copy(intentId = null) })
