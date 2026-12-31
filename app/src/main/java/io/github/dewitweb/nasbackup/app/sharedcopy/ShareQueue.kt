// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import android.util.Log
import io.github.dewitweb.nasbackup.app.data.BackupFileDao
import io.github.dewitweb.nasbackup.app.data.EnqueueResult
import io.github.dewitweb.nasbackup.app.data.SharedCopyDao
import io.github.dewitweb.nasbackup.app.data.SharedCopyEntity
import io.github.dewitweb.nasbackup.app.data.SharedCopyState
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.share.ShareTargetStrategy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import java.util.UUID

/** One photo with the folder the user approved for it; [sha256] and [size] are of its backup. */
data class ShareItem(
    /** [io.github.dewitweb.nasbackup.app.data.BackupFileEntity.key] of the phone file. */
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

/** The entry point of the screens to the copies for the shared folder; [ShareRunner] makes them. */
class ShareQueue(
    private val copies: SharedCopyDao,
    private val files: BackupFileDao,
    private val settings: Flow<NasSettings>,
    /** Starts the background work; the copies are stored already, so they also go on later without it. */
    private val kick: suspend () -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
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
