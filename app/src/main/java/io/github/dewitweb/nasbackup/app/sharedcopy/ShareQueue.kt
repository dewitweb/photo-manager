// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import android.util.Log
import io.github.dewitweb.nasbackup.app.data.BackupFileDao
import io.github.dewitweb.nasbackup.app.data.EnqueueResult
import io.github.dewitweb.nasbackup.app.data.FailedCopy
import io.github.dewitweb.nasbackup.app.data.SharedCopyDao
import io.github.dewitweb.nasbackup.app.data.SharedCopyEntity
import io.github.dewitweb.nasbackup.app.data.SharedCopyState
import io.github.dewitweb.nasbackup.app.data.hasOlderCopy
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.share.ShareTargetStrategy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import java.util.UUID

/** One photo with the folder the user approved for it; [sha256] and [size] are of its backup. */
data class ShareItem(
    /** [io.github.dewitweb.nasbackup.app.data.BackupFileEntity.key] of the phone file; null for a photo chosen on the NAS. */
    val sourceKey: String?,
    val sha256: String,
    val size: Long,
    val name: String,
    /** The approved capture date (epoch millis), which becomes the file time; null leaves the time of copying. */
    val capturedAt: Long?,
    val yearFolder: String,
    val folder: String,
)

enum class ShareEnqueueResult {
    ADDED,

    /** It failed before and waits again. */
    APPROVED_AGAIN,
    ALREADY_WAITING,

    /** Not queued: back it up first. */
    NOT_BACKED_UP,

    /** Not queued: the name or folder cannot be used. */
    INVALID,

    /** Not queued: the NAS or the shared folder is not the one that was shown any more. */
    TARGET_CHANGED,
}

/** How sharing one content stands in the shared folder set up now. DONE: it was copied then; somebody may have removed it since. */
data class ShareStatus(val state: SharedCopyState, val problem: ShareProblem?, val timeProblem: Boolean)

/** The status of the content [sha256], the last known one of a phone file. */
data class SharePhotoStatus(val sha256: String, val status: ShareStatus)

/** How many contents wait or failed in the shared folder set up now; [wait] and [problems] tell why. */
data class ShareSummary(
    val waiting: Int = 0,
    val failed: Int = 0,
    /** Null when the reason is not known, such as after a restart of the app, or when the app copies now. */
    val wait: ShareWait? = null,
    val problems: List<ShareProblem> = emptyList(),
    /** Contents that failed for another NAS account or shared folder, with [problemsElsewhere]; they cannot be retried. */
    val failedElsewhere: Int = 0,
    val problemsElsewhere: List<ShareProblem> = emptyList(),
    /**
     * False while no shared folder is set up: every failed copy counts as [failedElsewhere] then, also one that can be retried
     * once sharing is on again.
     */
    val canDismissElsewhere: Boolean = false,
)

