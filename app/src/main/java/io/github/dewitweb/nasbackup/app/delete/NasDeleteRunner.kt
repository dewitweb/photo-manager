// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import android.util.Log
import io.github.dewitweb.nasbackup.app.data.IntentNote
import io.github.dewitweb.nasbackup.app.data.IntentOrigin
import io.github.dewitweb.nasbackup.app.data.IntentState
import io.github.dewitweb.nasbackup.app.data.NasDeleteIntentEntity
import io.github.dewitweb.nasbackup.app.settings.BackupTargetState
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.mayBeShared
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.media.NasDeleter
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** What one run did: [ended] requests left the queue (any end); [wait] why open requests wait for a retry, null when none does. */
data class NasDeleteRun(val ended: Int, val wait: WaitReason?)

/**
 * Runs the queued NAS deletes of this installation, one at a time. Each one is claimed only with the operation gate open
 * and the backup, scan and NAS locks free (in that order, none waited for), and keeps them until it ended. On its own
 * NAS connection it checks the NAS, the base folder, the file's size and time and then its whole content (SHA-256),
 * bounded in time and stopped at once when a cancel or a restore takes the claim. Then everything is checked again, SENT
 * is committed durably ([NasDeleteQueue.markSent]) and the one remove goes out on the same connection, never again. Only
 * the NAS's acknowledgement completes the request, with the forget of its NAS copy in the same transaction.
 *
 * Every blocking NAS call (connect, stat, read, remove, close) runs on its own job with a deadline ([opMs]); at the
 * deadline the connection is closed without waiting and the call is left behind, so the gate and the locks are given
 * back within that bound. A remove without an answer in time needs review (SENT_UNKNOWN) and is never sent again.
 */
