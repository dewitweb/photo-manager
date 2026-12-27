package io.github.dewitweb.nasbackup.core.backup

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant
import java.time.ZoneId

class PathPlannerTest {
    private val amsterdam = ZoneId.of("Europe/Amsterdam")
    private val planner = PathPlanner("/photo/Telefoon", amsterdam)

    @Test
    fun `places file in year and month folder`() {
        val path = planner.pathFor(Instant.parse("2026-03-15T10:00:00Z"), "IMG_0001.jpg")
        assertEquals("/photo/Telefoon/2026/03/IMG_0001.jpg", path)
    }

    @Test
    fun `uses configured time zone at month boundary`() {
        // 23:30 UTC on 31 Dec is already 1 Jan in Amsterdam.
        val path = planner.pathFor(Instant.parse("2026-12-31T23:30:00Z"), "a.jpg")
        assertEquals("/photo/Telefoon/2027/01/a.jpg", path)
    }

    @Test
    fun `normalizes base dir slashes`() {
        val p = PathPlanner("photo//Telefoon/", amsterdam)
        assertEquals("photo/Telefoon/2026/03", p.directoryFor(Instant.parse("2026-03-15T10:00:00Z")))
    }

    @Test
    fun `rejects blank or traversing base dir`() {
        assertThrows<IllegalArgumentException> { PathPlanner(" ", amsterdam) }
        assertThrows<IllegalArgumentException> { PathPlanner("/photo/../etc", amsterdam) }
    }

    @Test
    fun `sanitizes illegal characters and path separators`() {
        assertEquals("a_b_c_d.jpg", PathPlanner.sanitizeFileName("a/b\\c:d.jpg"))
        assertEquals("x_y.mp4", PathPlanner.sanitizeFileName("x\u0000y.mp4"))
    }

    @Test
    fun `strips trailing dots and spaces and falls back for empty names`() {
        assertEquals("photo", PathPlanner.sanitizeFileName("photo. . "))
        assertEquals("unnamed", PathPlanner.sanitizeFileName(".."))
        assertEquals("unnamed", PathPlanner.sanitizeFileName("   "))
    }

    @Test
    fun `truncates long names to 255 utf8 bytes keeping extension`() {
        val long = "é".repeat(200) + ".jpg"
        val result = PathPlanner.sanitizeFileName(long)
        assertTrue(result.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(result.endsWith(".jpg"))
    }

    @Test
    fun `resolveConflict returns path when free`() {
        assertEquals("/d/a.jpg", planner.resolveConflict("/d/a.jpg") { false })
    }

    @Test
    fun `resolveConflict appends counter before extension`() {
        val taken = setOf("/d/a.jpg", "/d/a (1).jpg")
        assertEquals("/d/a (2).jpg", planner.resolveConflict("/d/a.jpg") { it in taken })
    }

    @Test
    fun `resolveConflict handles names without extension`() {
        assertEquals("/d/README (1)", planner.resolveConflict("/d/README") { it == "/d/README" })
    }

    @Test
    fun `resolveConflict gives up eventually`() {
        assertThrows<IllegalStateException> { planner.resolveConflict("/d/a.jpg") { true } }
    }
}
