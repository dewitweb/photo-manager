// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.backup

import io.github.dewitweb.nasbackup.core.testing.TestFile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant
import java.time.ZoneId

class TargetStrategyTest {
    private val amsterdam = ZoneId.of("Europe/Amsterdam")

    @Test
    fun `date strategy places photo in year and month folder and keeps both on conflict`() {
        val plan = DateTargetStrategy("/photo/Telefoon", amsterdam)
            .plan(TestFile("IMG_0001.jpg", ByteArray(0), Instant.parse("2026-03-15T10:00:00Z")))
        assertEquals("/photo/Telefoon/2026/03/IMG_0001.jpg", plan.path)
        assertEquals(ConflictPolicy.KEEP_BOTH, plan.conflictPolicy)
        assertTrue(plan.dedupeByContent)
    }

    @Test
    fun `date strategy uses configured time zone at year boundary`() {
        // 23:30 UTC on 31 Dec is already 1 Jan in Amsterdam.
        val plan = DateTargetStrategy("/photo", amsterdam)
            .plan(TestFile("a.jpg", ByteArray(0), Instant.parse("2026-12-31T23:30:00Z")))
        assertEquals("/photo/2027/01/a.jpg", plan.path)
    }

    @Test
    fun `date strategy puts the category folders before year and month`() {
        val strategy = DateTargetStrategy("/photo", amsterdam)
        val at = Instant.parse("2026-03-15T10:00:00Z")
        assertEquals("/photo/Camera/2026/03/a.jpg", strategy.plan(TestFile("a.jpg", ByteArray(0), at, category = "Camera")).path)
        assertEquals(
            "/photo/WhatsApp/Video's/2026/03/v.mp4",
            strategy.plan(TestFile("v.mp4", ByteArray(0), at, category = "WhatsApp/Video's")).path,
        )
        assertEquals("/photo/a_b/2026/03/x.jpg", strategy.plan(TestFile("x.jpg", ByteArray(0), at, category = "/a:b//")).path)
        assertEquals("/photo/2026/03/x.jpg", strategy.plan(TestFile("x.jpg", ByteArray(0), at, category = " ")).path)
    }

    @Test
    fun `regression - category cannot escape the base directory`() {
        val plan = DateTargetStrategy("/photo", amsterdam)
            .plan(TestFile("x.jpg", ByteArray(0), Instant.parse("2026-03-15T10:00:00Z"), category = "../../etc"))
        assertTrue(plan.path.startsWith("/photo/"), plan.path)
        assertFalse(plan.path.contains("/../"), plan.path)
    }

    @Test
    fun `category of a NAS path is the first folder below the base directory unless it is a year`() {
        assertEquals("Camera", DateTargetStrategy.categoryOf("/photo/Telefoon", "/photo/Telefoon/Camera/2026/03/a.jpg"))
        assertEquals("WhatsApp", DateTargetStrategy.categoryOf("/photo/Telefoon/", "/photo/Telefoon/WhatsApp/Video's/2026/03/v.mp4"))
        assertEquals(null, DateTargetStrategy.categoryOf("/photo/Telefoon", "/photo/Telefoon/2026/03/a.jpg"))
        assertEquals(null, DateTargetStrategy.categoryOf("/photo/Telefoon", "/photo/Telefoon/a.jpg"))
        assertEquals(null, DateTargetStrategy.categoryOf("/photo/Telefoon", "/photo/TelefoonOud/Camera/2026/03/a.jpg"))
        assertEquals(null, DateTargetStrategy.categoryOf("/photo/Telefoon", "/other/Camera/2026/03/a.jpg"))
    }

    @Test
    fun `date strategy sanitizes the file name`() {
        val plan = DateTargetStrategy("/photo", amsterdam)
            .plan(TestFile("a:b.jpg", ByteArray(0), Instant.parse("2026-03-15T10:00:00Z")))
        assertEquals("/photo/2026/03/a_b.jpg", plan.path)
    }

    @Test
    fun `mirror strategy keeps relative folder structure and keeps both on conflict`() {
        val plan = MirrorTargetStrategy("/backup/Telefoon", "WhatsApp")
            .plan(TestFile("doc.pdf", ByteArray(0), relativePath = "Media/WhatsApp Documents/doc.pdf"))
        assertEquals("/backup/Telefoon/WhatsApp/Media/WhatsApp Documents/doc.pdf", plan.path)
        assertEquals(ConflictPolicy.KEEP_BOTH, plan.conflictPolicy)
        assertFalse(plan.dedupeByContent)
    }

    @Test
    fun `mirror strategy sanitizes every segment and marks changed names with a hash`() {
        val plan = MirrorTargetStrategy("/backup", "Down:loads")
            .plan(TestFile("x", ByteArray(0), relativePath = "ok/b*.txt"))
        assertTrue(Regex("""/backup/Down_loads~[0-9a-f]{8}/ok/b_~[0-9a-f]{8}\.txt""").matches(plan.path), plan.path)
    }

    @Test
    fun `regression - mirror strategy never maps different local names to the same NAS path`() {
        val strategy = MirrorTargetStrategy("/backup", "Docs")
        val names = listOf("a_b.txt", "a:b.txt", "a?b.txt", "report", "report.", "report ", "x".repeat(300) + "1.txt", "x".repeat(300) + "2.txt")
        val paths = names.map { strategy.plan(TestFile(it, ByteArray(0), relativePath = it)).path }
        assertEquals(names.size, paths.toSet().size, paths.toString())
        paths.forEach { p -> assertTrue(p.substringAfterLast('/').toByteArray().size <= 255) }
        assertEquals("/backup/Docs/a_b.txt", paths[0], "names that need no change stay as they are")
    }

    @Test
    fun `regression - mirror strategy rejects path traversal`() {
        val strategy = MirrorTargetStrategy("/backup", "Docs")
        assertThrows<IllegalArgumentException> { strategy.plan(TestFile("x", ByteArray(0), relativePath = "../../etc/passwd")) }
        assertThrows<IllegalArgumentException> { strategy.plan(TestFile("x", ByteArray(0), relativePath = "")) }
    }
}
