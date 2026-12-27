// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.media

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

class FileNameDatesTest {
    private val zone = ZoneId.of("Europe/Amsterdam")

    private fun local(text: String) = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `reads camera, screenshot and signal names in local time`() {
        assertEquals(local("2026-12-27T10:15:30"), FileNameDates.parse("IMG_20261227_101530.jpg", zone))
        assertEquals(local("2026-12-27T10:15:30"), FileNameDates.parse("VID_20261227_101530 (1).mp4", zone))
        assertEquals(local("2026-12-27T10:15:30"), FileNameDates.parse("Screenshot_20261227-101530.png", zone))
        assertEquals(local("2026-12-27T10:15:30"), FileNameDates.parse("Screenshot_2026-12-27-10-15-30-123_com.app.jpg", zone))
        assertEquals(local("2026-12-27T10:15:30.123"), FileNameDates.parse("signal-2026-12-27-10-15-30-123.jpg", zone))
        assertEquals(local("2026-12-27T10:15:30"), FileNameDates.parse("signal-2026-12-27-10-15-30.jpg", zone))
    }

    @Test
    fun `reads Pixel names as UTC`() {
        assertEquals(Instant.parse("2026-12-27T23:15:30.456Z").toEpochMilli(), FileNameDates.parse("PXL_20261227_231530456.NIGHT.jpg", zone))
    }

    @Test
    fun `reads WhatsApp names as the start of the day`() {
        assertEquals(local("2026-12-27T00:00:00"), FileNameDates.parse("IMG-20261227-WA0003.jpg", zone))
        assertEquals(local("2026-12-27T00:00:00"), FileNameDates.parse("VID-20261227-WA0012.mp4", zone))
    }

    @Test
    fun `invalid dates and unknown names give no date`() {
        assertNull(FileNameDates.parse("IMG_20261345_101530.jpg", zone))
        assertNull(FileNameDates.parse("IMG_20260230_101530.jpg", zone))
        assertNull(FileNameDates.parse("IMG_20261227_256000.jpg", zone))
        assertNull(FileNameDates.parse("IMG-20261227.jpg", zone))
        assertNull(FileNameDates.parse("holiday.jpg", zone))
        assertNull(FileNameDates.parse("copy of IMG_20261227_101530.jpg", zone))
    }

    @Test
    fun `reads the month of a year and month folder as its first day in local time`() {
        assertEquals(local("2026-03-01T00:00:00"), FileNameDates.parseMonthFolder("/photo/Phone/WhatsApp/2026/03/holiday.jpg", zone))
        assertNull(FileNameDates.parseMonthFolder("/photo/Phone/WhatsApp/2026/13/holiday.jpg", zone))
        assertNull(FileNameDates.parseMonthFolder("/photo/Phone/Other/holiday.jpg", zone))
        assertNull(FileNameDates.parseMonthFolder("/photo/2026/03/sub/holiday.jpg", zone))
    }
}
