// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import android.util.Log
import androidx.room.withTransaction
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.IntentNote
import io.github.dewitweb.nasbackup.app.data.IntentOrigin
import io.github.dewitweb.nasbackup.app.data.IntentState
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.data.NasDeleteIntentEntity
import io.github.dewitweb.nasbackup.app.data.NasDeleteMemberEntity
import io.github.dewitweb.nasbackup.app.data.runDurableTransaction
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/** A queued NAS delete as shown to the user. [keys]: the phone files chosen with it. [sent]: the remove may have gone out. */
data class PendingNasDelete(
    val id: String,
    val keys: List<String>,
    val nasPath: String,
    val name: String,
    val capturedAt: Long,
    val origin: IntentOrigin,
    val state: IntentState,
    val note: IntentNote?,
    val wait: WaitReason?,
    val sent: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
)

/** Why a queued NAS delete has not run yet; ARM_PENDING while Android's trash answer is not known. */
enum class WaitReason { OFFLINE, NEEDS_WIFI, BUSY, BACKOFF, UPDATE_PENDING, ARM_PENDING }

sealed interface CancelResult {
    data object Cancelled : CancelResult

    /** The remove may already be on its way or done; nothing can undo it. */
    data object TooLate : CancelResult

    /** No open request with this id (unknown, another installation's, or ended without a remove). */
    data object NotFound : CancelResult
}

enum class CancelReason(val note: IntentNote) { USER(IntentNote.USER_CANCELLED), RESTORE(IntentNote.PHONE_RESTORED) }

sealed interface EnqueueResult {
    data class Queued(val ids: List<String>) : EnqueueResult

    /** Nothing was queued; per phone key why its NAS file must stay. */
    data class Refused(val byKey: Map<String, IntentNote>) : EnqueueResult
}

/**
 * KEEP_NAS ends a request that never sent a remove; ACKNOWLEDGE closes one whose remove may have gone out, and its NAS
 * file proves no backup any more until a NAS check finds it. Neither retries.
 */
enum class ReviewDecision { KEEP_NAS, ACKNOWLEDGE }

/** TOO_EARLY: the NAS may still finish the remove, so the request stays open; see [NasDeleteQueue.CLOSE_AFTER_MS]. */
enum class CloseResult { CLOSED, TOO_EARLY, NOT_CLOSED }

/** The one remove of a NAS file the app deletes at once, as it is recorded in [NasDeleteQueue.markDirectSent]. */
class DirectNasDelete internal constructor(internal val row: NasDeleteIntentEntity)

/** An earlier request to delete this NAS file did not end yet, so no other remove is sent. */
class NasDeleteOpen : IllegalStateException("An earlier delete of this NAS file is still open")

/**
 * One NAS file the user chose to delete as the last copy of phone files [keys] that are gone; [pin] as shown to the user
 * and [scope] the NAS it was checked on ([io.github.dewitweb.nasbackup.app.status.DiffSnapshot.scope]), never the current one.
 */
data class NasOnlyItem(
    val nasPath: String,
    val sha256: String,
    val size: Long,
    val name: String,
    val capturedAt: Long,
    val keys: Set<String>,
    val pin: NasPin,
    val scope: String,
    val originalApproved: Boolean = false,
)

/** One phone item of a BOTH delete as checked right before Android is asked in its trash request [requestId]. */
data class ArmMember(val key: String, val uri: String, val requestId: String, val before: PhoneItemState)

/** One NAS file of a BOTH delete with every phone item whose trash it waits for; [sha256] and [size] of its backup. */
data class ArmItem(
    val nasPath: String,
    val sha256: String,
    val size: Long,
    val name: String,
    val capturedAt: Long,
    val afterNas: AfterNasDelete,
    val members: List<ArmMember>,
    val pin: NasPin? = null,
    val originalApproved: Boolean = false,
)

/** Request ids that now wait for the NAS, that were cancelled (NAS kept), and that still wait for another Android request. */
data class TrashOutcome(val waiting: List<String>, val cancelled: List<String>, val armed: List<String>)