class NasDeleteRunner(
    private val queue: NasDeleteQueue,
    private val identity: InstallIdentity,
    private val settings: suspend () -> NasSettings,
    /** A new connection that this run alone uses; never one shared with other work, never retried. */
    private val connect: suspend (NasSettings) -> RemoteFs,
    /** Forgets the NAS copy the NAS acknowledged ([DeleteExecutor.forgetSent]); false when its rows changed. */
    private val forget: suspend (path: String, after: AfterNasDelete, keys: Set<String>, sha256: String) -> Boolean,
    private val gate: () -> AutoCloseable?,
    private val runLock: Mutex?,
    private val mediaScanLock: Mutex,
    private val nasLock: Mutex,
    private val phoneStates: suspend (List<String>) -> Map<String, PhoneItemState>,
    private val remove: (RemoteFs, String) -> Boolean = { remote, path ->
        NasDeleter().deleteSoleCopy(remote, path) { e -> Log.w(TAG, "NAS thumbnails not deleted: ${e.javaClass.simpleName}") }
    },
    /** Gets the NAS path of a file the NAS acknowledged removing. Never suspends; it does not change the run. */
    private val nasRemoved: (path: String) -> Unit = {},
    /** Monotonic milliseconds. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val pollMs: Long = POLL_MS,
    /** The hash stops when no byte came for this long. */
    private val stallMs: Long = STALL_MS,
    /** The hash of a file of this size stops after this long. */
    private val hashLimitMs: (size: Long) -> Long = { size -> HASH_BASE_MS + size / HASH_MIN_BYTES_PER_MS },
    /** The longest time one NAS call (connect, stat, remove, close) may take. */
    private val opMs: Long = OP_MS,
    /** Where the blocking NAS calls run; not waited for after a stop, so a call that ignores the closed connection cannot hold the run. */
    private val readScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private sealed interface Step {
        /** The request ended or now needs the user; nothing to retry. */
        data object Ended : Step

        /** Another worker or the user took it first. */
        data object Skipped : Step

        data class Wait(val reason: WaitReason, val stopRun: Boolean) : Step
    }

    /** [progress] gets the name of the file being checked and the bytes read of its size. */
    suspend fun run(progress: (name: String, read: Long, size: Long) -> Unit = { _, _, _ -> }): NasDeleteRun {
        var ended = 0
        var wait: WaitReason? = null
        for (intent in queue.runnable()) {
            when (val step = runOne(intent, progress)) {
                Step.Ended -> ended++
                Step.Skipped -> Unit
                is Step.Wait -> {
                    wait = step.reason
                    if (step.stopRun) break
                }
            }
        }
        return NasDeleteRun(ended, wait)
    }

    private suspend fun runOne(intent: NasDeleteIntentEntity, progress: (String, Long, Long) -> Unit): Step {
        val ticket = gate() ?: return Step.Wait(WaitReason.UPDATE_PENDING, stopRun = true)
        return ticket.use {
            val run = runLock
            if (run != null && !run.tryLock()) return@use Step.Wait(WaitReason.BUSY, stopRun = true)
            try {
                if (!mediaScanLock.tryLock()) return@use Step.Wait(WaitReason.BUSY, stopRun = true)
                try {
                    if (!nasLock.tryLock()) return@use Step.Wait(WaitReason.BUSY, stopRun = true)
                    try {
                        claimed(intent, progress)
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
    }

    private suspend fun claimed(intent: NasDeleteIntentEntity, progress: (String, Long, Long) -> Unit): Step {
        val id = intent.id
        val owner = identity.owner(UUID.randomUUID().toString())
        if (!queue.claim(id, owner)) return Step.Skipped
        var settled = false
        suspend fun release(to: IntentState, note: IntentNote?, step: Step = Step.Ended): Step {
            settled = true
            return if (queue.release(id, owner, to, note)) step else Step.Skipped
        }
        try {
            val current = settings()
            val scope = try {
                current.deleteScope()
            } catch (e: IllegalArgumentException) {
                null
            }
            when {
                current.targetState == BackupTargetState.NONE || !current.canConnect || scope == null ->
                    return release(IntentState.BLOCKED, IntentNote.NOT_CONFIGURED)
                scope != intent.scope -> return release(IntentState.BLOCKED, IntentNote.SCOPE_CHANGED)
                current.mayBeShared(intent.nasPath) -> return release(IntentState.BLOCKED, IntentNote.IN_SHARED_FOLDER)
            }
            checkRefs(intent)?.let { (to, note) -> return release(to, note) }
            phoneBack(intent)?.let { (to, note) -> return release(to, note) }
            val connecting = readScope.async { connect(current) }
            val remote = try {
                withTimeoutOrNull(opMs) { connecting.await() }
            } catch (e: CancellationException) {
                dropLate(connecting)
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "No NAS connection for a queued delete: ${e.javaClass.simpleName}")
                return when {
                    e.needsUser() -> release(IntentState.BLOCKED, IntentNote.NEEDS_USER)
                    e is IOException -> release(IntentState.WAITING, null, Step.Wait(WaitReason.OFFLINE, stopRun = true))
                    else -> release(IntentState.WAITING, null, Step.Wait(WaitReason.BACKOFF, stopRun = true))
                }
            }
            if (remote == null) {
                Log.w(TAG, "The NAS did not answer the connect in time")
                dropLate(connecting)
                return release(IntentState.WAITING, null, Step.Wait(WaitReason.OFFLINE, stopRun = true))
            }
            try {
                return onNas(intent, owner, remote, current, progress, { to, note, step -> release(to, note, step) }) { settled = true }
            } finally {
                withContext(NonCancellable) { closeBounded(remote) }
            }
        } finally {
            // Never after SENT: release only ends a claim that sent nothing.
            if (!settled) {
                withContext(NonCancellable) {
                    try {
                        queue.release(id, owner, IntentState.WAITING, null)
                    } catch (e: Exception) {
                        Log.w(TAG, "A claim was not given back; it waits again after a restart", e)
                    }
                }
            }
        }
    }

    private suspend fun onNas(
        intent: NasDeleteIntentEntity,
        owner: String,
        remote: RemoteFs,
        current: NasSettings,
        progress: (String, Long, Long) -> Unit,
        release: suspend (IntentState, IntentNote?, Step) -> Step,
        sending: () -> Unit,
    ): Step {
        val id = intent.id
        val path = intent.nasPath
        val offline = Step.Wait(WaitReason.OFFLINE, stopRun = true)
        val beforeOriginalChain = if (queue.isOriginal(path)) {
            if (!intent.originalApproved) return release(IntentState.NEEDS_REVIEW, IntentNote.NEEDS_USER, Step.Ended)
            originalChain(remote, current, path) ?: return release(IntentState.NEEDS_REVIEW, IntentNote.NAS_CHANGED, Step.Ended)
        } else null
        val first = try {
            // A share that is not mounted shows no files: that is never taken as a deleted file.
            if (!nasBaseFolderThere(current, path) { stat(remote, it) }) {
                return release(IntentState.WAITING, null, offline)
            }
            stat(remote, path)
        } catch (e: IOException) {
            return release(IntentState.WAITING, null, offline)
        } ?: return release(IntentState.ABSENT_NO_REMOVE, IntentNote.ABSENT_NO_REMOVE, Step.Ended)
        if (changed(intent, first)) return release(IntentState.NEEDS_REVIEW, IntentNote.NAS_CHANGED, Step.Ended)
        when (val hash = hash(remote, intent, owner, progress)) {
            Hash.Lost -> return Step.Skipped
            Hash.TimedOut -> return release(IntentState.WAITING, null, Step.Wait(WaitReason.BACKOFF, stopRun = false))
            is Hash.Failed -> return release(IntentState.WAITING, null, offline)
            is Hash.Done -> if (hash.hex != intent.sha256) return release(IntentState.NEEDS_REVIEW, IntentNote.HASH_CHANGED, Step.Ended)
        }
        val again = try {
            stat(remote, path)
        } catch (e: IOException) {
            return release(IntentState.WAITING, null, offline)
        }
        if (again == null || again != first) return release(IntentState.NEEDS_REVIEW, IntentNote.NAS_CHANGED, Step.Ended)
        if (beforeOriginalChain != null && originalChain(remote, current, path) != beforeOriginalChain) {
            return release(IntentState.NEEDS_REVIEW, IntentNote.NAS_CHANGED, Step.Ended)
        }
        val scope = try {
            settings().deleteScope()
        } catch (e: IllegalArgumentException) {
            null
        }
        if (scope != intent.scope) return release(IntentState.BLOCKED, IntentNote.SCOPE_CHANGED, Step.Ended)
        phoneBack(intent)?.let { (to, note) -> return release(to, note, Step.Ended) }
        val keys = queue.members(id).mapTo(HashSet()) { it.phoneKey }
        // Read again: the shared folder is no part of the scope and may have changed during the checks.
        if (settings().mayBeShared(path)) return release(IntentState.BLOCKED, IntentNote.IN_SHARED_FOLDER, Step.Ended)
        currentCoroutineContext().ensureActive()
        // From here on nothing stops it: SENT is durable before the one remove goes out, which ends within [opMs].
        return withContext(NonCancellable + Dispatchers.IO) {
            when (val permit = queue.markSent(id, owner)) {
                SendPermit.Sent -> Unit
                SendPermit.Lost -> return@withContext Step.Skipped
                is SendPermit.Refused -> {
                    sending()
                    return@withContext Step.Ended
                }
                is SendPermit.NotDurable -> return@withContext release(IntentState.BLOCKED, IntentNote.NOT_DURABLE, Step.Wait(WaitReason.BACKOFF, stopRun = true))
            }
            sending()
            val acked = when (val op = bounded(remote) { remove(it, path) }) {
                is Op.Ok -> op.value
                is Op.Failed -> {
                    Log.w(TAG, "The NAS did not confirm a queued delete: ${op.cause.javaClass.simpleName}")
                    false
                }
                Op.TimedOut -> {
                    Log.w(TAG, "The NAS did not answer a queued delete in time")
                    false
                }
            }
            if (!acked) {
                if (!queue.sentFailed(id, owner)) Log.e(TAG, "A sent delete without an answer could not be marked for review")
                return@withContext Step.Ended
            }
            when (val outcome = queue.completeAcked(id, owner) { forget(path, intent.afterNas, keys, intent.sha256) }) {
                AckOutcome.Done -> Unit
                is AckOutcome.Unrecorded -> Log.w(TAG, "A NAS delete is done but not recorded; it needs review", outcome.cause)
                is AckOutcome.Unknown -> Log.e(TAG, "A NAS delete is done; its record stays SENT", outcome.cause)
            }
            try {
                nasRemoved(path)
            } catch (e: Exception) {
                Log.w(TAG, "A removed NAS file was not reported", e)
            }
            Step.Ended
        }
    }

    /** The checks [NasDeleteQueue.markSent] does again, so a request that cannot run does not hash. */
    private suspend fun checkRefs(intent: NasDeleteIntentEntity): Pair<IntentState, IntentNote>? {
        val note = queue.refCheck(intent.id) ?: return null
        val to = if (note == IntentNote.LOCKED || note == IntentNote.RESTORE_QUEUED) IntentState.BLOCKED else IntentState.NEEDS_REVIEW
        return to to note
    }

    /**
     * Every phone item of a BOTH delete that Android still knows must have its size and date as when it was trashed.
     * Other content at its URI proves nothing about the original: the NAS file is kept for the user to review
     * (REF_CHANGED in the trash, PHONE_NOT_TRASHED out of it). A matching item out of Android's trash means the user
     * took it back: the delete is cancelled (PHONE_RESTORED). Null when all matching items stay in the trash or are gone.
     */
    private suspend fun phoneBack(intent: NasDeleteIntentEntity): Pair<IntentState, IntentNote>? {
        if (intent.origin != IntentOrigin.PHONE_AND_NAS) return null
        val members = queue.members(intent.id).filter { it.uri.isNotEmpty() }
        if (members.isEmpty()) return null
        val states = phoneStates(members.map { it.uri })
        val present = members.mapNotNull { member -> states[member.uri]?.let { member to it } }
        val other = present.filter { (member, state) -> state.size != member.phoneSize || state.modifiedAt != member.phoneModifiedAt }
        return when {
            other.any { (_, state) -> !state.trashed } -> IntentState.NEEDS_REVIEW to IntentNote.PHONE_NOT_TRASHED
            other.isNotEmpty() -> IntentState.NEEDS_REVIEW to IntentNote.REF_CHANGED
            present.any { (_, state) -> !state.trashed } -> IntentState.CANCELLED to IntentNote.PHONE_RESTORED
            else -> null
        }
    }

    private fun changed(intent: NasDeleteIntentEntity, entry: RemoteEntry): Boolean =
        entry.isDirectory || entry.size != intent.size ||
            (intent.pinSize != null && entry.size != intent.pinSize) ||
            (intent.pinModifiedAt != null && entry.modifiedAt?.toEpochMilli() != intent.pinModifiedAt)

    private sealed interface Hash {
        data class Done(val hex: String) : Hash

        data object Lost : Hash

        data object TimedOut : Hash

        data class Failed(val cause: Exception) : Hash
    }

    /**
     * Reads the whole NAS file. Stops when the claim is gone (a cancel or a restore), after [hashLimitMs] or when no byte
     * came for [stallMs], and when this run is cancelled: then the connection is closed, which ends a blocking read.
     */
    private suspend fun hash(remote: RemoteFs, intent: NasDeleteIntentEntity, owner: String, progress: (String, Long, Long) -> Unit): Hash {
        val read = AtomicLong(0)
        val job = readScope.async {
            try {
                runInterruptible { remote.openRead(intent.nasPath).use { input -> Sha256.of(input) { read.set(it) } } }.let { Hash.Done(it.hex) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Hash.Failed(e)
            }
        }
        val start = clock()
        val limit = hashLimitMs(intent.size)
        var seen = 0L
        var seenAt = start
        var finished = false
        try {
            while (true) {
                withTimeoutOrNull(pollMs) { job.await() }?.let {
                    finished = true
                    return it
                }
                if (!queue.stillClaimed(intent.id, owner)) return Hash.Lost
                val now = clock()
                val bytes = read.get()
                progress(intent.name, bytes, intent.size)
                if (bytes != seen) {
                    seen = bytes
                    seenAt = now
                }
                if (now - start > limit || now - seenAt > stallMs) {
                    Log.w(TAG, "The NAS file is read too slowly; the delete waits")
                    return Hash.TimedOut
                }
            }
        } finally {
            if (!finished) {
                abandon(remote)
                job.cancel()
            }
        }
    }

    private sealed interface Op<out T> {
        data class Ok<T>(val value: T) : Op<T>

        data class Failed(val cause: Exception) : Op<Nothing>

        data object TimedOut : Op<Nothing>
    }

    private suspend fun originalChain(
        remote: RemoteFs, settings: NasSettings, path: String,
    ): List<io.github.dewitweb.nasbackup.core.remote.RemoteNode>? {
        val guard = io.github.dewitweb.nasbackup.core.backup.ProtectedRemoteFs
        val root = try { io.github.dewitweb.nasbackup.core.backup.RemotePaths.normalizeBaseDir(settings.photoBaseDir) }
        catch (_: IllegalArgumentException) { return null }
        if (!guard.plainAbsolutePath(path) || path == root || !guard.atOrUnder(path, root)) return null
        val result = bounded(remote) { fs ->
            val parts = path.removePrefix("/").split('/')
            var current = ""
            parts.mapIndexed { i, part ->
                current += "/$part"
                val node = fs.lstat(current) ?: throw IOException("Path missing")
                val expected = if (i == parts.lastIndex) io.github.dewitweb.nasbackup.core.remote.RemoteNodeType.FILE
                    else io.github.dewitweb.nasbackup.core.remote.RemoteNodeType.DIRECTORY
                if (node.type != expected || node.modifiedAt == null) throw IOException("Path is not a verified file")
                node
            }
        }
        return when (result) {
            is Op.Ok -> result.value
            is Op.Failed, Op.TimedOut -> null
        }
    }

    /**
     * Runs one blocking NAS call on its own job, at most [opMs]. At the deadline, or when this run is cancelled, the
     * connection is closed without waiting (that ends a blocking call) and the call is left behind.
     */
    private suspend fun <T> bounded(remote: RemoteFs, call: (RemoteFs) -> T): Op<T> {
        val job = readScope.async<Op<T>> {
            try {
                Op.Ok(runInterruptible { call(remote) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Op.Failed(e)
            }
        }
        var done = false
        try {
            val result = withTimeoutOrNull(opMs) { job.await() }
            if (result != null) done = true
            return result ?: Op.TimedOut
        } finally {
            if (!done) {
                abandon(remote)
                job.cancel()
            }
        }
    }

    /** A stat within [opMs]; a call that took longer counts as a lost connection. */
    private suspend fun stat(remote: RemoteFs, path: String): RemoteEntry? = when (val op = bounded(remote) { it.stat(path) }) {
        is Op.Ok -> op.value
        is Op.Failed -> throw op.cause
        Op.TimedOut -> throw IOException("The NAS did not answer in time")
    }

    /** Closes [remote] on its own job, not waited for. */
    private fun abandon(remote: RemoteFs) {
        readScope.launch { closeQuietly(remote) }
    }

    /** Closes [remote], waiting at most [opMs] for it. */
    private suspend fun closeBounded(remote: RemoteFs) {
        val closing = readScope.launch { closeQuietly(remote) }
        if (withTimeoutOrNull(opMs) { closing.join() } == null) Log.w(TAG, "NAS connection not closed in time")
    }

    /** A connect that ended after its deadline: its connection is closed when it comes. */
    private fun dropLate(connecting: Deferred<RemoteFs>) {
        readScope.launch {
            val late = try {
                connecting.await()
            } catch (e: Exception) {
                null
            }
            late?.let { closeQuietly(it) }
        }
    }

    private fun closeQuietly(remote: RemoteFs) {
        try {
            remote.close()
        } catch (e: Exception) {
            Log.w(TAG, "NAS connection not closed: ${e.javaClass.simpleName}")
        }
    }

    private fun Exception.needsUser() = this is AuthenticationFailedException || this is UnknownHostKeyException || this is HostKeyMismatchException

    companion object {
        const val TAG = "NasDeleteRunner"
        const val POLL_MS = 500L
        const val OP_MS = 60_000L
        const val STALL_MS = 60_000L
        const val HASH_BASE_MS = 120_000L

        /** 1 MiB/s: slower than this, the hash of a large video stops and is tried later. */
        const val HASH_MIN_BYTES_PER_MS = 1_048L
    }
}
