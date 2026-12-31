// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import android.util.Log
import androidx.work.WorkManager
import io.github.dewitweb.nasbackup.app.data.SharedCopyDao
import io.github.dewitweb.nasbackup.app.settings.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Starts [ShareWorker] for the waiting copies. After a problem only the user can solve, such as a wrong password, an automatic
 * start waits until the login settings change or [NEEDS_USER_PAUSE_MS] passed: a NAS can block the address of the phone after
 * a few failed logins. What the user asks for, and a backup that did log in, always start a run.
 */
class ShareStarter(
    private val copies: SharedCopyDao,
    private val settings: SettingsRepository,
    private val workManager: () -> WorkManager,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** The user approved copies or tries them again. This ends the pause, so that later starts of this attempt also go on. */
    suspend fun start() = withContext(Dispatchers.IO) {
        endPause()
        ShareWorker.enqueue(workManager(), wifiOnly(), explicit = true)
    }

    /** A planned later start after the [attempt]th wait in a row. */
    suspend fun wake(attempt: Int) = withContext(Dispatchers.IO) {
        if (mayTry()) ShareWorker.enqueue(workManager(), wifiOnly(), attempt)
    }

    /** The app is in front. */
    suspend fun resume() = ifWaiting { ShareWorker.resume(workManager(), wifiOnly(), start = mayTry()) }

    /** A run that is active now can still use the earlier settings, so another one follows it. */
    suspend fun settingsSaved() = ifWaiting {
        if (mayTry()) ShareWorker.enqueue(workManager(), wifiOnly()) else ShareWorker.resume(workManager(), wifiOnly(), start = false)
    }

    /** A backup just logged in to the NAS, which ends the pause. */
    suspend fun nasReached() = ifWaiting {
        endPause()
        ShareWorker.resume(workManager(), wifiOnly())
    }

    /** Before the start: a run that is refused then records a new pause. */
    private suspend fun endPause() {
        try {
            settings.clearShareNeedsUser()
        } catch (e: IOException) {
            Log.w(ShareRunner.TAG, "The pause of the shared copies is not ended", e)
        }
    }

    private suspend fun ifWaiting(block: suspend () -> Unit) = withContext(Dispatchers.IO) {
        if (copies.nextPending() != null) block()
    }

    private suspend fun wifiOnly() = settings.current().wifiOnly

    private suspend fun mayTry(): Boolean = pauseLeft(settings.shareNeedsUserAt(), clock()) == 0L

    companion object {
        const val NEEDS_USER_PAUSE_MS = 6 * 60 * 60_000L

        /** How long no run starts by itself after one stopped at [stoppedAt] for a problem of the user; 0 without a pause. */
        fun pauseLeft(stoppedAt: Long?, now: Long): Long {
            // A clock that was set back does not make the pause longer.
            val passed = stoppedAt?.let { now - it }?.takeIf { it in 0 until NEEDS_USER_PAUSE_MS } ?: return 0
            return NEEDS_USER_PAUSE_MS - passed
        }
    }
}
