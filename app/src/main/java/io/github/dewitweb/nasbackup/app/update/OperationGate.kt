// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.update

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** An app update that may stop the app's process: the system install, or (on Android 11) granting "install unknown apps". */
data class UpdateHold(val kind: Kind, val targetCode: Long, val since: Long, val sessionId: Int = NO_SESSION) {
    enum class Kind { GRANT, INSTALL }

    companion object {
        const val NO_SESSION = -1
    }
}

/** Thrown instead of starting a backup, restore, delete or database import while an update holds [OperationGate]. */
class UpdatePendingException : IOException("An app update is being installed")

/**
 * Keeps app updates and work that must not be killed halfway (backup, restore, delete, database import) apart. Work
 * enters with [tryEnter] and never waits; an update takes the gate with [tryHold] only when no work runs, and never
 * stops work. The hold is saved in [file], so a new process (e.g. WorkManager starting after the old one died) still
 * sees it.
 *
 * An install hold ends only on evidence: [ownedSessions] (this app's install sessions at Android; null when Android
 * cannot be asked) is empty, and this process is not creating a session for it right now. Age, a status message or an
 * abandon call alone never end it, because Android may still install (and stop the app) while a session exists. An
 * owned session without a saved hold (for example after a crash) blocks work too. A permission hold (GRANT) cannot be
 * checked at Android, so it ends after [GRANT_MAX_MS] or by [release].
 *
 * Locking: Android is asked before the short lock is taken, never under it. A change of the hold between asking and
 * deciding ([epoch]) keeps the gate closed; the next attempt asks again.
 */
