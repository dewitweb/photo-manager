// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import io.github.dewitweb.nasbackup.core.share.ShareLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class ShareProposalTest {
    private val zone = ZoneId.of("Europe/Amsterdam")
    private val eve = LocalDate.of(2026, 12, 31)

    private fun photo(key: String, day: LocalDate?, suggestion: Instant? = null) = SharePhoto(
        key, "content://$key", "$key.jpg", 1, 1, "a".repeat(64),
        day?.let { ShareDate(it, it.atTime(20, 0).atZone(zone).toInstant(), ShareDateOrigin.FILE) }, suggestion,
    )

    private fun proposal(vararg photos: SharePhoto, folders: List<String> = emptyList(), layout: ShareLayout = ShareLayout.PER_DAY) = ShareProposal(
        ShareTarget("h", "/photos"), layout, zone, photos.toList(), years = mapOf("2026" to YearFolders.Known(folders)),
    )

    private fun ShareProposal.folder() = groups.single().folder

    @Test
    fun `a found folder is proposed and the user can describe another one`() {
        val found = proposal(photo("a", eve), folders = listOf("20261231 party", "20261230 x"))
        assertEquals(ShareFolder.Existing("20261231 party"), found.folder())
        assertTrue(found.isComplete)

        val described = found.withNewFolder(eve, "fireworks")
        assertEquals(ShareFolder.New("20261231 fireworks", "fireworks"), described.folder())
        assertEquals(ShareFolder.Existing("20261231 party"), described.withExistingFolder(eve, "20261231 party").folder())
        assertEquals(ShareFolder.Existing("20261231 party"), described.withNewFolder(eve, " Party ").folder())
    }

    @Test
    fun `with two matching folders the user must choose one of them`() {
        val two = proposal(photo("a", eve), folders = listOf("20261231 b", "20261231-a"))
        assertEquals(ShareFolder.Choose, two.folder())
        assertEquals(listOf("20261231 b", "20261231-a"), two.groups.single().existing)
        assertFalse(two.isComplete)
        assertNull(two.toItems())

        assertSame(two, two.withExistingFolder(eve, "20261230 other"))
        assertSame(two, two.withExistingFolder(eve.minusDays(1), "20261231 b"))
        assertEquals("20261231-a", two.withExistingFolder(eve, "20261231-a").toItems()!!.single().folder)
    }

    @Test
    fun `a description never points to another folder`() {
        val new = proposal(photo("a", eve))
        val names = mapOf(
            "" to "20261231", "   " to "20261231", ".." to "20261231", "../../photo" to "20261231 .._.._photo", "a/b" to "20261231 a_b",
            "  New   Year. " to "20261231 New   Year", "party \uD83C\uDF86" to "20261231 party \uD83C\uDF86",
        )
        for ((description, name) in names) assertEquals(ShareFolder.New(name, description), new.withNewFolder(eve, description).folder())
        val long = new.withNewFolder(eve, "\uD83C\uDF86".repeat(200)).folder().name!!
        assertTrue(long.toByteArray().size <= 255 && long.endsWith("\uD83C\uDF86"))
    }

    @Test
    fun `a photo without a date needs a day or a confirmed suggestion`() {
        val suggested = Instant.parse("2026-12-30T23:30:00Z")
        val open = proposal(photo("a", null, suggested), photo("b", null), photo("c", eve))
        assertEquals(listOf("a", "b"), open.undated.map { it.key })
        assertFalse(open.isComplete)

        val confirmed = open.withSuggestion(setOf("a", "b", "c"))
        assertEquals(listOf("b"), confirmed.undated.map { it.key })
        assertEquals(ShareDate(eve, suggested, ShareDateOrigin.USER), confirmed.photos[0].date)

        val picked = confirmed.withDay(setOf("b"), LocalDate.of(2026, 12, 25))
        assertTrue(picked.isComplete)
        assertEquals(listOf("20261231", "20261225", "20261231"), picked.toItems()!!.map { it.folder })
        assertEquals(Instant.parse("2026-12-25T11:00:00Z").toEpochMilli(), picked.toItems()!![1].capturedAt)
        assertEquals("a day the user picked can be changed", eve, picked.withDay(setOf("b"), eve).photos[1].date!!.day)
        assertEquals(suggested, picked.withDay(setOf("a"), eve.minusDays(9)).withDay(setOf("a"), eve).photos[0].date!!.at)
        assertTrue(open.without(setOf("a", "b")).isComplete)
    }

    @Test
    fun `one folder for everything has the first day and keeps the time of each photo`() {
        val days = proposal(photo("a", LocalDate.of(2027, 1, 1)), photo("b", eve), folders = listOf("20261231 trip"))
        assertEquals(listOf("2026", "2027"), days.groups.map { it.yearFolder })
        assertEquals(setOf("2027"), days.yearsToList)
        assertEquals(ShareFolder.Unknown(ShareListProblem.NOT_LISTED), days.groups[1].folder)

        val one = days.inOneFolder(true)
        assertTrue(one.isComplete)
        assertEquals(listOf("2026/20261231 trip", "2026/20261231 trip"), one.toItems()!!.map { "${it.yearFolder}/${it.folder}" })
        assertEquals(days.photos.map { it.date!!.at.toEpochMilli() }, one.toItems()!!.map { it.capturedAt })

        // The description stays when an earlier photo gets its day.
        val more = one.withNewFolder(eve, "winter").copy(photos = one.photos + photo("c", null)).withDay(setOf("c"), eve.minusDays(1))
        assertEquals(ShareFolder.New("20261230 winter", "winter"), more.folder())
        assertEquals(2, one.inOneFolder(false).groups.size)
    }

    @Test
    fun `the month layout has fixed folders and asks nothing of the NAS`() {
        val months = proposal(photo("a", LocalDate.of(2027, 1, 1)), photo("b", eve), photo("c", eve.minusDays(9)), layout = ShareLayout.PER_MONTH)
            .copy(years = emptyMap())
        assertEquals(listOf("2026" to ShareFolder.Month("12"), "2027" to ShareFolder.Month("01")), months.groups.map { it.yearFolder to it.folder })
        assertTrue(months.isComplete && months.yearsToList.isEmpty())
        assertSame(months, months.inOneFolder(true))
        assertSame(months, months.withNewFolder(LocalDate.of(2026, 12, 1), "x"))
        assertEquals(listOf("01", "12", "12"), months.toItems()!!.map { it.folder })
    }

    @Test
    fun `picks stay when the folders are listed again, a folder that is gone is proposed no more`() {
        val picked = proposal(photo("a", eve), folders = listOf("20261231 a", "20261231 b")).withExistingFolder(eve, "20261231 b")
        val failed = picked.withYears(mapOf("2026" to YearFolders.Unknown(ShareListProblem.BUSY)))
        assertEquals(ShareFolder.Unknown(ShareListProblem.BUSY), failed.folder())
        assertFalse(failed.isComplete)
        assertEquals(ShareFolder.Existing("20261231 b"), failed.withYears(picked.years).folder())
        assertEquals(ShareFolder.Existing("20261231 a"), failed.withYears(mapOf("2026" to YearFolders.Known(listOf("20261231 a")))).folder())
    }

    @Test
    fun `nothing to share is not complete`() = assertFalse(proposal().isComplete)

    @Test
    fun `a day the user picks goes before the date in the file and its own day gives that back`() {
        val found = proposal(photo("a", eve), photo("b", eve))
        val moved = found.withDay(setOf("a"), LocalDate.of(2026, 12, 25))
        assertEquals(ShareDate(LocalDate.of(2026, 12, 25), Instant.parse("2026-12-25T11:00:00Z"), ShareDateOrigin.USER), moved.photos[0].date)
        assertEquals(listOf("20261225", "20261231"), moved.toItems()!!.map { it.folder })
        assertEquals(moved, moved.withSuggestion(setOf("a", "b")))
        assertEquals(found, moved.withDay(setOf("a"), eve))
    }

    private fun known(names: List<String> = emptyList(), links: List<String> = emptyList(), waiting: List<String> = emptyList()) =
        mapOf("2026" to YearFolders.Known(names, links, waiting))

    @Test
    fun `a folder that waiting copies will use is proposed and marked`() {
        val waiting = proposal(photo("a", eve)).withYears(known(waiting = listOf("20261231 party", "20261230 x")))
        assertEquals(ShareFolder.Existing("20261231 party", waiting = true), waiting.folder())
        assertEquals(emptyList<String>() to listOf("20261231 party"), waiting.groups.single().existing to waiting.groups.single().waiting)
        assertEquals(ShareFolder.Existing("20261231 party"), waiting.withYears(known(listOf("20261231 party"), waiting = listOf("20261231 party"))).folder())
        val both = waiting.withYears(known(listOf("20261231"), waiting = listOf("20261231 party")))
        assertEquals(ShareFolder.Choose to listOf("20261231", "20261231 party"), both.folder() to both.groups.single().options)
    }

    @Test
    fun `a link for the day is told and never leads to a second folder by itself`() {
        val linked = proposal(photo("a", eve)).withYears(known(listOf("20261231 b"), links = listOf("20261231", "20261230"), waiting = listOf("20261231")))
        assertEquals(ShareFolder.Linked to listOf("20261231"), linked.folder() to linked.groups.single().links)
        assertFalse(linked.isComplete)
        assertEquals("the link itself", ShareFolder.Linked, linked.withNewFolder(eve, "").folder())
        assertSame(linked, linked.withExistingFolder(eve, "20261231"))
        assertEquals(ShareFolder.New("20261231 c", "c"), linked.withNewFolder(eve, "c").folder())
        assertEquals(ShareFolder.Existing("20261231 b"), linked.withExistingFolder(eve, "20261231 b").folder())
    }
}
