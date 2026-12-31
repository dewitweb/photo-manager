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
import io.github.dewitweb.nasbackup.app.settings.nasRootOf
import io.github.dewitweb.nasbackup.core.backup.LocalFile
import io.github.dewitweb.nasbackup.core.backup.LocalFileException
import io.github.dewitweb.nasbackup.core.backup.ProtectedOriginalException
import io.github.dewitweb.nasbackup.core.backup.RemoteLocalFile
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.backup.SourceLostException
import io.github.dewitweb.nasbackup.core.backup.TargetPlan
import io.github.dewitweb.nasbackup.core.backup.UnexpectedContentException
import io.github.dewitweb.nasbackup.core.backup.UploadEngine
import io.github.dewitweb.nasbackup.core.backup.UploadIndex
import io.github.dewitweb.nasbackup.core.backup.UploadResult
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.ReadOnlyRemoteFs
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

/**
 * Where the shared copies go now: the NAS account and the folder. [host] is the NAS by its key, not by an address
 * ([NasSettings.addresses] can all be one NAS), with the user name: another account can see another folder at the same path.
 */
data class ShareTarget(val host: String, val sharedDir: String)

/** The target of these settings; null when nothing may be shared with them. */
fun NasSettings.shareTarget(): ShareTarget? {
    val key = hostKeyFingerprint
    // As it is used to log in; see [NasSettings.sftpConfigs].
    val user = username.trim()
    if (!canShare() || key.isNullOrBlank() || user.isEmpty()) return null
    // With the length of the key in front no other key and name give the same text.
    return ShareTarget("${key.length}:$key:$user", RemotePaths.normalizeBaseDir(sharedDir))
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
    /** With [ShareWait.NEEDS_USER]: the settings that did not work. */
    val refusedSettings: NasSettings? = null,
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
 *
 * The source is the phone file, else the backup itself. A backup is read over a second connection of this run, made only when
 * it is needed, after the first one and under the same NAS lock; nothing waits for a free connection, so two connections cannot
 * block each other. When either is lost both are closed, and that counts as one lost connection.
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

        /** [lost]: given up because the connection was lost in each run. */
        data class Failed(val problem: ShareProblem, val lost: Boolean = false) : Step

        /** Not waiting any more when it was read again. */
        data object Skipped : Step

        /** The connection was lost again and again during this copy; it keeps waiting. */
        data object Lost : Step

        /** Nothing can be copied now; this one and the rest keep waiting. */
        data class Stop(val wait: ShareWait, val cause: Exception? = null, val refused: NasSettings? = null) : Step
    }

    /** The bytes of the part that the last attempt of this run found on the NAS and went on from; null when none got that far. */
    private class PartOnNas(var bytes: Long? = null)

    private class Connection(val configs: List<SftpConfig>, val fs: RemoteFs)

    private inner class Run(private val progress: (ShareRunProgress) -> Unit) {
        private var connection: Connection? = null

        /** Only for reading backups; see [source]. */
        private var sourceConnection: Connection? = null
        private val phoneList = SharePhoneList(phone)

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
                    Step.Lost -> Unit
                    is Step.Stop -> stop = step
                }
                val lostNow = step == Step.Lost || step is Step.Failed && step.lost
                // One file can be the reason, so the next one is tried; two in a row are taken as a bad connection.
                if (lostNow && lostInRow == 1) stop = Step.Stop(ShareWait.OFFLINE)
                lostInRow = if (lostNow) lostInRow + 1 else 0
                lost = lost || lostNow
            }
            val waiting = copies.pendingIds().size
            val wait = (stop?.wait ?: if (lost) ShareWait.OFFLINE else ShareWait.LATER).takeIf { waiting > 0 }
            return ShareRun(shared, failed, waiting, wait, problem, stop?.cause, stop?.refused)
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
            if (!current.canConnect) return Step.Stop(ShareWait.NEEDS_USER, refused = current)
            if (!networkAllowed(current)) return Step.Stop(ShareWait.NEEDS_WIFI)
            started(row.name)
            val part = PartOnNas()
            var losses = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val fs = try {
                    connected(current)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    return if (e.needsUser()) Step.Stop(ShareWait.NEEDS_USER, e, current) else Step.Stop(ShareWait.OFFLINE, e)
                } catch (e: Exception) {
                    // For example a library bug: it says nothing about this file, so all wait and what is done is reported.
                    Log.w(TAG, "No NAS connection for shared copies: ${e.javaClass.simpleName}")
                    return Step.Stop(ShareWait.LATER, e)
                }
                try {
                    return copy(row, plan, fs, part, current, phoneList) { source(current) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ShareRefused) {
                    return fail(row, e.problem)
                } catch (e: ProtectedOriginalException) {
                    return fail(row, ShareProblem.REFUSED, e)
                } catch (e: SourceLostException) {
                    disconnect()
                    if (++losses > MAX_RECONNECTS) return lost(row, part, e)
                } catch (e: RemoteFsException) {
                    // Of the second connection: this one had its login accepted.
                    if (e.needsUser()) return Step.Stop(ShareWait.NEEDS_USER, e, current)
                    if (e is NameTakenException) return fail(row, ShareProblem.NAME_TAKEN, e)
                    if (isAlive(fs)) return fail(row, ShareProblem.NAS_ERROR, e)
                    disconnect()
                    if (++losses > MAX_RECONNECTS) return lost(row, part, e)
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

        /**
         * The second connection. One that cannot be made, e.g. as the NAS allows no more, is a [SourceLostException]: the copy
         * is tried again, and after enough runs it fails instead of waiting forever.
         */
        private fun source(current: NasSettings): RemoteFs {
            sourceConnection?.let { return it.fs }
            val configs = current.sftpConfigs()
            val fs = try {
                connect(configs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw if (e.needsUser()) e else SourceLostException("No second NAS connection to read the backup", e)
            }
            return fs.also { sourceConnection = Connection(configs, it) }
        }

        fun disconnect() {
            for (c in listOfNotNull(sourceConnection, connection)) {
                try {
                    c.fs.close()
                } catch (e: Exception) {
                    Log.w(TAG, "NAS connection not closed: ${e.javaClass.simpleName}")
                }
            }
            sourceConnection = null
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
     * Copies from the phone file of [row], else from another phone file with the same content (the photo may have moved), else
     * from its backup, read over [source]. It is called gone only when the phone showed everything, the backup folder is there
     * and no file has the approved content.
     */
    private suspend fun copy(
        row: SharedCopyEntity,
        plan: TargetPlan,
        fs: RemoteFs,
        part: PartOnNas,
        current: NasSettings,
        phoneList: SharePhoneList,
        source: () -> RemoteFs,
    ): Step {
        if (fs.stat(row.sharedDir)?.isDirectory != true) return fail(row, ShareProblem.FOLDER_MISSING)
        val tried = HashSet<String>()
        val missing = HashSet<String>()
        var changed = false
        var backupChanged = false
        var unreadable: Exception? = null

        /** Null when [file] is no usable source; [onChanged] and [onError] tell why. */
        suspend fun attempt(file: () -> LocalFile, onChanged: (Exception) -> Unit, onError: (e: Exception, notFound: Boolean) -> Unit): Step? {
            try {
                return done(row, upload(row, plan, fs, file, part))
            } catch (e: UnexpectedContentException) {
                onChanged(e)
            } catch (e: SourceLostException) {
                throw e
            } catch (e: LocalFileException) {
                val causes = generateSequence<Throwable>(e) { it.cause }
                if (causes.any { it is ProtectedOriginalException }) return fail(row, ShareProblem.REFUSED, e)
                onError(e, causes.any { it is FileNotFoundException })
            }
            return null
        }

        suspend fun fromPhone(file: BackupFileEntity, approved: Boolean): Step? {
            // A record from a database backup has no phone file.
            if (!tried.add(file.key) || !file.uri.startsWith("content://")) return null
            return attempt(
                { phone.open(file) },
                onChanged = { if (!phone.readsOriginals()) unreadable = it else if (approved) changed = true },
                onError = { e, notFound -> if (notFound && (file.status.isGoneFromPhone || phone.canSee(file))) missing += file.key else unreadable = e },
            )
        }

        val backups = files.backedUp(row.sha256, row.size)
        row.sourceKey?.let { files.get(it) }?.let { file -> fromPhone(file, approved = true)?.let { return it } }
        for (file in backups) fromPhone(file, approved = false)?.let { return it }

        /** From any other phone file of this size; [fresh]: the list is made now, so what it shows is there. */
        suspend fun fromList(fresh: Boolean): Step? {
            val present = try {
                phoneList.sameSize(row.name, row.size)
            } catch (e: IOException) {
                unreadable = e
                emptyList()
            } catch (e: SecurityException) {
                unreadable = e
                emptyList()
            }
            for (file in present) {
                // The phone still lists it, so a failed read does not mean that it is gone.
                if (fresh && file.key in missing) unreadable = IOException("The phone lists the file but does not open it")
                fromPhone(file, approved = false)?.let { return it }
            }
            return null
        }

        val kept = phoneList.isKept
        fromList(fresh = !kept)?.let { return it }
        for (backup in backups.filter { it.isInNasRoot(current) }.distinctBy { it.remotePath }) {
            attempt(
                { RemoteLocalFile(source(), backup.remotePath!!, row.size, Instant.ofEpochMilli(backup.capturedAt)) },
                onChanged = { backupChanged = true },
                // Without its folder, e.g. on a disk that is not mounted, a backup is not known to be gone.
                onError = { e, notFound -> if (!notFound || !isFolder(source(), current.nasRootOf(backup.source))) unreadable = e },
            )?.let { return it }
        }
        if (kept) {
            // The photo may have moved since the list was made for an earlier photo.
            phoneList.refresh()
            fromList(fresh = true)?.let { return it }
        }
        unreadable?.let { return fail(row, ShareProblem.SOURCE_UNREADABLE, it) }
        removePart(row, plan, fs)
        // A changed phone file can be chosen again; a changed backup stays as it is.
        return sourceGone(row, if (changed) ShareProblem.SOURCE_CHANGED else if (backupChanged) ShareProblem.BACKUP_CHANGED else ShareProblem.SOURCE_MISSING)
    }

    /** [fs] is the connection of the source; it is only read. */
    private fun isFolder(fs: RemoteFs, path: String?): Boolean = try {
        path != null && ReadOnlyRemoteFs(fs).stat(path)?.isDirectory == true
    } catch (e: IOException) {
        if (!isAlive(fs)) throw SourceLostException("Connection lost while looking for the backup folder", e)
        false
    }

    /**
     * Removes the part an earlier attempt of [row] left, which no attempt will use any more. Best effort: only a lost
     * connection is passed on, so that the copy is tried again over a new one.
     */
    private suspend fun removePart(row: SharedCopyEntity, plan: TargetPlan, fs: RemoteFs) {
        val job = currentCoroutineContext().job
        val share = share(row, fs, StopCheck { job.isActive })
        val path = "${RemotePaths.parent(plan.path)}/${ShareRemoteFs.partName(row.partId)}"
        try {
            if (share.stat(path)?.isDirectory == false) share.delete(path)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is RemoteFsException && !isAlive(fs)) throw e
            Log.w(TAG, "The part of a shared copy without source stays on the NAS: ${e.javaClass.simpleName}")
        }
    }

    private fun share(row: SharedCopyEntity, fs: RemoteFs, stop: StopCheck) =
        ShareRemoteFs(fs, row.sharedDir, ShareRemoteFs.partName(row.partId), stop) { runBlocking { refusal(row, settings()) } }

    /** Blocking. When the final rename finds its name taken, a new free name is looked for, at most [MAX_NEW_NAMES] times. */
    private suspend fun upload(row: SharedCopyEntity, plan: TargetPlan, fs: RemoteFs, file: () -> LocalFile, part: PartOnNas): UploadResult {
        val job = currentCoroutineContext().job
        var newNames = 0
        while (true) {
            val stop = StopCheck { job.isActive }
            var resumed = false
            try {
                return engine.upload(KeepPart(share(row, fs, stop)), stop.watch(file()), plan) { sent, _ ->
                    // The first call tells where the upload starts: what is on the NAS already.
                    if (!resumed) part.bytes = sent
                    resumed = true
                }
            } catch (e: NameTakenException) {
                if (newNames++ >= MAX_NEW_NAMES) throw e
            }
        }
    }

    private suspend fun done(row: SharedCopyEntity, result: UploadResult): Step = stored(Step.Shared) {
        copies.markDone(row.id, result.remotePath, (result as? UploadResult.Uploaded)?.modifiedAtProblem, clock())
    }

    /**
     * [row] lost every connection of this run, while the NAS could be reached each time. After [MAX_LOST_RUNS] such runs in a
     * row without a larger part on the NAS the copy itself is taken as the reason and fails; until then it keeps waiting.
     *
     * A smaller part started again, e.g. because its end was damaged: from then on it must grow from its new size. Without
     * a bound a part that grows and starts again each time would never end, so the copy also fails at the
     * [MAX_PART_RESTARTS]th restart since the approval or retry. Between two restarts the part must grow, at most to the
     * size of the file, so the number of runs has an end.
     */
    private suspend fun lost(row: SharedCopyEntity, part: PartOnNas, cause: Exception): Step {
        val bytes = part.bytes ?: row.partBytes
        val lostRuns = if (bytes != row.partBytes) 0 else row.lostRuns + 1
        val restarts = if (bytes < row.partBytes) row.partRestarts + 1 else row.partRestarts
        if (lostRuns >= MAX_LOST_RUNS || restarts >= MAX_PART_RESTARTS) return fail(row, ShareProblem.NAS_ERROR, cause, lost = true)
        copies.recordLost(row.id, lostRuns, bytes, restarts)
        return Step.Lost
    }

    private suspend fun fail(row: SharedCopyEntity, problem: ShareProblem, cause: Exception? = null, lost: Boolean = false): Step {
        Log.w(TAG, "A shared copy failed: $problem ${cause?.javaClass?.simpleName.orEmpty()}")
        return stored(Step.Failed(problem, lost)) { copies.markFailed(row.id, problem.stored(cause?.message), clock()) }
    }

    private suspend fun sourceGone(row: SharedCopyEntity, problem: ShareProblem): Step =
        stored(Step.Failed(problem)) { copies.markSourceGone(row.id, problem.stored(), clock()) }

    /** The result of finished work is stored also when the run was cancelled meanwhile. */
    private suspend fun stored(step: Step, store: suspend () -> Int): Step =
        if (withContext(NonCancellable) { store() } == 1) step else Step.Skipped

    private fun SharedCopyEntity.plan(): TargetPlan = ShareTargetStrategy(sharedDir).plan(approved())

    private fun Exception.needsUser() = this is AuthenticationFailedException || this is UnknownHostKeyException || this is HostKeyMismatchException

    /**
     * The upload removes its part when the source has other content, which is before it makes a folder. Another source of the
     * same copy can still go on from that part, so it stays here; [removePart] removes it when no source is left.
     */
    private class KeepPart(private val share: RemoteFs) : RemoteFs by share {
        private var started = false

        override fun mkdirs(path: String) {
            started = true
            share.mkdirs(path)
        }

        override fun delete(path: String) {
            if (started) share.delete(path)
        }
    }

    /** Sharing never looks up known content and never records any: a shared copy is no backup. */
    private object NoIndex : UploadIndex {
        override fun findPath(sha256: String): String? = null

        override fun record(sha256: String, remotePath: String, size: Long, capturedAt: Long?) = Unit
    }

    companion object {
        const val TAG = "NasBackupShareCopy"
        const val MAX_NEW_NAMES = 3
        const val MAX_RECONNECTS = 2
        const val MAX_LOST_RUNS = 3
        const val MAX_PART_RESTARTS = 3

        /** One run at a time in this process, whoever made the runner. */
        private val PROCESS_LOCK = Mutex()
    }
}

internal fun SharedCopyEntity.approved() = ApprovedShare(
    yearFolder = yearFolder, folder = folder, name = name, sha256 = sha256, modifiedAt = capturedAt?.let(Instant::ofEpochMilli), partId = partId,
)
