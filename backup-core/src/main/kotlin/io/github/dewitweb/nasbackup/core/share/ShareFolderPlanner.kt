// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.share

import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.media.FileNameDates
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/** [capturedAt] is the capture date read from the file itself (EXIF or video metadata), else null. Never pass a stored date (index or MediaStore DATE_TAKEN): that can be a modified time or the first day of a month folder. */
data class ShareCandidate(val id: String, val name: String, val capturedAt: Instant?)

enum class ShareDateSource { EMBEDDED, FILE_NAME }

data class ShareDay(val date: LocalDate, val source: ShareDateSource)

sealed interface ShareFolderProposal {
    /** No folder for that day yet; [name] is yyyyMMdd. */
    data class New(val name: String) : ShareFolderProposal

    /** Exactly one matching folder; [name] is returned unchanged. */
    data class Existing(val name: String) : ShareFolderProposal

    /** More than one matching folder, sorted; the user chooses. */
    data class Choose(val names: List<String>) : ShareFolderProposal
}

data class ShareDayGroup(val date: LocalDate, val items: List<ShareCandidate>)

data class ShareGrouping(val days: List<ShareDayGroup>, val undated: List<ShareCandidate>)

/** Layout of the shared folders: one folder per day, or one folder per month (`<year>/<MM>`). */
enum class ShareLayout { PER_DAY, PER_MONTH }

data class ShareMonthGroup(val month: YearMonth, val items: List<ShareCandidate>)

data class ShareMonthGrouping(val months: List<ShareMonthGroup>, val undated: List<ShareCandidate>)

class ShareFolderPlanner(private val zone: ZoneId) {

    /** Day of [item]: the capture date in [zone] when known, else the date in its file name, else null. */
    fun dayOf(item: ShareCandidate): ShareDay? {
        item.capturedAt?.let { return ShareDay(it.atZone(zone).toLocalDate(), ShareDateSource.EMBEDDED) }
        val fromName = FileNameDates.parse(item.name, zone) ?: return null
        return ShareDay(Instant.ofEpochMilli(fromName).atZone(zone).toLocalDate(), ShareDateSource.FILE_NAME)
    }

    /** Groups [items] per day, days ascending and item order kept; items without a day are returned as undated. */
    fun group(items: List<ShareCandidate>): ShareGrouping {
        val byDay = sortedMapOf<LocalDate, MutableList<ShareCandidate>>()
        val undated = mutableListOf<ShareCandidate>()
        for (item in items) {
            val day = dayOf(item)
            if (day == null) undated += item else byDay.getOrPut(day.date) { mutableListOf() } += item
        }
        return ShareGrouping(byDay.map { (date, dayItems) -> ShareDayGroup(date, dayItems) }, undated)
    }

    /** Groups [items] per month, months ascending and item order kept; items without a day are returned as undated. */
    fun groupByMonth(items: List<ShareCandidate>): ShareMonthGrouping {
        val byMonth = sortedMapOf<YearMonth, MutableList<ShareCandidate>>()
        val undated = mutableListOf<ShareCandidate>()
        for (item in items) {
            val day = dayOf(item)
            if (day == null) undated += item else byMonth.getOrPut(YearMonth.from(day.date)) { mutableListOf() } += item
        }
        return ShareMonthGrouping(byMonth.map { (month, monthItems) -> ShareMonthGroup(month, monthItems) }, undated)
    }

    /** Folder proposal for [day]; [existingFolders] are the plain names in the year folder of that day. */
    fun propose(day: LocalDate, existingFolders: List<String>): ShareFolderProposal {
        val prefix = compactDate(day)
        val matches = existingFolders
            .filter { it.none { c -> c == '\\' || c == '\u0000' } }
            .filter { it.startsWith(prefix) && (it.length == DATE_LENGTH || it[DATE_LENGTH] == ' ' || it[DATE_LENGTH] == '-') }
            .distinct()
            .sorted()
        return when (matches.size) {
            0 -> ShareFolderProposal.New(prefix)
            1 -> ShareFolderProposal.Existing(matches.single())
            else -> ShareFolderProposal.Choose(matches)
        }
    }

    /** Date of the earliest day in [grouping], or null when no item has a date. */
    fun firstDay(grouping: ShareGrouping): LocalDate? = grouping.days.minOfOrNull { it.date }

    fun yearFolder(day: LocalDate): String = day.year.toString().padStart(4, '0')

    /** Month folder for [day], two digits from "01" to "12". */
    fun monthFolder(day: LocalDate): String = day.monthValue.toString().padStart(2, '0')

    /** Full folder name: yyyyMMdd, plus the trimmed [description] made safe as one segment as a whole. */
    fun folderName(day: LocalDate, description: String): String {
        val date = compactDate(day)
        val text = description.trim()
        return if (text.isEmpty()) date else RemotePaths.sanitizeSegment("$date $text")
    }

    private fun compactDate(day: LocalDate): String =
        yearFolder(day) + day.monthValue.toString().padStart(2, '0') + day.dayOfMonth.toString().padStart(2, '0')

    private companion object {
        const val DATE_LENGTH = 8
    }
}