class OperationGate(
    private val file: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ownedSessions: () -> Set<Int>? = { emptySet() },
    /** Work that runs outside [tryEnter], such as deletions waiting for their undo time. */
    private val busyElsewhere: () -> Boolean = { false },
) {
    private val lock = Any()
    private var active = 0
    private var loaded = false
    private var epoch = 0L

    /** The install hold (as returned by [tryHold]) this process is still creating a session for; see [handedOver]. */
    private var creating: UpdateHold? = null
    private val _hold = MutableStateFlow<UpdateHold?>(null)
    val hold: StateFlow<UpdateHold?> = _hold.asStateFlow()

    /** Ends with [close]; closing twice counts once. */
    inner class Ticket internal constructor() : AutoCloseable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (closed.compareAndSet(false, true)) synchronized(lock) { active-- }
        }
    }

    /** A ticket for one piece of work, or null while an update holds the gate (the work does not start). */
    fun tryEnter(): Ticket? {
        val seen = synchronized(lock) { epoch }
        val sessions = ownedSessions()
        return synchronized(lock) {
            if (!freeLocked(seen, sessions)) return null
            active++
            Ticket()
        }
    }

    /** Whether work runs now. */
    val busy: Boolean get() = synchronized(lock) { active > 0 } || busyElsewhere()

    /** The hold that still blocks work, after ending one that is over; null when the gate is free. */
    fun current(): UpdateHold? {
        val seen = synchronized(lock) { epoch }
        val sessions = ownedSessions()
        return synchronized(lock) { if (freeLocked(seen, sessions)) null else _hold.value ?: UNKNOWN }
    }

    /**
     * Holds the gate for an update when no work runs and no hold blocks; null otherwise ([current] tells whether an
     * update or work is the reason). An install hold also needs Android to confirm that no session of this app exists.
     * A failed save throws [UpdateException] ([UpdateProblem.STORAGE]).
     */
    fun tryHold(kind: UpdateHold.Kind, targetCode: Long): UpdateHold? {
        val seen = synchronized(lock) { epoch }
        val sessions = ownedSessions()
        return synchronized(lock) {
            if (active > 0 || busyElsewhere() || !freeLocked(seen, sessions)) return null
            if (kind == UpdateHold.Kind.INSTALL && sessions?.isEmpty() != true) return null
            val hold = UpdateHold(kind, targetCode, clock())
            save(hold)
            if (kind == UpdateHold.Kind.INSTALL) creating = hold
            hold
        }
    }

    /**
     * Records the install session of [hold] (the object [tryHold] returned), so status messages and a later process
     * can match it. Has no effect for an older hold.
     */
    fun attachSession(hold: UpdateHold, sessionId: Int): Unit = synchronized(lock) {
        val current = _hold.value
        if (creating === hold && current != null && current.kind == UpdateHold.Kind.INSTALL) save(current.copy(sessionId = sessionId))
    }

    /**
     * This process no longer creates a session for [hold] (committed, failed or cancelled). From now on the hold ends
     * only when Android reports no session of this app. Has no effect for an older hold.
     */
    fun handedOver(hold: UpdateHold): Unit = synchronized(lock) {
        if (creating === hold) {
            creating = null
            epoch++
        }
    }

    /** The saved hold as it is, without asking Android whether it is over; for matching status messages only. */
    fun saved(): UpdateHold? = synchronized(lock) {
        load()
        _hold.value
    }

    /** Ends a permission hold (the user is back in the app). An install hold is never ended this way. */
    fun releaseGrant(): Unit = synchronized(lock) {
        load()
        if (_hold.value?.kind == UpdateHold.Kind.GRANT) clearLocked()
    }

    /**
     * True when work may start. [seen] is [epoch] before [sessions] was read; a change since then keeps the gate closed.
     * Ends a hold only on evidence, and saves a hold for an owned session that has none.
     */
    private fun freeLocked(seen: Long, sessions: Set<Int>?): Boolean {
        load()
        val hold = _hold.value
        if (hold == null) {
            if (sessions.isNullOrEmpty()) return true
            if (seen == epoch) {
                try {
                    save(UpdateHold(UpdateHold.Kind.INSTALL, 0, clock(), sessions.min()))
                } catch (_: UpdateException) {
                    // Not saved: the owned session itself keeps blocking work at every check.
                }
            }
            return false
        }
        if (hold.kind == UpdateHold.Kind.GRANT) {
            val age = clock() - hold.since
            if (age in 0..GRANT_MAX_MS) return false
            clearLocked()
            return sessions.isNullOrEmpty()
        }
        if (creating != null || seen != epoch || sessions == null || sessions.isNotEmpty()) return false
        clearLocked()
        return true
    }

    private fun load() {
        if (loaded) return
        loaded = true
        if (!file.exists()) return
        _hold.value = try {
            parse(file.readLines())
        } catch (_: IOException) {
            null
        }
        // An unreadable hold is removed; Android's list of owned sessions still blocks work while an install exists.
        if (_hold.value == null) file.delete()
    }

    private fun save(hold: UpdateHold) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        try {
            file.parentFile?.mkdirs()
            tmp.writeText(listOf(VERSION, hold.kind.name, hold.targetCode, hold.since, hold.sessionId).joinToString("\n"))
            if (!tmp.renameTo(file)) throw IOException("rename failed")
        } catch (e: IOException) {
            tmp.delete()
            throw UpdateException(UpdateProblem.STORAGE, e)
        }
        _hold.value = hold
        epoch++
    }

    private fun clearLocked() {
        file.delete()
        _hold.value = null
        epoch++
    }

    companion object {
        private const val VERSION = "1"
        const val GRANT_MAX_MS = 10 * 60_000L

        /** Reported by [current] when an owned session blocks but its hold could not be saved. */
        val UNKNOWN = UpdateHold(UpdateHold.Kind.INSTALL, 0, 0)

        internal fun parse(lines: List<String>): UpdateHold? {
            if (lines.size != 5 || lines[0] != VERSION) return null
            val kind = UpdateHold.Kind.entries.firstOrNull { it.name == lines[1] } ?: return null
            val target = lines[2].toLongOrNull() ?: return null
            val since = lines[3].toLongOrNull() ?: return null
            val session = lines[4].toIntOrNull() ?: return null
            return UpdateHold(kind, target, since, session)
        }
    }
}
