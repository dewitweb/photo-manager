// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import android.database.SQLException
import android.util.Log
import io.github.dewitweb.nasbackup.app.data.BackupFileDao
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.SharedCopyDao
import io.github.dewitweb.nasbackup.app.data.SharedCopyEntity
import io.github.dewitweb.nasbackup.app.data.SharedCopyState
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.isInNasRoot
import io.github.dewitweb.nasbackup.core.backup.LocalFileException
import io.github.dewitweb.nasbackup.core.backup.ProtectedOriginalException
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.backup.TargetPlan
import io.github.dewitweb.nasbackup.core.backup.UnexpectedContentException
import io.github.dewitweb.nasbackup.core.backup.UploadEngine
import io.github.dewitweb.nasbackup.core.backup.UploadIndex
import io.github.dewitweb.nasbackup.core.backup.UploadResult
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.remote.SftpConfig
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException
import io.github.dewitweb.nasbackup.core.share.ApprovedShare
import io.github.dewitweb.nasbackup.core.share.ShareTargetStrategy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException
import java.time.Instant
import kotlin.coroutines.cancellation.CancellationException

/** Where the shared copies go now: the NAS by its key, not by an address ([NasSettings.addresses] can all be one NAS), and the folder. */
data class ShareTarget(val host: String, val sharedDir: String)

/** The target of these settings; null when nothing may be shared with them. */
fun NasSettings.shareTarget(): ShareTarget? {
    val host = hostKeyFingerprint
    return if (!canShare() || host.isNullOrBlank()) null else ShareTarget(host, RemotePaths.normalizeBaseDir(sharedDir))
}

/**
 * Whether exactly this content is backed up in the NAS folder set up now, by the same records that prove a backup
 * elsewhere in the app. A copy in an earlier NAS folder or in the shared folder is no proof.
 */
internal suspend fun BackupFileDao.isBackedUp(sha256: String, size: Long, settings: NasSettings): Boolean =
    backedUp(sha256, size).any { it.isInNasRoot(settings) }

/** What one run did; [waiting] copies are still queued, [wait] tells why and [needsUser] what the user must solve. */
data class ShareRun(
    val shared: Int,
    val failed: Int,
    val waiting: Int,
    val wait: ShareWait? = null,
    val firstProblem: ShareProblem? = null,
    val needsUser: Exception? = null,
) {
    val ended: Int get() = shared + failed
}

data class ShareRunProgress(val done: Int, val total: Int, val name: String?, val wait: ShareWait? = null)

/**
 * Copies the approved photos of `shared_copies` to the shared folder, one by one. Only this class takes a row out of PENDING.
 *
 * Lock order: [runLock], then [nasLock]. The run lock is the outermost lock and only this class takes it. The NAS lock is
 * always the last one: while it is held no other lock is taken, so this cannot deadlock with the backup (backup run lock,
 * then NAS lock) or a delete (backup run lock, scan lock, NAS lock). The run lock is held for the whole run and is given back
 * only when the blocking NAS work ended, also after a cancel: that work runs in this coroutine and stops by itself
 * ([StopCheck]). The NAS lock is held per file, so waiting work goes first between two files.
 *
 * A row stays PENDING when the NAS cannot be used. A row without a proven backup becomes FAILED, not waiting: the proof
 * may never come (the user can have deleted the backup), and a retry by the user checks it again.
 */