/** The request id per armed NAS path, and why each other NAS path was not armed (its NAS file is kept). */
data class ArmResult(val armed: Map<String, String>, val skipped: Map<String, IntentNote>)

/** The answer of [NasDeleteQueue.markSent]; only [Sent] allows the one remove. */
sealed interface SendPermit {
    /** SENT is committed durably: send the one remove now, never again. */
    data object Sent : SendPermit

    /** The claim is gone (cancelled, or not this owner's). */
    data object Lost : SendPermit

    /** Nothing was written; the claim is still this owner's. [cause] is logged and shown, never hidden. */
    data class NotDurable(val cause: Throwable) : SendPermit

    /** The references changed; the request moved to [state] with [note]. */
    data class Refused(val state: IntentState, val note: IntentNote) : SendPermit
}

/** [Done]: recorded with the forget. [Unrecorded]: needs review. [Unknown]: the database could not be written; still SENT. */
sealed interface AckOutcome {
    data object Done : AckOutcome

    data class Unrecorded(val cause: Throwable) : AckOutcome

    data class Unknown(val cause: Throwable) : AckOutcome
}

/** What the screens may use. */
interface NasDeleteQueueApi {
    /** All requests of this installation, open ones (SENT and reviews included) and history. */
    val intents: Flow<List<PendingNasDelete>>

    /** The open request of phone file [key], else its latest one. */
    fun intentFor(key: String): Flow<PendingNasDelete?>

    /** Call only after the user confirmed deleting these last copies, with the pins just shown. All or nothing. */
    suspend fun enqueueNasOnly(items: List<NasOnlyItem>): EnqueueResult

    suspend fun cancel(id: String, reason: CancelReason = CancelReason.USER): CancelResult

    suspend fun closeReview(id: String, decision: ReviewDecision): CloseResult

    /** The user confirms a stale armed request; it waits only when every phone item is in the trash with its content now. */
    suspend fun confirmStaleArm(id: String): Boolean

    fun kick()
}

/** The NAS a queued delete is meant for, without secrets: another NAS, account, host key or base folder never gets it. */
fun NasSettings.deleteScope(): String = listOf(
    addresses.joinToString(","),
    username,
    hostKeyFingerprint.orEmpty(),
    scopeDir(photoBaseDir),
    scopeDir(folderBaseDir),
).joinToString("\n")

/** An invalid base folder throws: a scope is never made from a guess. */
private fun scopeDir(dir: String): String = if (dir.isBlank()) "" else RemotePaths.normalizeBaseDir(dir)

/**
 * NAS deletes the user chose, run when the NAS can be reached. A request is ARMED before Android asks to trash its phone
 * files and WAITING only after Android's OK with every phone item seen in the trash with its content. Startup never
 * moves an ARMED request: without that proof only the user can. A worker CLAIMs it, checks everything again, and may
 * send the one remove only after [markSent] committed SENT durably; after SENT nothing is sent again. A request is DONE
 * only with the NAS's acknowledgement and the forget of its NAS copy in the same transaction.
 *
 * A NAS file deleted at once ([DeleteExecutor]) never waits here, but its remove has a request too, from SENT on
 * ([markDirectSent]): a remove without a known result blocks what needs this NAS file, also after a crash.
 */
