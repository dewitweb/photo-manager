// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.share

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.Locale

class ShareFolderPlannerTest {
    private val zone = ZoneId.of("Europe/Amsterdam")
    private val planner = ShareFolderPlanner(zone)
    private val koningsdag = LocalDate.of(2025, 4, 26)

    private fun named(name: String) = ShareCandidate(name, name, null)

    @Test
    fun `proposes a new folder when no folder exists for the day`() {
        assertEquals(ShareFolderProposal.New("20250426"), planner.propose(koningsdag, emptyList()))
        assertEquals(ShareFolderProposal.New("20250426"), planner.propose(koningsdag, listOf("20250425 x", "2025042")))
    }

    @Test
    fun `returns the one matching folder unchanged`() {
        assertEquals(ShareFolderProposal.Existing("20250426 koningsdag"), planner.propose(koningsdag, listOf("20250426 koningsdag")))
        assertEquals(ShareFolderProposal.Existing("20250426-feest"), planner.propose(koningsdag, listOf("20250426-feest")))
        assertEquals(ShareFolderProposal.Existing("20250426"), planner.propose(koningsdag, listOf("20250426")))
    }

    @Test
    fun `ignores existing folders with a backslash or NUL, which cannot be used on the NAS`() {
        assertEquals(ShareFolderProposal.New("20250426"), planner.propose(koningsdag, listOf("20250426 a\\b")))
        assertEquals(ShareFolderProposal.New("20250426"), planner.propose(koningsdag, listOf("20250426 a\u0000b")))
        assertEquals(
            ShareFolderProposal.Existing("20250426 normal"),
            planner.propose(koningsdag, listOf("20250426 a\\b", "20250426 normal")),
        )
    }

    @Test
    fun `lets the user choose between several matching folders, sorted`() {
        val proposal = planner.propose(koningsdag, listOf("20250426-feest", "20250426 zon", "20250426"))
        assertEquals(ShareFolderProposal.Choose(listOf("20250426", "20250426 zon", "20250426-feest")), proposal)
    }

    @Test
    fun `ignores folders whose name runs on after the eight digits`() {
        assertEquals(ShareFolderProposal.New("20250426"), planner.propose(koningsdag, listOf("20250426koningsdag")))
        assertEquals(
            ShareFolderProposal.Existing("20250426-feest"),
            planner.propose(koningsdag, listOf("20250426koningsdag", "20250426-feest")),
        )
    }

    @Test
    fun `ignores folders of other days`() {
        assertEquals(ShareFolderProposal.New("20250426"), planner.propose(koningsdag, listOf("20250427 x", "20250325 y")))
    }

    @Test
    fun `reads the date with the zone of the planner`() {
        val utc = ShareFolderPlanner(ZoneId.of("UTC"))
        val newYearsEve = Instant.parse("2026-12-31T23:30:00Z")

        assertEquals(ShareDay(LocalDate.of(2027, 1, 1), ShareDateSource.EMBEDDED), planner.dayOf(ShareCandidate("1", "a.jpg", newYearsEve)))
        assertEquals(ShareDay(LocalDate.of(2026, 12, 31), ShareDateSource.EMBEDDED), utc.dayOf(ShareCandidate("1", "a.jpg", newYearsEve)))
    }

    @Test
    fun `reads a Pixel file name at New Year in the zone of the planner`() {
        val name = "PXL_20261231_233000000.jpg"

        assertEquals(ShareDay(LocalDate.of(2027, 1, 1), ShareDateSource.FILE_NAME), planner.dayOf(named(name)))
        assertEquals(
            ShareDay(LocalDate.of(2026, 12, 31), ShareDateSource.FILE_NAME),
            ShareFolderPlanner(ZoneId.of("UTC")).dayOf(named(name)),
        )
    }

    @Test
    fun `accepts 29 February in a leap year only`() {
        val leapDay = LocalDate.of(2024, 2, 29)

        assertEquals(ShareDay(leapDay, ShareDateSource.FILE_NAME), planner.dayOf(named("IMG_20240229_120000.jpg")))
        assertNull(planner.dayOf(named("IMG_20250229_120000.jpg")))
        assertEquals(ShareFolderProposal.Existing("20240229 feest"), planner.propose(leapDay, listOf("20240228 x", "20240229 feest")))
        assertEquals("20240229", planner.folderName(leapDay, ""))
        assertEquals("2024", planner.yearFolder(leapDay))
    }

    @Test
    fun `puts an item without a known date in undated`() {
        val grouping = planner.group(listOf(named("holiday.jpg"), named("IMG_20250230_101530.jpg")))

        assertEquals(emptyList<ShareDayGroup>(), grouping.days)
        assertEquals(2, grouping.undated.size)
    }

    @Test
    fun `takes the date from the file name when no capture date is known`() {
        assertEquals(
            ShareDay(koningsdag, ShareDateSource.FILE_NAME),
            planner.dayOf(named("IMG_20250426_101530.jpg")),
        )
        assertEquals(ShareDay(koningsdag, ShareDateSource.FILE_NAME), planner.dayOf(named("IMG-20250426-WA0001.jpg")))
        assertEquals(ShareFolderProposal.New("20250426"), planner.propose(koningsdag, emptyList()))
    }

    @Test
    fun `prefers the capture date over the file name`() {
        val captured = ShareCandidate("1", "IMG_20250426_101530.jpg", Instant.parse("2025-04-25T12:00:00Z"))

        assertEquals(ShareDay(LocalDate.of(2025, 4, 25), ShareDateSource.EMBEDDED), planner.dayOf(captured))
    }