/** The entry point of the screens to the copies for the shared folder; [ShareRunner] makes them. */
class ShareQueue(
    private val copies: SharedCopyDao,
    private val files: BackupFileDao,
    private val settings: Flow<NasSettings>,
    /** Starts the background work; the copies are stored already, so they also go on later without it. */
    private val kick: suspend () -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    /** [io.github.dewitweb.nasbackup.app.settings.SettingsRepository.shareNeedsUserSince]. */
    needsUserSince: Flow<Long?> = flowOf(null),
) {
    /** Why the waiting copies do not go on now; null while nothing waits. Set by [ShareWorker]. */
    val wait = MutableStateFlow<ShareWait?>(null)

    /** Where a proposal for the user goes to; null when sharing is off or not set up correctly. */
    val target: Flow<ShareTarget?> = settings.map { it.shareTarget() }.distinctUntilChanged()

    /** Queues what the user approved for [target], the one that was shown. Returns the result of each item, in order. */
    suspend fun enqueue(target: ShareTarget, items: List<ShareItem>): List<ShareEnqueueResult> {
        val current = settings.first()
        if (current.shareTarget() != target) return items.map { ShareEnqueueResult.TARGET_CHANGED }
        val results = arrayOfNulls<ShareEnqueueResult>(items.size)
        val accepted = ArrayList<Pair<Int, SharedCopyEntity>>()
        // One time for all: it marks them as one approval.
        val now = clock()
        items.forEachIndexed { i, item ->
            val copy = item.toCopy(target, now)
            when {
                !copy.isPlaceable() -> results[i] = ShareEnqueueResult.INVALID
                !files.isBackedUp(copy.sha256, copy.size, current) -> results[i] = ShareEnqueueResult.NOT_BACKED_UP
                else -> accepted += i to copy
            }
        }
        copies.enqueue(accepted.map { it.second }).forEachIndexed { n, result ->
            results[accepted[n].first] = when (result) {
                EnqueueResult.ADDED -> ShareEnqueueResult.ADDED
                EnqueueResult.APPROVED_AGAIN -> ShareEnqueueResult.APPROVED_AGAIN
                EnqueueResult.ALREADY_WAITING -> ShareEnqueueResult.ALREADY_WAITING
            }
        }
        if (accepted.isNotEmpty()) start()
        return results.map { it!! }
    }

    /** Tries the failed copies of the content [sha256] again as they were last approved; returns how many wait again. */
    suspend fun retry(sha256: String): Int {
        val target = settings.first().shareTarget() ?: return 0
        return copies.retryContent(target.host, target.sharedDir, sha256.lowercase(), clock()).also { if (it > 0) start() }
    }

    /** The status per SHA-256 in the shared folder set up now. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val statuses: Flow<Map<String, ShareStatus>> = target.flatMapLatest { target ->
        if (target == null) return@flatMapLatest flowOf(emptyMap())
        copies.observeStatus(target.host, target.sharedDir).map { rows ->
            rows.associate { it.sha256 to ShareStatus(it.state, ShareProblem.of(it.error), it.timeProblem != null) }
        }
    }

    /** The status of the phone file [key], as it was when it was last backed up; null when it was never shared. */
    fun statusOf(key: String): Flow<SharePhotoStatus?> = combine(files.observe(listOf(key)), statuses) { rows, all ->
        val sha256 = rows.firstOrNull()?.takeIf { !it.hasOlderCopy }?.sha256?.lowercase()
        all[sha256]?.let { SharePhotoStatus(sha256!!, it) }
    }.distinctUntilChanged()

    /** Like [statusOf], for the backup at [path] on the NAS; null also when it is not known to be a backup of one content. */
    fun statusOfBackup(path: String): Flow<SharePhotoStatus?> = combine(files.observeRemotePath(path), statuses) { rows, all ->
        val sha256 = rows.provenBackup()?.sha256?.lowercase()
        all[sha256]?.let { SharePhotoStatus(sha256!!, it) }
    }.distinctUntilChanged()

    /** No run starts by itself because the user must solve something first. This is stored, so it is also known after a restart. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val paused: Flow<Boolean> = needsUserSince.distinctUntilChanged().transformLatest { since ->
        val left = ShareStarter.pauseLeft(since, clock())
        emit(left > 0)
        if (left > 0) {
            delay(left)
            emit(false)
        }
    }.distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val failedElsewhere: Flow<List<FailedCopy>> = target.flatMapLatest { copies.observeFailedElsewhere(it?.host.orEmpty(), it?.sharedDir.orEmpty()) }

    val summary: Flow<ShareSummary> = combine(statuses, wait, paused, failedElsewhere, target) { all, reason, paused, elsewhere, target ->
        val failed = all.values.filter { it.state == SharedCopyState.FAILED }
        ShareSummary(
            waiting = all.values.count { it.state == SharedCopyState.PENDING },
            failed = failed.size,
            wait = reason ?: ShareWait.NEEDS_USER.takeIf { paused },
            problems = failed.mapNotNull { it.problem }.distinct().sorted(),
            failedElsewhere = elsewhere.distinctBy { it.sha256 }.size,
            problemsElsewhere = elsewhere.mapNotNull { ShareProblem.of(it.error) }.distinct().sorted(),
            canDismissElsewhere = elsewhere.isNotEmpty() && target != null,
        )
    }.distinctUntilChanged()

    /** Like [retry], for everything that failed in the shared folder set up now. */
    suspend fun retryAll(): Int {
        val target = settings.first().shareTarget() ?: return 0
        return copies.retryAll(target.host, target.sharedDir, clock()).also { if (it > 0) start() }
    }

    /**
     * The user has seen what failed for another NAS account or shared folder than the one set up now. Nothing is removed. Does
     * nothing without a shared folder: the copies for the last one could then never be retried; see [ShareSummary.canDismissElsewhere].
     */
    suspend fun dismissElsewhere(): Int {
        val target = settings.first().shareTarget() ?: return 0
        return copies.retireFailedElsewhere(target.host, target.sharedDir)
    }

    private suspend fun start() {
        try {
            kick()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(ShareRunner.TAG, "Shared copies are queued but not started; they go on when the app opens", e)
        }
    }

    private fun ShareItem.toCopy(target: ShareTarget, now: Long): SharedCopyEntity {
        return SharedCopyEntity(
            id = UUID.randomUUID().toString(), partId = UUID.randomUUID().toString(), sourceKey = sourceKey,
            host = target.host, sharedDir = target.sharedDir, sha256 = sha256.lowercase(), size = size, name = name,
            capturedAt = capturedAt, yearFolder = yearFolder, folder = folder, createdAt = now, updatedAt = now,
        )
    }

    private fun SharedCopyEntity.isPlaceable(): Boolean = try {
        ShareRemoteFs.isPlace(ShareTargetStrategy(sharedDir).plan(approved()).path, sharedDir, partName = null)
    } catch (_: IllegalArgumentException) {
        false
    }
}
