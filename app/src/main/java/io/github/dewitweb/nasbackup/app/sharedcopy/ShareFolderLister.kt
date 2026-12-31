// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import android.util.Log
import io.github.dewitweb.nasbackup.app.gallery.NasNotConfiguredException
import io.github.dewitweb.nasbackup.app.gallery.NasSessionProvider
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.RiskNotAcceptedException
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

/** Why the folders of a year are not known. */
enum class ShareListProblem {
    /** Not asked yet, e.g. after the user picked a day in another year; see [ShareProposer.listFolders]. */
    NOT_LISTED,

    /** A backup, a scan or a delete uses the NAS. */
    BUSY,
    UNREACHABLE,

    /** Wrong password, an unknown or changed NAS key, incomplete settings, or the risk warning is not accepted. */
    NEEDS_USER,

    /** The shared folder itself is not on the NAS: a typo or a disk that is not mounted. */
    SHARED_FOLDER_MISSING,

    /** The NAS answers, but not with the folders of this year. */
    LIST_FAILED,

    /** The settings are of another NAS or shared folder than the proposal. */
    TARGET_CHANGED,
}

/** The folders of one year in the shared folder; a year folder that does not exist has none. */
sealed interface YearFolders {
    data class Known(
        /** The folders on the NAS. */
        val names: List<String>,
        /** Symbolic links: the app does not write through a link, so none of these can be used. */
        val links: List<String> = emptyList(),
        /** Folders of copies that wait; the NAS may not have them yet. */
        val waiting: List<String> = emptyList(),
        /** Folders of copies that failed; the NAS may not have them. */
        val failed: List<String> = emptyList(),
    ) : YearFolders

    data class Unknown(val problem: ShareListProblem) : YearFolders
}

/**
 * Lists the year folders of the shared folder, read only and on its own connection. The NAS lock is taken per year and only
 * for its listing, never while connecting, and is waited for at most [lockWaitMillis]: a backup can hold it for hours.
 */
class ShareFolderLister(
    private val sessions: NasSessionProvider,
    private val settings: suspend () -> NasSettings,
    private val nasLock: Mutex,
    private val lockWaitMillis: Long = 10_000,
) {
    /** An answer for each of [years]; a problem is an answer too. */
    suspend fun list(target: ShareTarget, years: Set<String>): Map<String, YearFolders> {
        val found = LinkedHashMap<String, YearFolders>()
        val problem = if (years.isEmpty()) null else listInto(found, target, years)
        return years.associateWith { found[it] ?: YearFolders.Unknown(problem ?: ShareListProblem.LIST_FAILED) }
    }

    /** Returns the problem of the years that are not in [found]; null when all are. */
    private suspend fun listInto(found: MutableMap<String, YearFolders>, target: ShareTarget, years: Set<String>): ShareListProblem? {
        if (settings().shareTarget() != target) return ShareListProblem.TARGET_CHANGED
        // Asked before the login, so that a busy NAS is not bothered.
        underNasLock { } ?: return ShareListProblem.BUSY
        return try {
            sessions.useOwn { nas ->
                years.firstNotNullOfOrNull { year ->
                    currentCoroutineContext().ensureActive()
                    try {
                        val folders = underNasLock { foldersOf(nas, target.sharedDir, year) } ?: return@useOwn ShareListProblem.BUSY
                        found[year] = folders
                        (folders as? YearFolders.Unknown)?.problem?.takeIf { it == ShareListProblem.SHARED_FOLDER_MISSING }
                    } catch (e: IOException) {
                        Log.w(ShareRunner.TAG, "Shared folders of a year not listed: ${e.javaClass.simpleName}")
                        if (isAlive(nas)) found[year] = YearFolders.Unknown(ShareListProblem.LIST_FAILED)
                        ShareListProblem.UNREACHABLE.takeUnless { year in found }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(ShareRunner.TAG, "No NAS connection to list shared folders: ${e.javaClass.simpleName}")
            if (e.needsNasUser()) ShareListProblem.NEEDS_USER else ShareListProblem.UNREACHABLE
        }
    }

    private fun foldersOf(nas: RemoteFs, sharedDir: String, year: String): YearFolders {
        if (nas.stat(sharedDir)?.isDirectory != true) return YearFolders.Unknown(ShareListProblem.SHARED_FOLDER_MISSING)
        val path = RemotePaths.join(sharedDir, year)
        val entry = nas.stat(path) ?: return YearFolders.Known(emptyList())
        if (!entry.isDirectory) return YearFolders.Unknown(ShareListProblem.LIST_FAILED)
        val entries = nas.list(path)
        return YearFolders.Known(entries.filter { it.isDirectory }.map { it.name }, links = entries.filter { it.isLink }.map { it.name })
    }

    /** Null when the lock was not free in time. */
    private suspend fun <T : Any> underNasLock(block: () -> T): T? {
        var locked = false
        try {
            withTimeoutOrNull(lockWaitMillis) {
                nasLock.lock()
                // Not the result of the time limit: that can also end just after the lock was given.
                locked = true
            }
            return if (locked) block() else null
        } finally {
            if (locked) nasLock.unlock()
        }
    }
}

/** Whether the connection [nas] still works. */
internal fun isAlive(nas: RemoteFs) = try {
    nas.stat("/")
    true
} catch (_: IOException) {
    false
}

/** Only the user can solve this: the login, the NAS key or incomplete settings. */
internal fun Exception.needsNasUser() = this is NasNotConfiguredException || this is RiskNotAcceptedException ||
    this is AuthenticationFailedException || this is UnknownHostKeyException || this is HostKeyMismatchException
