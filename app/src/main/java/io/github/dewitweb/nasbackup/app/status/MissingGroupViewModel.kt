// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.delete.DeleteOutcome
import io.github.dewitweb.nasbackup.app.delete.DeletePlan
import io.github.dewitweb.nasbackup.app.delete.DeleteResult
import io.github.dewitweb.nasbackup.app.delete.NasCopyUnrecorded
import io.github.dewitweb.nasbackup.app.delete.NasPin
import io.github.dewitweb.nasbackup.app.delete.PhoneCopyUnrecorded
import io.github.dewitweb.nasbackup.app.delete.SurvivorBlock
import io.github.dewitweb.nasbackup.app.delete.SurvivorDecision
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.UUID

/** What the user asked for one item of a missing-file group. */
enum class MissingAction { RESTORE, BACK_UP, DELETE }

/**
 * An action asked for one item; [failed] when it ended without a confirmed result, so the item stays missing.
 * [unrecorded] when a NAS copy was deleted but the app could not record it.
 */
data class MissingMark(val action: MissingAction, val failed: Boolean = false, val unrecorded: Boolean = false)

/** Why an action did not start; nothing was changed. EXCLUDED: the user left the file out of the backup. The last three: see [backupBlock]. */
enum class MissingBlock {
    BUSY, CHANGED, REAPPEARED, SURVIVOR_GONE, UNKNOWN, LOCKED, SHARED, NOT_ON_NAS, UNSUPPORTED, FAILED, EXCLUDED, FOLDER_REMOVED, VIDEOS_OFF, NO_ACCESS
}

/** The NAS copy as read when the viewer first showed it: [pin] its size and time, else [block] why it is not shown. */
data class NasPreview(val pin: NasPin? = null, val block: MissingBlock? = null)

/** A restore asked for one item: the [workId] of its own restore, else [block] why it did not start. */
data class MissingRestore(val workId: UUID? = null, val block: MissingBlock? = null)

/**
 * One missing-file group opened from the warning. [group] is the fixed snapshot; [fresh] the current rows of its keys
 * (null until read). [block] tells why the last action on an item did not start; [confirm] is a delete waiting for the
 * user's confirmation.
 */
data class MissingGroupState(
    val group: MissingPhotoGroup,
    val marks: Map<String, MissingMark> = emptyMap(),
    val fresh: Map<String, BackupFileEntity>? = null,
    val block: Pair<String, MissingBlock>? = null,
    val confirm: Pair<String, DeletePlan>? = null,
    val working: String? = null,
    val previews: Map<String, NasPreview> = emptyMap(),
) {
    /** The item is no longer missing in the same way, without a confirmed action of this group (e.g. it came back). */
    fun changed(key: String): Boolean {
        val rows = fresh ?: return false
        val snapshot = group.items.firstOrNull { it.key == key } ?: return false
        return rows[key]?.status != snapshot.status
    }
}

/**
 * Pages through one group of files another app removed. Opening, paging and closing change nothing; only an explicit
 * action on the shown item does, after a fresh [check]. An item leaves the group only with a confirmed result: a
 * restored phone copy, a NAS copy backed up again, or a delete that ran. Queued or failed items stay, with their mark.
 */