class NasDeleteQueue(
    private val db: BackupDatabase,
    private val identity: InstallIdentity,
    private val scope: suspend () -> String,
    private val phoneStates: suspend (List<String>) -> Map<String, PhoneItemState> = { emptyMap() },
    /** Records phone files the app moved to the trash ([io.github.dewitweb.nasbackup.app.data.BackupFileDao.forgetTrashed]). */
    private val recordTrashed: suspend (List<String>) -> Unit = {},
    /** NAS paths with a restore queued or running. */
    private val restoring: () -> Set<String> = { emptySet() },
    private val kickWorker: () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val prepareDurable: (BackupDatabase) -> Unit = { it.requireFullSynchronous() },
) : NasDeleteQueueApi {
    private val dao get() = db.nasDeletes()

    fun isOriginal(path: String): Boolean = db.nasOriginals().blocks(path, false)

    private suspend fun install(): String = withContext(Dispatchers.IO) { checkedInstallId() }

    private fun checkedInstallId(): String = try {
        identity.installId
    } catch (e: IOException) {
        Log.e(TAG, "The installation id cannot be used; queued NAS deletes stay as they are", e)
        throw e
    }

    override val intents: Flow<List<PendingNasDelete>> = flow {
        val install = checkedInstallId()
        emitAll(
            combine(dao.observeIntents(install), dao.observeMembers(install)) { rows, members ->
                val keys = members.groupBy({ it.intentId }, { it.phoneKey })
                val now = clock()
                rows.map { it.toPending(keys[it.id].orEmpty(), now) }
            },
        )
    }.flowOn(Dispatchers.IO)

    override fun intentFor(key: String): Flow<PendingNasDelete?> = intents.map { list ->
        list.lastOrNull { key in it.keys && !it.state.terminal } ?: list.lastOrNull { key in it.keys }
    }

    override fun kick() = kickWorker()

    /**
     * Saves the user's BOTH approval before Android is asked. A NAS file given twice, without phone items, or with an
     * open request already is not armed, so its delete keeps the NAS file; [ArmResult.skipped] tells the caller why.
     * [approvalScope]: the NAS set up when the user chose; when the NAS set up now differs, nothing is armed.
     */
    suspend fun arm(approvalId: String, approvalScope: String, items: List<ArmItem>): ArmResult {
        if (items.isEmpty()) return ArmResult(emptyMap(), emptyMap())
        val install = install()
        val current = scope()
        val now = clock()
        val duplicates = items.groupBy { it.nasPath }.filterValues { it.size > 1 }.keys
        return db.withTransaction {
            val armed = LinkedHashMap<String, String>()
            val skipped = LinkedHashMap<String, IntentNote>()
            val intents = ArrayList<NasDeleteIntentEntity>()
            val members = ArrayList<NasDeleteMemberEntity>()
            for (item in items) {
                val note = when {
                    approvalScope != current -> IntentNote.SCOPE_CHANGED
                    item.nasPath in duplicates -> IntentNote.ALREADY_QUEUED
                    item.members.isEmpty() -> IntentNote.REF_CHANGED
                    db.nasOriginals().blocks(item.nasPath, false) && !item.originalApproved -> IntentNote.NEEDS_USER
                    dao.activeOn(install, item.nasPath) -> IntentNote.ALREADY_QUEUED
                    else -> null
                }
                if (note != null) {
                    skipped[item.nasPath] = note
                    continue
                }
                val id = UUID.randomUUID().toString()
                intents += NasDeleteIntentEntity(
                    id = id, installId = install, approvalId = approvalId, origin = IntentOrigin.PHONE_AND_NAS,
                    nasPath = item.nasPath, sha256 = item.sha256, size = item.size, scope = approvalScope, afterNas = item.afterNas,
                    name = item.name, capturedAt = item.capturedAt, state = IntentState.ARMED, pinSize = item.pin?.size,
                    pinModifiedAt = item.pin?.modifiedAt, createdAt = now, updatedAt = now,
                    originalApproved = item.originalApproved,
                )
                item.members.distinctBy { it.key }.mapTo(members) {
                    NasDeleteMemberEntity(id, it.key, it.requestId, it.uri, it.before.size, it.before.modifiedAt)
                }
                armed[item.nasPath] = id
            }
            dao.insertIntents(intents)
            dao.insertMembers(members)
            ArmResult(armed, skipped)
        }
    }

    /**
     * Android answered trash request [requestId]: [ok] only for RESULT_OK; [states] (by URI) is what MediaStore reports
     * now. Each member of an ARMED request in it is proven only in the trash with the content it had when asked. A
     * request waits when all its members are proven, and is cancelled (NAS kept) when Android declined or one member is
     * not proven. Applies once: a repeated or late answer finds nothing ARMED. [record] runs in the same transaction.
     */
    suspend fun onTrashResult(
        requestId: String,
        ok: Boolean,
        states: Map<String, PhoneItemState>,
        record: suspend (List<String>) -> Unit = recordTrashed,
    ): TrashOutcome {
        val install = install()
        val now = clock()
        val outcome = db.withTransaction {
            val members = dao.armedMembers(install, requestId)
            val touched = members.map { it.intentId }.distinct()
            val failed = HashSet<String>()
            val proven = ArrayList<String>()
            for (m in members) {
                val state = states[m.uri]
                if (ok && state != null && state.trashed && state.size == m.phoneSize && state.modifiedAt == m.phoneModifiedAt) {
                    dao.prove(m.intentId, m.phoneKey, now)
                    proven += m.phoneKey
                } else {
                    failed += m.intentId
                }
            }
            record(proven)
            val waiting = ArrayList<String>()
            val cancelled = ArrayList<String>()
            val armed = ArrayList<String>()
            for (id in touched) {
                when {
                    id in failed -> {
                        val note = if (ok) IntentNote.PHONE_NOT_TRASHED else IntentNote.DECLINED
                        if (dao.move(id, install, IntentState.ARMED, IntentState.CANCELLED, note, now) == 1) cancelled += id
                    }
                    dao.members(id).all { it.provenAt != null } -> {
                        if (dao.move(id, install, IntentState.ARMED, IntentState.WAITING, null, now) == 1) waiting += id
                    }
                    else -> armed += id
                }
            }
            TrashOutcome(waiting, cancelled, armed)
        }
        if (outcome.waiting.isNotEmpty()) kickWorker()
        return outcome
    }

    override suspend fun confirmStaleArm(id: String): Boolean {
        val install = install()
        if (dao.get(id, install)?.state != IntentState.ARMED) return false
        val members = dao.members(id)
        val states = phoneStates(members.map { it.uri })
        val proven = members.isNotEmpty() && members.all { m ->
            states[m.uri]?.let { it.trashed && it.size == m.phoneSize && it.modifiedAt == m.phoneModifiedAt } == true
        }
        val now = clock()
        val waiting = db.withTransaction {
            if (proven) {
                members.forEach { dao.prove(id, it.phoneKey, now) }
                val moved = dao.move(id, install, IntentState.ARMED, IntentState.WAITING, null, now) == 1
                if (moved) recordTrashed(members.map { it.phoneKey })
                moved
            } else {
                dao.move(id, install, IntentState.ARMED, IntentState.CANCELLED, IntentNote.PHONE_NOT_TRASHED, now)
                false
            }
        }
        if (waiting) kickWorker()
        return waiting
    }

    override suspend fun enqueueNasOnly(items: List<NasOnlyItem>): EnqueueResult = enqueueNasOnly(items, kick = true)

    internal suspend fun enqueueNasOnlyWithoutKick(items: List<NasOnlyItem>): EnqueueResult = enqueueNasOnly(items, kick = false)

    private suspend fun enqueueNasOnly(items: List<NasOnlyItem>, kick: Boolean): EnqueueResult {
        // Nothing to queue is never reported as queued.
        if (items.isEmpty()) return EnqueueResult.Refused(emptyMap())
        val install = install()
        val scope = scope()
        val restore = withContext(Dispatchers.IO) { restoring() }
        val approval = UUID.randomUUID().toString()
        val now = clock()
        val duplicates = items.groupBy { it.nasPath }.filterValues { it.size > 1 }.keys
        val result: EnqueueResult = db.withTransaction {
            val refused = LinkedHashMap<String, IntentNote>()
            val intents = ArrayList<NasDeleteIntentEntity>()
            val members = ArrayList<NasDeleteMemberEntity>()
            for (item in items) {
                val rows = db.files().byRemotePath(item.nasPath)
                val note = when {
                    item.nasPath in duplicates -> IntentNote.ALREADY_QUEUED
                    db.nasOriginals().blocks(item.nasPath, false) && !item.originalApproved -> IntentNote.NEEDS_USER
                    else -> nasOnlyProblem(install, scope, item, rows, restore)
                }
                if (note != null) {
                    item.keys.ifEmpty { setOf("nas:${item.nasPath}") }.forEach { refused[it] = note }
                    continue
                }
                val id = UUID.randomUUID().toString()
                intents += NasDeleteIntentEntity(
                    id = id, installId = install, approvalId = approval, origin = IntentOrigin.NAS_ONLY, nasPath = item.nasPath,
                    sha256 = item.sha256, size = item.size, scope = item.scope, afterNas = AfterNasDelete.BACK_UP_AGAIN, name = item.name,
                    capturedAt = item.capturedAt, state = IntentState.WAITING, pinSize = item.pin.size,
                    pinModifiedAt = item.pin.modifiedAt, createdAt = now, updatedAt = now,
                    originalApproved = item.originalApproved,
                )
                rows.mapTo(members) { NasDeleteMemberEntity(id, it.key, approval, it.uri, it.size, it.modifiedAt, provenAt = now) }
            }
            if (refused.isNotEmpty()) {
                EnqueueResult.Refused(refused)
            } else {
                dao.insertIntents(intents)
                dao.insertMembers(members)
                EnqueueResult.Queued(intents.map { it.id })
            }
        }
        if (kick && result is EnqueueResult.Queued) kickWorker()
        return result
    }

    /** Every row using the NAS file must be one the user chose, still gone from the phone with the bound content. */
    private suspend fun nasOnlyProblem(
        install: String,
        current: String,
        item: NasOnlyItem,
        rows: List<BackupFileEntity>,
        restore: Set<String>,
    ): IntentNote? = when {
        item.scope != current -> IntentNote.SCOPE_CHANGED
        item.keys.isEmpty() -> IntentNote.REF_CHANGED
        dao.activeOn(install, item.nasPath) -> IntentNote.ALREADY_QUEUED
        db.locks().isLocked(LockScope.NAS, item.nasPath) -> IntentNote.LOCKED
        rows.any { it.key !in item.keys } -> IntentNote.SHARED
        rows.size != item.keys.size -> IntentNote.REF_CHANGED
        rows.any { it.status != BackupStatus.PHONE_GONE || it.sha256 != item.sha256 || it.size != item.size } -> IntentNote.REF_CHANGED
        db.contentIndex().shasAt(item.nasPath).any { it != item.sha256 } -> IntentNote.SHARED
        item.nasPath in restore -> IntentNote.RESTORE_QUEUED
        else -> null
    }

    override suspend fun cancel(id: String, reason: CancelReason): CancelResult {
        val install = install()
        if (dao.cancel(id, install, reason.note, clock()) == 1) return CancelResult.Cancelled
        val row = dao.get(id, install) ?: return CancelResult.NotFound
        return if (row.sentAt != null) CancelResult.TooLate else CancelResult.NotFound
    }

    override suspend fun closeReview(id: String, decision: ReviewDecision): CloseResult {
        val install = install()
        val now = clock()
        return when (decision) {
            ReviewDecision.KEEP_NAS -> if (dao.keep(id, install, now) == 1) CloseResult.CLOSED else CloseResult.NOT_CLOSED
            // One transaction: a phone delete sees the open request or the rows without their proof, never neither.
            ReviewDecision.ACKNOWLEDGE -> db.withTransaction {
                val row = dao.get(id, install)
                when {
                    row == null || row.state != IntentState.NEEDS_REVIEW || row.sentAt == null -> CloseResult.NOT_CLOSED
                    dao.close(id, install, sentBefore = now - CLOSE_AFTER_MS, at = now) != 1 -> CloseResult.TOO_EARLY
                    else -> {
                        db.files().nasCopyUnknown(row.nasPath)
                        CloseResult.CLOSED
                    }
                }
            }
        }
    }

    /**
     * Prepares the record of a NAS file that is deleted at once; nothing is written yet. [ref] is a backup record that uses
     * the file, if any. Throws [IOException] when the installation id cannot be used: then nothing may be sent.
     */
    suspend fun directDelete(path: String, after: AfterNasDelete, ref: BackupFileEntity?): DirectNasDelete {
        val install = install()
        val id = UUID.randomUUID().toString()
        val now = clock()
        val scope = try {
            scope()
        } catch (_: IllegalArgumentException) {
            // Only shows which NAS it was; this request is never run again.
            ""
        }
        return DirectNasDelete(
            NasDeleteIntentEntity(
                id = id, installId = install, approvalId = id, origin = IntentOrigin.NAS_ONLY, nasPath = path,
                sha256 = ref?.sha256.orEmpty(), size = ref?.size ?: 0, scope = scope, afterNas = after,
                name = path.substringAfterLast('/'), capturedAt = ref?.capturedAt ?: now, state = IntentState.SENT,
                owner = identity.owner(id), createdAt = now, updatedAt = now,
            ),
        )
    }

    /**
     * The only way to the one remove of [delete]: returns after SENT is committed durably. Blocking, like [markSent]. Throws
     * when it was not, or when another request on the NAS file is open ([NasDeleteOpen]); then nothing may be sent.
     */
    fun markDirectSent(delete: DirectNasDelete) = db.runDurableTransaction(prepareDurable) {
        val now = clock()
        val row = delete.row
        if (dao.othersActiveOn(row.installId, row.nasPath, row.id)) throw NasDeleteOpen()
        dao.insertNow(row.copy(sentAt = now, createdAt = now, updatedAt = now))
    }

    /** The NAS removed the file: DONE together with [forget]; see [completeAcked]. */
    suspend fun directAcked(delete: DirectNasDelete, forget: suspend () -> Unit): AckOutcome =
        completeAcked(delete.row.id, delete.row.owner!!) { forget(); true }

    /** The NAS refused the remove, so the file is kept and nothing is open. */
    suspend fun directRefused(delete: DirectNasDelete): Boolean =
        dao.afterSent(delete.row.id, install(), delete.row.owner!!, IntentState.KEPT, null, clock()) == 1

    /** The result of the remove is not known: it stays open until the user closes it. */
    suspend fun directUnknown(delete: DirectNasDelete): Boolean = sentFailed(delete.row.id, delete.row.owner!!)

    /**
     * After a process died: its claims never sent anything (SENT is committed durably before a remove), so they wait
     * again; a SENT it left may have gone out and needs review. ARMED requests are never touched. True when work waits.
     */
    suspend fun recover(): Boolean {
        val install = install()
        val now = clock()
        db.withTransaction {
            dao.releaseForeignClaims(install, identity.ownerPattern, now)
            dao.reviewForeignSent(install, identity.ownerPattern, now)
        }
        return dao.runnable(install).isNotEmpty()
    }

    suspend fun runnable(): List<NasDeleteIntentEntity> = dao.runnable(install())

    suspend fun members(id: String): List<NasDeleteMemberEntity> = dao.members(id)

    suspend fun claim(id: String, owner: String): Boolean = dao.claim(id, install(), owner, clock()) == 1

    /** Ends [owner]'s claim before anything was sent; never changes a SENT request. */
    suspend fun release(id: String, owner: String, to: IntentState, note: IntentNote?): Boolean {
        require(to in RELEASE_TARGETS) { "Cannot release to $to" }
        return dao.release(id, install(), owner, to, note, clock()) == 1
    }

    /**
     * The only way to the one remove. Blocking: call it on a background thread, never inside a transaction or a
     * coroutine transaction (it refuses). In one durable transaction it checks again that [owner] still holds the claim
     * and that the NAS file's references are exactly the request's proven members with the bound content (no other
     * record, request, content, lock or restore on it), then writes SENT. [SendPermit.Sent] returns after the commit.
     */
    fun markSent(id: String, owner: String): SendPermit = try {
        db.runDurableTransaction(prepareDurable) { sendIfUnchanged(id, checkedInstallId(), owner) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "SENT was not committed durably; nothing is sent", e)
        SendPermit.NotDurable(e)
    }

    private fun sendIfUnchanged(id: String, install: String, owner: String): SendPermit {
        val intent = dao.getNow(id, install)
        if (intent == null || intent.state != IntentState.CLAIMED || intent.owner != owner || intent.sentAt != null) return SendPermit.Lost
        val problem = refProblem(intent, install)
        if (problem != null) {
            val to = if (problem == IntentNote.LOCKED || problem == IntentNote.RESTORE_QUEUED) IntentState.BLOCKED else IntentState.NEEDS_REVIEW
            return if (dao.releaseNow(id, install, owner, to, problem, clock()) == 1) SendPermit.Refused(to, problem) else SendPermit.Lost
        }
        return if (dao.sentNow(id, install, owner, clock()) == 1) SendPermit.Sent else SendPermit.Lost
    }

    private fun refProblem(intent: NasDeleteIntentEntity, install: String): IntentNote? {
        val members = dao.membersNow(intent.id)
        if (members.isEmpty() || members.any { it.provenAt == null }) return IntentNote.REF_CHANGED
        val keys = members.mapTo(HashSet()) { it.phoneKey }
        val refs = dao.refsAt(intent.nasPath)
        return when {
            db.nasOriginals().blocks(intent.nasPath, false) && !intent.originalApproved -> IntentNote.NEEDS_USER
            refs.any { it.key !in keys } -> IntentNote.SHARED
            refs.size != keys.size -> IntentNote.REF_CHANGED
            refs.any { it.status != BackupStatus.PHONE_GONE || it.sha256 != intent.sha256 || it.size != intent.size } -> IntentNote.REF_CHANGED
            dao.indexShasAt(intent.nasPath).any { it != intent.sha256 } -> IntentNote.SHARED
            dao.othersActiveOn(install, intent.nasPath, intent.id) -> IntentNote.ALREADY_QUEUED
            dao.nasLocked(intent.nasPath) -> IntentNote.LOCKED
            intent.nasPath in restoring() -> IntentNote.RESTORE_QUEUED
            else -> null
        }
    }

    /** The remove failed or its answer is unknown: never sent again, the user decides. */
    suspend fun sentFailed(id: String, owner: String): Boolean =
        dao.afterSent(id, install(), owner, IntentState.NEEDS_REVIEW, IntentNote.SENT_UNKNOWN, clock()) == 1

    /** Cancels the ARMED requests [ids] (their NAS files are kept); returns those it cancelled. */
    suspend fun cancelArmed(ids: Collection<String>, note: IntentNote): List<String> {
        if (ids.isEmpty()) return emptyList()
        val install = install()
        val now = clock()
        return db.withTransaction { ids.distinct().filter { dao.move(it, install, IntentState.ARMED, IntentState.CANCELLED, note, now) == 1 } }
    }

    /** Whether a request on [path] did not end yet, so its NAS file may still be deleted. */
    suspend fun openOn(path: String): Boolean = dao.activeOn(install(), path)

    /** The phone URIs an ARMED request of trash request [requestId] waits for; empty when none waits for it. */
    suspend fun armedUris(requestId: String): List<String> = dao.armedMembers(install(), requestId).map { it.uri }.distinct()

    /** Whether [owner] still holds the claim on [id]; a cancel or a restore may take it before SENT. */
    suspend fun stillClaimed(id: String, owner: String): Boolean =
        dao.get(id, install())?.let { it.state == IntentState.CLAIMED && it.owner == owner && it.sentAt == null } == true

    /** Why the NAS file of [id] must not be deleted now, checked like [markSent] does; null when nothing is in the way. */
    suspend fun refCheck(id: String): IntentNote? = withContext(Dispatchers.IO) {
        val install = checkedInstallId()
        val intent = dao.getNow(id, install) ?: return@withContext IntentNote.REF_CHANGED
        refProblem(intent, install)
    }

    /**
     * A restore of [paths] is about to start: every request on them that did not send its remove yet is paused (BLOCKED,
     * RESTORE_QUEUED), also one a worker holds; that worker loses its claim and sends nothing. Returns the paused
     * request ids with their NAS path. A SENT request cannot be stopped.
     */
    suspend fun pauseForRestore(paths: Collection<String>): Map<String, String> {
        if (paths.isEmpty()) return emptyMap()
        val install = install()
        val now = clock()
        return db.withTransaction {
            val paused = LinkedHashMap<String, String>()
            paths.distinct().chunked(MAX_PATHS).forEach { chunk ->
                dao.pausable(install, chunk).forEach { if (dao.pause(it.id, install, now) == 1) paused[it.id] = it.nasPath }
            }
            paused
        }
    }

    /** The restore that paused [ids] ended without a restored phone file: they wait for the NAS again. */
    suspend fun unpause(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val install = install()
        val now = clock()
        val moved = db.withTransaction { ids.distinct().count { dao.unpause(it, install, now) == 1 } }
        if (moved > 0) kickWorker()
    }

    /**
     * The NAS file at [path] was restored to the phone, or is confirmed on it: the user wants it, so each request on it
     * that never sent a remove is cancelled (PHONE_RESTORED). Returns the cancelled ids.
     */
    suspend fun onRestored(path: String): List<String> {
        val install = install()
        val now = clock()
        return db.withTransaction { dao.openOn(install, path).filter { dao.cancel(it, install, IntentNote.PHONE_RESTORED, now) == 1 } }
    }

    /**
     * The NAS acknowledged the remove: DONE and [forget] (the NAS copy's rows, index and lock) in one transaction; [forget]
     * returns false when the references are no longer the bound ones, and then nothing of it is kept.
     */
    suspend fun completeAcked(id: String, owner: String, forget: suspend () -> Boolean): AckOutcome {
        val install = install()
        return try {
            db.withTransaction {
                if (dao.afterSent(id, install, owner, IntentState.DONE, null, clock()) != 1) throw Unrecorded("The request is no longer this owner's SENT")
                if (!forget()) throw Unrecorded("The NAS copy's references changed")
            }
            AckOutcome.Done
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "The NAS acknowledged the remove, but it was not recorded", e)
            try {
                if (dao.afterSent(id, install, owner, IntentState.NEEDS_REVIEW, IntentNote.ACK_UNRECORDED, clock()) == 1) {
                    AckOutcome.Unrecorded(e)
                } else {
                    AckOutcome.Unknown(e)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (m: Exception) {
                Log.e(TAG, "The request stays SENT; it cannot be marked for review", m)
                m.addSuppressed(e)
                AckOutcome.Unknown(m)
            }
        }
    }

    private class Unrecorded(message: String) : IllegalStateException(message)

    private fun NasDeleteIntentEntity.toPending(keys: List<String>, now: Long) = PendingNasDelete(
        id = id,
        keys = keys.sorted(),
        nasPath = nasPath,
        name = name,
        capturedAt = capturedAt,
        origin = origin,
        state = state,
        note = if (state == IntentState.ARMED && now - createdAt >= ARM_STALE_MS) IntentNote.ARM_STALE else note,
        wait = if (state == IntentState.ARMED) WaitReason.ARM_PENDING else null,
        sent = sentAt != null,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    companion object {
        internal const val TAG = "NasDeleteQueue"

        private const val MAX_PATHS = 500

        /** An ARMED request older than this has no answer to wait for any more; only the user decides it. */
        const val ARM_STALE_MS = 10 * 60_000L

        /** A sent request can be closed this long after its remove went out: until then the NAS may still finish it. */
        const val CLOSE_AFTER_MS = 60 * 60_000L

        private val RELEASE_TARGETS = setOf(
            IntentState.WAITING, IntentState.BLOCKED, IntentState.NEEDS_REVIEW, IntentState.CANCELLED, IntentState.ABSENT_NO_REMOVE,
        )
    }
}
