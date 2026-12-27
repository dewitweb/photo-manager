// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.media

import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId

class NasTimelineTest {
    private val zone = ZoneId.of("UTC")

    private fun media(path: String, modified: String = "2026-12-01T00:00:00Z") =
        NasMedia(RemoteEntry(path, path.substringAfterLast('/'), 1, false, Instant.parse(modified)), MediaKind.IMAGE)

    private fun millis(text: String) = Instant.parse(text).toEpochMilli()

    @Test
    fun `orders a month by known date, then by file name date, newest first, and undated files last`() {
        val known = media("/p/Camera/2026/12/known.jpg")
        val named = media("/p/WhatsApp/2026/12/IMG-20261220-WA0001.jpg")
        val undatedNew = media("/p/2026/12/b.jpg", modified = "2026-12-30T00:00:00Z")
        val undatedOld = media("/p/2026/12/a.jpg", modified = "2026-12-02T00:00:00Z")
        val group = NasMonth(YearMonth.of(2026, 12), listOf(undatedOld, named, undatedNew, known))

        val ordered = NasTimeline.order(group, mapOf(known.path to millis("2026-12-25T08:00:00Z")), zone)

        assertEquals(listOf(known, named, undatedNew, undatedOld), ordered.media)
    }

    @Test
    fun `a known date in another month only sets the order inside the folder month`() {
        val moved = media("/p/Camera/2026/12/moved.jpg")
        val recent = media("/p/Camera/2026/12/IMG_20261205_120000.jpg")
        val group = NasMonth(YearMonth.of(2026, 12), listOf(recent, moved))

        val ordered = NasTimeline.order(group, mapOf(moved.path to millis("2027-01-03T00:00:00Z")), zone)

        assertEquals(YearMonth.of(2026, 12), ordered.month)
        assertEquals(listOf(moved, recent), ordered.media)
    }

    @Test
    fun `files outside a month folder use their modification time when there is no other date`() {
        val old = media("/p/loose/old.jpg", modified = "2020-01-01T00:00:00Z")
        val named = media("/p/loose/IMG_20240101_000000.jpg", modified = "2019-01-01T00:00:00Z")
        val group = NasMonth(null, listOf(old, named))

        assertEquals(listOf(named, old), NasTimeline.order(group, emptyMap(), zone).media)
    }
}
