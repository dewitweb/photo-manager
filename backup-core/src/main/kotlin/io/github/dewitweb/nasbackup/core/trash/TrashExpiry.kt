// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.trash

import java.time.Duration
import java.time.Instant

/**
 * What the decision about one file in the trash needs. The `nas` times come from the clock of the NAS, the others from the phone.
 * [dueAt] and [nasDueAt] tell when the app marked the file as due. [autoRemove] is false for a file that only the user may remove.
 */
data class TrashTerm(
    val record: TrashRecord,
    val autoRemove: Boolean,
    val trashedAt: Instant,
    val nasTrashedAt: Instant?,
    val dueAt: Instant? = null,
    val nasDueAt: Instant? = null,
)

/** Both clocks now. Without a time of the NAS nothing is due. */
data class TrashClocks(val phone: Instant, val nas: Instant?)

enum class TrashDue {
    /** Nothing to do now. */
    WAIT,

    /** The term is over: store both times now as the mark. This round must not remove the file. */
    MARK,

    /** Marked, but the term is not over: take the mark away, so that the file gets a full day of notice later. */
    CLEAR_MARK,

    /** Marked at least a day ago and still due: may be verified and removed. */
    REMOVE,
}

/** Decides which files in the trash are due after [keepDays] days. Pure; each clock is only compared with itself. */
class TrashExpiry(keepDays: Int) {
    init {
        require(keepDays in KEEP_DAYS) { "keepDays must be in $KEEP_DAYS" }
    }

    private val term = Duration.ofDays(keepDays.toLong())

    fun decide(file: TrashTerm, now: TrashClocks): TrashDue {
        if (!file.autoRemove || file.record.state != TrashState.TRASHED || file.record.sha256 == null) return TrashDue.WAIT
        val nasNow = now.nas ?: return TrashDue.WAIT
        val nasTrashedAt = file.nasTrashedAt ?: return TrashDue.WAIT
        fun over(phone: Instant, nas: Instant) = passed(file.trashedAt, phone, term) && passed(nasTrashedAt, nas, term)

        val marked = file.dueAt != null || file.nasDueAt != null
        if (!over(now.phone, nasNow)) return if (marked) TrashDue.CLEAR_MARK else TrashDue.WAIT
        // A mark counts only when the term was already over at that moment, also with the number of days of now.
        if (file.dueAt == null || file.nasDueAt == null || !over(file.dueAt, file.nasDueAt)) return TrashDue.MARK
        val noticed = passed(file.dueAt, now.phone, NOTICE) && passed(file.nasDueAt, nasNow, NOTICE)
        return if (noticed) TrashDue.REMOVE else TrashDue.WAIT
    }

    /** The files that need something now, oldest first. */
    fun plan(files: Collection<TrashTerm>, now: TrashClocks): List<Pair<TrashTerm, TrashDue>> =
        files.sortedBy { it.trashedAt }.map { it to decide(it, now) }.filter { it.second != TrashDue.WAIT }

    private fun passed(since: Instant, now: Instant, time: Duration) = Duration.between(since, now) >= time

    companion object {
        val KEEP_DAYS = 1..3650
        private val NOTICE: Duration = Duration.ofHours(24)
    }
}