    @Test
    fun `groups days ascending, keeps item order and lists undated items apart`() {
        val a = named("IMG_20250427_100000.jpg")
        val b = named("holiday.jpg")
        val c = named("IMG_20250426_100000.jpg")
        val d = ShareCandidate("d", "d.jpg", Instant.parse("2025-04-27T08:00:00Z"))

        val grouping = planner.group(listOf(a, b, c, d))

        assertEquals(
            listOf(
                ShareDayGroup(LocalDate.of(2025, 4, 26), listOf(c)),
                ShareDayGroup(LocalDate.of(2025, 4, 27), listOf(a, d)),
            ),
            grouping.days,
        )
        assertEquals(listOf(b), grouping.undated)
    }

    @Test
    fun `returns the earliest day, or null when nothing is dated`() {
        val grouping = planner.group(listOf(named("IMG_20250427_100000.jpg"), named("IMG_20250426_100000.jpg"), named("x.jpg")))

        assertEquals(LocalDate.of(2025, 4, 26), planner.firstDay(grouping))
        assertNull(planner.firstDay(planner.group(listOf(named("x.jpg")))))
    }

    @Test
    fun `keeps the date and makes the description safe as a whole`() {
        val day = LocalDate.of(2026, 12, 31)

        assertEquals("20261231 a_b", planner.folderName(day, "a/b"))
        assertEquals("20261231 _", planner.folderName(day, "/"))
        assertEquals("20261231", planner.folderName(day, ".."))
        assertEquals("20261231", planner.folderName(day, "   "))
        assertEquals("20261231 oudejaarsavond", planner.folderName(day, "  oudejaarsavond  "))
        assertEquals("20261231 🎉 feest", planner.folderName(day, " 🎉 feest "))
    }

    @Test
    fun `limits a very long folder name to 255 UTF-8 bytes`() {
        val name = planner.folderName(LocalDate.of(2026, 12, 31), "🎉".repeat(200))

        assertTrue(name.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(name.startsWith("20261231 "))
        assertFalse(name.contains('/'))
    }

    @Test
    fun `formats dates with ASCII digits under an Arabic default locale`() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("ar-EG"))
        try {
            val day = LocalDate.of(2026, 12, 31)

            assertEquals("20261231 oudejaarsavond", planner.folderName(day, "oudejaarsavond"))
            assertEquals("2026", planner.yearFolder(day))
            assertEquals(ShareFolderProposal.New("20261231"), planner.propose(day, emptyList()))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun `pads the year folder to four digits`() {
        assertEquals("0005", planner.yearFolder(LocalDate.of(5, 1, 1)))
    }

    @Test
    fun `groups by month over a year, months ascending`() {
        val items = listOf(
            named("IMG_20261201_100000.jpg"),
            named("IMG_20260115_100000.jpg"),
            named("IMG_20260701_100000.jpg"),
            named("IMG_20260131_100000.jpg"),
        )

        val grouping = planner.groupByMonth(items)

        assertEquals(
            listOf(
                ShareMonthGroup(YearMonth.of(2026, 1), listOf(items[1], items[3])),
                ShareMonthGroup(YearMonth.of(2026, 7), listOf(items[2])),
                ShareMonthGroup(YearMonth.of(2026, 12), listOf(items[0])),
            ),
            grouping.months,
        )
        assertEquals(emptyList<ShareCandidate>(), grouping.undated)
    }

    @Test
    fun `puts an item in the month of its day in the zone of the planner`() {
        val item = ShareCandidate("1", "a.jpg", Instant.parse("2026-01-31T23:30:00Z"))

        assertEquals(
            listOf(ShareMonthGroup(YearMonth.of(2026, 2), listOf(item))),
            planner.groupByMonth(listOf(item)).months,
        )
        assertEquals(
            listOf(ShareMonthGroup(YearMonth.of(2026, 1), listOf(item))),
            ShareFolderPlanner(ZoneId.of("UTC")).groupByMonth(listOf(item)).months,
        )
    }

    @Test
    fun `keeps item order within a month and lists undated items apart`() {
        val late = named("IMG_20260320_100000.jpg")
        val early = named("IMG_20260305_100000.jpg")
        val undated = named("holiday.jpg")
        val captured = ShareCandidate("c", "c.jpg", Instant.parse("2026-03-01T08:00:00Z"))

        val grouping = planner.groupByMonth(listOf(late, undated, early, captured))

        assertEquals(listOf(ShareMonthGroup(YearMonth.of(2026, 3), listOf(late, early, captured))), grouping.months)
        assertEquals(listOf(undated), grouping.undated)
    }

    @Test
    fun `takes the month from the file name when no capture date is known`() {
        val item = named("IMG-20260315-WA0001.jpg")

        assertEquals(
            listOf(ShareMonthGroup(YearMonth.of(2026, 3), listOf(item))),
            planner.groupByMonth(listOf(item)).months,
        )
    }

    @Test
    fun `pads the month folder to two digits`() {
        assertEquals("01", planner.monthFolder(LocalDate.of(2026, 1, 5)))
        assertEquals("09", planner.monthFolder(LocalDate.of(2026, 9, 30)))
        assertEquals("12", planner.monthFolder(LocalDate.of(2026, 12, 31)))
    }
}
