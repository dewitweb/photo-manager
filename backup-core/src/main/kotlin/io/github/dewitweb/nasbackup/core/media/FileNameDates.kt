// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.media

import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset

/** Capture dates that cameras and apps put in file names, for NAS files without a known capture date. */
object FileNameDates {
    private val CAMERA = Regex("""^(?:IMG|VID)_(\d{4})(\d{2})(\d{2})_(\d{2})(\d{2})(\d{2})""")

    // Pixel camera names hold UTC, not local time (Google Pixel community: the Camera app names files by UTC).
    private val PIXEL = Regex("""^PXL_(\d{4})(\d{2})(\d{2})_(\d{2})(\d{2})(\d{2})(\d{3})""")
    private val SCREENSHOT = Regex("""^Screenshot_(\d{4})(\d{2})(\d{2})-(\d{2})(\d{2})(\d{2})""")
    private val SCREENSHOT_DASHED = Regex("""^Screenshot_(\d{4})-(\d{2})-(\d{2})-(\d{2})-(\d{2})-(\d{2})""")
    private val WHATSAPP = Regex("""^(?:IMG|VID)-(\d{4})(\d{2})(\d{2})-WA\d+""")
    private val SIGNAL = Regex("""^signal-(\d{4})-(\d{2})-(\d{2})-(\d{2})-(\d{2})-(\d{2})(?:-(\d{3}))?""")
    private val MONTH_FOLDER = Regex("""/(\d{4})/(\d{2})/[^/]+$""")

    /** Epoch millis of the date in [name], read in [zone] unless the format is UTC; null when there is no valid date. */
    fun parse(name: String, zone: ZoneId): Long? {
        PIXEL.find(name)?.let { return it.toMillis(ZoneOffset.UTC) }
        for (pattern in listOf(CAMERA, SCREENSHOT, SCREENSHOT_DASHED, WHATSAPP, SIGNAL)) {
            pattern.find(name)?.let { return it.toMillis(zone) }
        }
        return null
    }

    /** Start of the month (in [zone]) of a NAS file in a `.../yyyy/MM/<name>` folder; null when [path] has no such folder. */
    fun parseMonthFolder(path: String, zone: ZoneId): Long? {
        val match = MONTH_FOLDER.find(path) ?: return null
        val (year, month) = match.destructured
        return try {
            YearMonth.of(year.toInt(), month.toInt()).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        } catch (_: DateTimeException) {
            null
        }
    }

    /** Groups: year, month, day, then optionally hour, minute, second and milliseconds. */
    private fun MatchResult.toMillis(zone: ZoneId): Long? {
        val n = groupValues.drop(1).map { it.toIntOrNull() ?: 0 }
        return try {
            LocalDateTime.of(n[0], n[1], n[2], n.getOrElse(3) { 0 }, n.getOrElse(4) { 0 }, n.getOrElse(5) { 0 }, n.getOrElse(6) { 0 } * 1_000_000)
                .atZone(zone).toInstant().toEpochMilli()
        } catch (_: DateTimeException) {
            null
        }
    }
}
