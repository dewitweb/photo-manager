// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.trash

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.time.Instant

class TrashExpiryTest {
    private val expiry = TrashExpiry(60)
    private val phone0 = Instant.parse("2027-01-01T10:00:00Z")

    // The clock of the NAS is an hour off: the two clocks are never compared with each other.
    private val nas0 = Instant.parse("2027-01-01T11:00:00Z")
    private val term = Duration.ofDays(60)
    private val day = Duration.ofHours(24)
    private val second = Duration.ofSeconds(1)

    private val record = TrashRecord("id", "/p", "/p/a.jpg", "a.jpg", 1, Instant.EPOCH, "hash", TrashState.TRASHED)
    private val fresh = TrashTerm(record, autoRemove = true, trashedAt = phone0, nasTrashedAt = nas0)
    private val marked = fresh.copy(dueAt = phone0 + term, nasDueAt = nas0 + term)

    private fun after(phone: Duration, nas: Duration? = phone) = TrashClocks(phone0 + phone, nas?.let { nas0 + it })

    @Test
    fun `due exactly at the end of the term by both clocks, and not a second earlier`() {
        assertEquals(TrashDue.WAIT, expiry.decide(fresh, after(Duration.ZERO)))
        assertEquals(TrashDue.MARK, expiry.decide(fresh, after(term)))
        assertEquals(TrashDue.WAIT, expiry.decide(fresh, after(term - second)))
        assertEquals(TrashDue.WAIT, expiry.decide(fresh, after(term, term - second)))
        assertEquals(TrashDue.WAIT, expiry.decide(fresh, after(term - second, term)))
    }

    @Test
    fun `removed only a full day after the mark by both clocks`() {
        assertEquals(TrashDue.WAIT, expiry.decide(marked, after(term)))
        assertEquals(TrashDue.REMOVE, expiry.decide(marked, after(term + day)))
        assertEquals(TrashDue.WAIT, expiry.decide(marked, after(term + day - second, term + day)))
        assertEquals(TrashDue.WAIT, expiry.decide(marked, after(term + day, term + day - second)))
    }

    @Test
    fun `a file is never marked and removed in the same round, however old it is`() {
        val years = after(Duration.ofDays(5000))
        assertEquals(TrashDue.MARK, expiry.decide(fresh, years))
        val now = fresh.copy(dueAt = years.phone, nasDueAt = years.nas)
        assertEquals(TrashDue.WAIT, expiry.decide(now, years))
    }

    @Test
    fun `one clock that is ahead removes nothing`() {
        val years = Duration.ofDays(5000)
        assertEquals(TrashDue.WAIT, expiry.decide(fresh, after(years, day)))
        assertEquals(TrashDue.WAIT, expiry.decide(fresh, after(day, years)))
    }

    @Test
    fun `a clock that went back waits`() {
        for (now in listOf(after(day.negated(), term + day), after(term + day, day.negated()), after(day.negated()))) {
            assertEquals(TrashDue.WAIT, expiry.decide(fresh, now))
            assertEquals(TrashDue.CLEAR_MARK, expiry.decide(marked, now))
        }
        // Still over the term, but the mark is now in the future.
        val late = marked.copy(dueAt = phone0 + term.multipliedBy(9), nasDueAt = nas0 + term.multipliedBy(9))
        assertEquals(TrashDue.WAIT, expiry.decide(late, after(term + day)))
    }

    @Test
    fun `no time of the NAS, then or now, means wait`() {
        val late = Duration.ofDays(5000)
        for (file in listOf(fresh, marked)) {
            assertEquals(TrashDue.WAIT, expiry.decide(file, after(late, null)))
            assertEquals(TrashDue.WAIT, expiry.decide(file.copy(nasTrashedAt = null), after(late)))
        }
    }

    @Test
    fun `both clocks behind and then put right still gives a day of notice`() {
        val jump = Duration.ofDays(4000)
        assertEquals(TrashDue.MARK, expiry.decide(fresh, after(jump)))
        val noticed = fresh.copy(dueAt = phone0 + jump, nasDueAt = nas0 + jump)
        assertEquals(TrashDue.WAIT, expiry.decide(noticed, after(jump + day - second)))
        assertEquals(TrashDue.REMOVE, expiry.decide(noticed, after(jump + day)))
    }

    @Test
    fun `a mark from before the term is over, or half a mark, does not count`() {
        val now = after(term + day.multipliedBy(5))
        assertEquals(TrashDue.MARK, expiry.decide(marked.copy(dueAt = phone0 + day), now))
        assertEquals(TrashDue.MARK, expiry.decide(marked.copy(nasDueAt = nas0 + day), now))
        assertEquals(TrashDue.MARK, expiry.decide(marked.copy(dueAt = null), now))
        assertEquals(TrashDue.MARK, expiry.decide(marked.copy(nasDueAt = null), now))
    }

    @Test
    fun `more days clear the mark and fewer days mark first`() {
        val now = after(term + day)
        assertEquals(TrashDue.CLEAR_MARK, TrashExpiry(90).decide(marked, now))
        assertEquals(TrashDue.MARK, TrashExpiry(7).decide(fresh, after(Duration.ofDays(8))))
    }

    @Test
    fun `a file without a hash, without permission or not in the trash is never due`() {
        val now = after(Duration.ofDays(5000))
        assertEquals(TrashDue.REMOVE, expiry.decide(marked, now))
        assertEquals(TrashDue.WAIT, expiry.decide(marked.copy(autoRemove = false), now))
        assertEquals(TrashDue.WAIT, expiry.decide(marked.copy(record = record.copy(sha256 = null)), now))
        for (state in TrashState.entries - TrashState.TRASHED) {
            assertEquals(TrashDue.WAIT, expiry.decide(marked.copy(record = record.copy(state = state)), now), "$state")
        }
    }

    @Test
    fun `the plan is oldest first and leaves out what waits`() {
        val older = marked.copy(record = record.copy(id = "older"), trashedAt = phone0 - day)
        val waiting = fresh.copy(trashedAt = phone0 + term)
        assertEquals(
            listOf(older to TrashDue.REMOVE, fresh to TrashDue.MARK),
            expiry.plan(listOf(waiting, fresh, older), after(term + day)),
        )
    }

    @Test
    fun `the number of days has limits`() {
        for (days in listOf(-1, 0, 3651)) assertThrows<IllegalArgumentException> { TrashExpiry(days) }
        TrashExpiry(1)
        TrashExpiry(3650)
    }
}