class ShareRunner(
    private val copies: SharedCopyDao,
    private val files: BackupFileDao,
    private val settings: suspend () -> NasSettings,
    private val riskAccepted: suspend () -> Boolean,
    private val phone: SharePhone,
    /** Makes a new connection that only this run uses. Blocking. */
    private val connect: (List<SftpConfig>) -> RemoteFs,
    private val nasLock: Mutex,
    /** Whether the Wi-Fi rule of the settings allows the NAS now; asked before each file. */
    private val networkAllowed: (NasSettings) -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val runLock: Mutex = PROCESS_LOCK,
) {
    private val engine = UploadEngine(NoIndex)

    suspend fun run(progress: (ShareRunProgress) -> Unit = {}): ShareRun = withContext(io) {
        runLock.withLock {
            val run = Run(progress)
            try {
                run.all()
            } finally {
                run.disconnect()
            }
        }
    }

    private sealed interface Step {
        data object Shared : Step

        data class Failed(val problem: ShareProblem) : Step

        /** Not waiting any more when it was read again. */
        data object Skipped : Step

        /** The connection was lost again and again during this copy; it keeps waiting. */
        data object Lost : Step

        /** Nothing can be copied now; this one and the rest keep waiting. */
        data class Stop(val wait: ShareWait, val cause: Exception? = null) : Step
    }

    private class Connection(val configs: List<SftpConfig>, val fs: RemoteFs)

    private inner class Run(private val progress: (ShareRunProgress) -> Unit) {
        private var connection: Connection? = null

        suspend fun all(): ShareRun {
            // Each copy is tried once per run, so a run always ends.
            val tried = HashSet<String>()
            var shared = 0
            var failed = 0
            var lostInRow = 0
            var lost = false
            var problem: ShareProblem? = null
            var stop: Step.Stop? = null
            while (stop == null) {
                currentCoroutineContext().ensureActive()
                val left = copies.pendingIds().filter { it !in tried }
                val id = left.firstOrNull() ?: break
                tried += id
                val done = shared + failed
                val total = done + left.size
                val step = underNasLock(onWait = { progress(ShareRunProgress(done, total, null, ShareWait.NAS_BUSY)) }) {
                    one(id) { name -> progress(ShareRunProgress(done, total, name)) }
                }
                when (step) {
                    Step.Shared -> shared++
                    is Step.Failed -> {
                        failed++
                        problem = problem ?: step.problem
                    }
                    Step.Skipped -> Unit
                    // One file can be the reason, so the next one is tried; two in a row are taken as a bad connection.
                    Step.Lost -> if (lostInRow == 1) stop = Step.Stop(ShareWait.OFFLINE)
                    is Step.Stop -> stop = step
                }
                lostInRow = if (step == Step.Lost) lostInRow + 1 else 0
                lost = lost || step == Step.Lost
            }
            val waiting = copies.pendingIds().size
            val wait = stop?.wait ?: (if (lost) ShareWait.OFFLINE else ShareWait.LATER).takeIf { waiting > 0 }
            return ShareRun(shared, failed, waiting, wait, problem, stop?.cause)
        }

        private suspend fun <T> underNasLock(onWait: () -> Unit, block: suspend () -> T): T {
            if (!nasLock.tryLock()) {
                // The wait can take a whole backup: no connection is kept open for it.
                disconnect()
                onWait()
                nasLock.lock()
            }
            try {
                return block()
            } finally {
                nasLock.unlock()
            }
        }

        /** Reads the row and the settings again: the wait for the NAS lock may have been long. */
        private suspend fun one(id: String, started: (String) -> Unit): Step {
            val row = copies.get(id)?.takeIf { it.state == SharedCopyState.PENDING } ?: return Step.Skipped
            val current = settings()
            refusal(row, current)?.let { return fail(row, it) }
            if (!files.isBackedUp(row.sha256, row.size, current)) return fail(row, ShareProblem.NOT_BACKED_UP)
            val plan = try {
                row.plan()
            } catch (e: IllegalArgumentException) {
                return fail(row, ShareProblem.REFUSED, e)
            }
            if (!current.canConnect) return Step.Stop(ShareWait.NEEDS_USER)
            if (!networkAllowed(current)) return Step.Stop(ShareWait.NEEDS_WIFI)
            started(row.name)
            var losses = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val fs = try {
                    connected(current)
                } catch (e: IOException) {
                    return Step.Stop(if (e.needsUser()) ShareWait.NEEDS_USER else ShareWait.OFFLINE, e)
                }
                try {
                    return copy(row, plan, fs)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ShareRefused) {
                    return fail(row, e.problem)
                } catch (e: ProtectedOriginalException) {
                    return fail(row, ShareProblem.REFUSED, e)
                } catch (e: RemoteFsException) {
                    if (e is NameTakenException) return fail(row, ShareProblem.NAME_TAKEN, e)
                    if (isAlive(fs)) return fail(row, ShareProblem.NAS_ERROR, e)
                    disconnect()
                    if (++losses > MAX_RECONNECTS) return Step.Lost
                } catch (e: SQLException) {
                    // The result cannot be stored: the row keeps waiting, and a finished copy is found again.
                    throw e
                } catch (e: Exception) {
                    // For example a library bug: this file fails, the rest goes on over a new connection.
                    disconnect()
                    return fail(row, ShareProblem.UNEXPECTED, e)
                }
            }
        }

        private fun connected(current: NasSettings): RemoteFs {
            val configs = current.sftpConfigs()
            connection?.let { if (it.configs == configs) return it.fs }
            disconnect()
            return connect(configs).also { connection = Connection(configs, it) }
        }

        fun disconnect() {
            connection?.let { c ->
                try {
                    c.fs.close()
                } catch (e: Exception) {
                    Log.w(TAG, "NAS connection not closed: ${e.javaClass.simpleName}")
                }
            }
            connection = null
        }
    }

    /** Why [row] may not be copied with the settings [current]; null when it may. */
    private suspend fun refusal(row: SharedCopyEntity, current: NasSettings): ShareProblem? {
        val target = current.shareTarget()
        return when {
            !riskAccepted() -> ShareProblem.RISK_NOT_ACCEPTED
            target == null -> ShareProblem.NOT_SET_UP
            target.host != row.host -> ShareProblem.NAS_CHANGED
            target.sharedDir != row.sharedDir -> ShareProblem.FOLDER_CHANGED
            else -> null
        }
    }

    /**
     * Copies from the phone file of [row], else from another phone file with the same content: the photo may have moved. It is
     * called gone only when the phone showed everything and no file has the approved content.
     */
    private suspend fun copy(row: SharedCopyEntity, plan: TargetPlan, fs: RemoteFs): Step {
        if (fs.stat(row.sharedDir)?.isDirectory != true) return fail(row, ShareProblem.FOLDER_MISSING)
        val tried = HashSet<String>()
        val missing = HashSet<String>()
        var changed = false
        var unreadable: Exception? = null

        suspend fun attempt(file: BackupFileEntity, approved: Boolean): Step? {
            // A record from a database backup has no phone file.
            if (!tried.add(file.key) || !file.uri.startsWith("content://")) return null
            try {
                return done(row, upload(row, plan, fs, file))
            } catch (e: UnexpectedContentException) {
                if (!phone.readsOriginals()) unreadable = e else if (approved) changed = true
            } catch (e: LocalFileException) {
                val causes = generateSequence<Throwable>(e) { it.cause }
                if (causes.any { it is ProtectedOriginalException }) return fail(row, ShareProblem.REFUSED, e)
                if (causes.any { it is FileNotFoundException } && (file.status.isGone || phone.canSee(file))) missing += file.key else unreadable = e
            }
            return null
        }

        row.sourceKey?.let { files.get(it) }?.let { file -> attempt(file, approved = true)?.let { return it } }
        for (file in files.backedUp(row.sha256, row.size)) attempt(file, approved = false)?.let { return it }
        val present = try {
            phone.sameSize(row.name, row.size)
        } catch (e: IOException) {
            unreadable = e
            emptyList()
        } catch (e: SecurityException) {
            unreadable = e
            emptyList()
        }
        for (file in present) {
            // The phone still lists it, so a failed read does not mean that it is gone.
            if (file.key in missing) unreadable = IOException("The phone lists the file but does not open it")
            attempt(file, approved = false)?.let { return it }
        }
        unreadable?.let { return fail(row, ShareProblem.SOURCE_UNREADABLE, it) }
        return sourceGone(row, if (changed) ShareProblem.SOURCE_CHANGED else ShareProblem.SOURCE_MISSING)
    }

    /** Blocking. When the final rename finds its name taken, a new free name is looked for, at most [MAX_NEW_NAMES] times. */
    private suspend fun upload(row: SharedCopyEntity, plan: TargetPlan, fs: RemoteFs, file: BackupFileEntity): UploadResult {
        val job = currentCoroutineContext().job
        var newNames = 0
        while (true) {
            val stop = StopCheck { job.isActive }
            val share = ShareRemoteFs(fs, row.sharedDir, ShareRemoteFs.partName(row.partId), stop) {
                runBlocking { refusal(row, settings()) }
            }
            try {
                return engine.upload(share, stop.watch(phone.open(file)), plan)
            } catch (e: NameTakenException) {
                if (newNames++ >= MAX_NEW_NAMES) throw e
            }
        }
    }

    private suspend fun done(row: SharedCopyEntity, result: UploadResult): Step = stored(Step.Shared) {
        copies.markDone(row.id, result.remotePath, (result as? UploadResult.Uploaded)?.modifiedAtProblem, clock())
    }

    private suspend fun fail(row: SharedCopyEntity, problem: ShareProblem, cause: Exception? = null): Step {
        Log.w(TAG, "A shared copy failed: $problem ${cause?.javaClass?.simpleName.orEmpty()}")
        return stored(Step.Failed(problem)) { copies.markFailed(row.id, problem.stored(cause?.message), clock()) }
    }

    private suspend fun sourceGone(row: SharedCopyEntity, problem: ShareProblem): Step =
        stored(Step.Failed(problem)) { copies.markSourceGone(row.id, problem.stored(), clock()) }

    /** The result of finished work is stored also when the run was cancelled meanwhile. */
    private suspend fun stored(step: Step, store: suspend () -> Int): Step =
        if (withContext(NonCancellable) { store() } == 1) step else Step.Skipped

    private fun SharedCopyEntity.plan(): TargetPlan = ShareTargetStrategy(sharedDir).plan(approved())

    private fun isAlive(fs: RemoteFs) = try {
        fs.stat("/")
        true
    } catch (_: IOException) {
        false
    }

    private fun Exception.needsUser() = this is AuthenticationFailedException || this is UnknownHostKeyException || this is HostKeyMismatchException

    /** Sharing never looks up known content and never records any: a shared copy is no backup. */
    private object NoIndex : UploadIndex {
        override fun findPath(sha256: String): String? = null

        override fun record(sha256: String, remotePath: String, size: Long, capturedAt: Long?) = Unit
    }

    companion object {
        const val TAG = "NasBackupShareCopy"
        const val MAX_NEW_NAMES = 3
        const val MAX_RECONNECTS = 2

        /** One run at a time in this process, whoever made the runner. */
        private val PROCESS_LOCK = Mutex()
    }
}

internal fun SharedCopyEntity.approved() = ApprovedShare(
    yearFolder = yearFolder, folder = folder, name = name, sha256 = sha256, modifiedAt = capturedAt?.let(Instant::ofEpochMilli), partId = partId,
)
