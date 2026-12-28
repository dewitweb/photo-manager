// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Saving needs read access to these phone folders; the user must choose them again. */
class FolderAccessMissingException(val treeUris: List<String>) : Exception("No access to ${treeUris.size} folder(s)")

/**
 * This app's read access to phone folders. A folder picked in an open settings form is reserved by that form, so no
 * cleanup gives its access back before the form is saved, reloaded or closed. Access that may be unused is recorded in
 * [SettingsRepository.pendingGrantReleases] and given back by [releaseUnused] once neither the stored settings nor a
 * form use it. One lock orders taking, saving and giving back; a database backup's run lock is always taken first.
 */
class FolderGrants(
    private val settings: SettingsRepository,
    /** Gives back read access to a folder; must not fail when the access is already gone. */
    private val release: (String) -> Unit = {},
    /** Whether this app holds persisted read access to a folder. */
    private val held: (String) -> Boolean = { true },
    /** Starts [releaseUnused] later, with the run lock (see the database backup service). */
    var queueCleanup: () -> Unit = {},
) {
    private val lock = Mutex()
    private val reserved = mutableMapOf<Any, Set<String>>()

    private fun inUse(): Set<String> = synchronized(reserved) { reserved.values.flatten().toSet() }

    /** Reserves [treeUri] for [owner], records it and then runs [acquire] (taking the access; short). */
    suspend fun take(owner: Any, treeUri: String, acquire: () -> Unit) = lock.withLock {
        synchronized(reserved) { reserved[owner] = reserved[owner].orEmpty() + treeUri }
        settings.markGrant(treeUri)
        acquire()
    }

    /**
     * Ends reservations of [owner] and queues a cleanup; gives nothing back itself. [treeUris]: only those (just saved),
     * so a folder picked meanwhile stays reserved; null: all of them (reloaded or closed).
     */
    fun unreserve(owner: Any, treeUris: Set<String>? = null) {
        synchronized(reserved) {
            val left = if (treeUris == null) emptySet() else reserved[owner].orEmpty() - treeUris
            if (left.isEmpty()) reserved.remove(owner) else reserved[owner] = left
        }
        queueCleanup()
    }

    /**
     * Saves through [save] only while this app holds access to each of [treeUris]; else nothing is saved. Access can
     * be gone after the app was stopped, or when the folder's access was given back meanwhile.
     */
    suspend fun <T> saving(treeUris: List<String>, save: suspend () -> T): T = lock.withLock {
        val missing = treeUris.filterNot(held)
        if (missing.isNotEmpty()) throw FolderAccessMissingException(missing)
        save()
    }

    /**
     * Gives back recorded access that neither the stored settings nor a reservation use. Reads everything after the
     * lock, so a folder picked while this waited is kept. Access that cannot be given back now stays recorded.
     */
    suspend fun releaseUnused() = lock.withLock {
        val pending = settings.pendingGrantReleases()
        if (pending.isEmpty()) return@withLock
        val saved = settings.current().folders.map { it.treeUri }.toSet()
        val reservedNow = inUse()
        val done = pending.filter { it in saved || (it !in reservedNow && runCatching { release(it) }.isSuccess) }
        settings.forgetGrantReleases(done.toSet())
    }
}