class MissingGroupViewModel(
    private val rows: (List<String>) -> Flow<List<BackupFileEntity>>,
    /** Fresh check of both copies, the operation gate and running work; null when the action may start. */
    private val check: suspend (BackupFileEntity) -> MissingBlock?,
    /** Queues the restore of the NAS copy alone, as its own restore. */
    private val restore: suspend (BackupFileEntity) -> MissingRestore,
    /** Why a new backup would not copy the file (see [backupBlock]); null when it would. Its reason wins over [check] for a backup, except FAILED: then the reason is not known. */
    private val backUpBlock: suspend (BackupFileEntity) -> MissingBlock?,
    /** Queues the phone file for a new backup; null when queued. */
    private val backUpAgain: suspend (BackupFileEntity) -> MissingBlock?,
    private val decideDelete: suspend (BackupFileEntity) -> SurvivorDecision,
    /** Schedules the delete; false when it cannot start now (e.g. another grouped delete runs). */
    private val scheduleDelete: (DeletePlan) -> Boolean,
    private val executed: Flow<DeleteResult>,
    private val hidden: Flow<Set<String>>,
    /**
     * How the restore with this id of this NAS file ended: null while it waits or runs, true when it succeeded with
     * exactly one file restored, false otherwise (also when its record is gone and the file is no longer queued).
     */
    private val restoreEnded: (UUID, String) -> Flow<Boolean?>,
    /** Whether the missing row is gone and a phone file with its content is backed up to the same NAS file. */
    private val restoredCopy: suspend (BackupFileEntity) -> Boolean,
    /** A fresh look at the NAS copy of an item, when the viewer first shows it. */
    private val previewNas: suspend (BackupFileEntity) -> NasPreview,
    /** Records that the user saw that the NAS copies of these excluded files are gone. */
    private val recordSeen: suspend (List<String>) -> Unit,
    private val approveOriginal: suspend (DeletePlan) -> DeletePlan? = { it },
) : ViewModel() {
    private val _state = MutableStateFlow<MissingGroupState?>(null)
    val state: StateFlow<MissingGroupState?> = _state.asStateFlow()

    private var watch: Job? = null

    /** Deletes scheduled from this group: item key to the id the deletion hides. */
    private val deletes = HashMap<String, String>()
    private val seenHidden = HashSet<String>()
    private val previewing = HashSet<String>()

    /** Opens the group of [kind] with the [shown] rows of the warning; rows added later never join it. */
    fun open(kind: MissingPhotoGroupKind, shown: List<BackupFileEntity>) {
        val group = MissingPhotoGroup.of(kind, shown) ?: return
        close()
        _state.value = MissingGroupState(group)
        val keys = group.items.map { it.key }
        watch = viewModelScope.launch {
            launch { rows(keys).collect { onRows(it) } }
            launch { executed.collect { onExecuted(it) } }
            launch { hidden.collect { onHidden(it) } }
        }
        preview(group.current.key)
    }

    /** Back to the warning; nothing is acknowledged, queued or deleted by closing. */
    fun close() {
        watch?.cancel()
        watch = null
        deletes.clear()
        seenHidden.clear()
        previewing.clear()
        _state.value = null
    }

    fun select(key: String) {
        update { it.copy(group = it.group.select(key)) }
        preview(key)
    }

    fun dismissBlock() = update { it.copy(block = null) }

    fun dismissConfirm() = update { it.copy(confirm = null) }

    /** Starts [action] for the item with [key], as shown; never for another item. */
    fun act(key: String, action: MissingAction) {
        val s = _state.value ?: return
        if (s.working != null || s.confirm != null) return
        val item = s.group.items.firstOrNull { it.key == key } ?: return
        val mark = s.marks[key]
        if (mark != null && !mark.failed) return
        if (!allowed(s.group.kind, action)) return
        update { it.copy(working = key, block = null) }
        // Runs only while this group is open: work of a closed group never acts or writes into the next one.
        child {
            var workId: UUID? = null
            val block = try {
                val skip = if (action == MissingAction.BACK_UP) backUpBlock(item) else null
                skip.takeIf { it != MissingBlock.FAILED } ?: check(item).also { ensureActive() } ?: skip ?: when (action) {
                    MissingAction.RESTORE -> restore(item).let { started ->
                        workId = started.workId
                        started.block ?: if (started.workId == null) MissingBlock.FAILED else null
                    }
                    MissingAction.BACK_UP -> backUpAgain(item)
                    MissingAction.DELETE -> when (val decision = decideDelete(item)) {
                        is SurvivorDecision.Blocked -> decision.reason.block
                        is SurvivorDecision.Confirm -> {
                            // A NAS copy is only offered as the user saw it, read fresh when it was shown.
                            val preview = _state.value?.previews?.get(key)
                            val plan = if (decision.plan.nasPath == null) decision.plan else preview?.pin?.let { decision.plan.copy(nasPin = it) }
                            if (plan == null) {
                                preview?.block ?: MissingBlock.UNKNOWN
                            } else {
                                ensureActive()
                                update { it.copy(working = null, confirm = key to plan) }
                                return@child
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                MissingBlock.FAILED
            }
            // Also after a failure: a closed group gets no result. A restore already queued still runs.
            ensureActive()
            update { current ->
                if (block != null) {
                    current.copy(working = null, block = key to block)
                } else {
                    current.copy(working = null, marks = current.marks + (key to MissingMark(action)))
                }
            }
            if (block == null) workId?.let { follow(key, item, it) }
        }
    }

    /** The user saw the items with [keys] of the excluded files: they leave this group. Nothing else changes, so no copy is checked. */
    fun acknowledge(keys: Set<String>) {
        val s = _state.value ?: return
        if (s.group.kind != MissingPhotoGroupKind.EXCLUDED_NAS_GONE || s.working != null) return
        val key = s.group.current.key
        update { it.copy(working = key, block = null) }
        child {
            val saved = try {
                recordSeen(s.group.items.map { it.key }.filter { it in keys })
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            ensureActive()
            update { it.copy(working = null, block = if (saved) null else key to MissingBlock.FAILED) }
            if (saved) resolve(keys)
        }
    }

    /**
     * The user confirmed the delete, with the warning that it may be the last copy. Both copies are checked again first,
     * as they may have changed while the question was open.
     */
    fun confirmDelete() {
        val s = _state.value ?: return
        if (s.working != null) return
        val (key, plan) = s.confirm ?: return
        val item = s.group.items.firstOrNull { it.key == key } ?: return
        update { it.copy(confirm = null, working = key) }
        child {
            val block = try {
                check(item).also { ensureActive() } ?: when (val decision = decideDelete(item)) {
                    is SurvivorDecision.Blocked -> decision.reason.block
                    is SurvivorDecision.Confirm -> if (decision.plan.copy(nasPin = plan.nasPin) == plan) null else MissingBlock.CHANGED
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                MissingBlock.FAILED
            }
            ensureActive()
            if (block != null) {
                update { it.copy(working = null, block = key to block) }
                return@child
            }
            val approved = try { approveOriginal(plan) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            if (approved == null) {
                update { it.copy(working = null, block = key to MissingBlock.CHANGED) }
                return@child
            }
            deletes[key] = approved.nasPath ?: approved.phone.first().key
            seenHidden -= key
            if (!scheduleDelete(approved)) {
                deletes -= key
                update { it.copy(working = null, block = key to MissingBlock.BUSY) }
                return@child
            }
            update { it.copy(working = null, marks = it.marks + (key to MissingMark(MissingAction.DELETE))) }
        }
    }

    private suspend fun onRows(list: List<BackupFileEntity>) {
        val byKey = list.associateBy { it.key }
        update { it.copy(fresh = byKey) }
        val s = _state.value ?: return
        val done = HashSet<String>()
        val failed = HashSet<String>()
        for ((key, mark) in s.marks) {
            val row = byKey[key]
            when (mark.action) {
                MissingAction.BACK_UP -> when {
                    row?.status == BackupStatus.DONE && row.remotePath != null -> done += key
                    row?.status == BackupStatus.FAILED -> failed += key
                }
                MissingAction.RESTORE, MissingAction.DELETE -> {}
            }
        }
        fail(failed)
        resolve(done)
    }

    private fun onExecuted(result: DeleteResult) {
        val s = _state.value ?: return
        for ((key, id) in deletes.toMap()) {
            val nas = result.plan.soleRef == key && result.plan.nasPath == id
            val phone = result.plan.nasPath == null && result.plan.phone.any { it.key == key }
            if (!nas && !phone) continue
            deletes -= key
            if ((nas && result.nasDeleted) || (phone && result.phoneTrashed && result.outcome is DeleteOutcome.Done)) {
                resolve(setOf(key))
            } else if (s.group.items.any { it.key == key }) {
                val cause = (result.outcome as? DeleteOutcome.Failed)?.cause
                val unrecorded = cause is NasCopyUnrecorded || cause is PhoneCopyUnrecorded
                update { it.copy(marks = it.marks + (key to MissingMark(MissingAction.DELETE, failed = true, unrecorded = unrecorded))) }
            }
        }
    }

    /** A delete no longer hidden without a result was undone: the item can be acted on again. */
    private fun onHidden(ids: Set<String>) {
        for ((key, id) in deletes) {
            if (id in ids) {
                seenHidden += key
            } else if (key in seenHidden) {
                seenHidden -= key
                update { s -> if (s.marks[key] == MissingMark(MissingAction.DELETE)) s.copy(marks = s.marks - key) else s }
            }
        }
    }

    /**
     * Follows the item's own restore, also when it ended before this looked. Only a restore that succeeded with the file
     * restored, and the missing row resolved to the same NAS file, resolves the item; anything else leaves it unconfirmed.
     */
    private fun follow(key: String, item: BackupFileEntity, workId: UUID) = child {
        val confirmed = try {
            val path = item.remotePath
            path != null && restoreEnded(workId, path).filterNotNull().first() && restoredCopy(item)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        if (confirmed) resolve(setOf(key)) else fail(setOf(key))
    }

    /** Reads the NAS copy of the item once, when it is first shown; never ahead of that. */
    private fun preview(key: String) {
        val s = _state.value ?: return
        if (s.group.kind != MissingPhotoGroupKind.PHONE_GONE || !previewing.add(key)) return
        val item = s.group.items.firstOrNull { it.key == key } ?: return
        child {
            val preview = try {
                previewNas(item)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                NasPreview(block = MissingBlock.UNKNOWN)
            }
            update { it.copy(previews = it.previews + (key to preview)) }
        }
    }

    /** Runs [block] while this group is open; closing stops it. */
    private fun child(block: suspend CoroutineScope.() -> Unit) {
        watch?.let { viewModelScope.launch(it, block = block) }
    }

    private fun fail(keys: Set<String>) {
        if (keys.isEmpty()) return
        update { s -> s.copy(marks = s.marks + keys.mapNotNull { k -> s.marks[k]?.let { k to it.copy(failed = true) } }) }
    }

    private fun resolve(keys: Set<String>) {
        if (keys.isEmpty()) return
        val s = _state.value ?: return
        val group = s.group.confirmResolved(keys)
        if (group == null) {
            close()
            return
        }
        _state.value = s.copy(
            group = group,
            marks = s.marks - keys,
            block = s.block?.takeIf { it.first !in keys },
            confirm = s.confirm?.takeIf { it.first !in keys },
        )
    }

    private inline fun update(change: (MissingGroupState) -> MissingGroupState) {
        _state.value?.let { _state.value = change(it) }
    }

    private fun allowed(kind: MissingPhotoGroupKind, action: MissingAction) = when (action) {
        MissingAction.RESTORE -> kind == MissingPhotoGroupKind.PHONE_GONE
        MissingAction.BACK_UP -> kind == MissingPhotoGroupKind.NAS_GONE
        MissingAction.DELETE -> kind != MissingPhotoGroupKind.EXCLUDED_NAS_GONE
    }

    private val SurvivorBlock.block: MissingBlock
        get() = when (this) {
            SurvivorBlock.LOCKED -> MissingBlock.LOCKED
            SurvivorBlock.SHARED -> MissingBlock.SHARED
            SurvivorBlock.NOT_ON_NAS -> MissingBlock.NOT_ON_NAS
            SurvivorBlock.UNSUPPORTED -> MissingBlock.UNSUPPORTED
            SurvivorBlock.CHANGED -> MissingBlock.CHANGED
        }
}
