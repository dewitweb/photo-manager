// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.backup

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class RemotePathsTest {
    @Test
    fun `normalizes base dir slashes`() {
        assertEquals("photo/Telefoon", RemotePaths.normalizeBaseDir("photo//Telefoon/"))
        assertEquals("/photo", RemotePaths.normalizeBaseDir("//photo"))
    }

    @Test
    fun `rejects blank or traversing base dir`() {
        assertThrows<IllegalArgumentException> { RemotePaths.normalizeBaseDir(" ") }
        assertThrows<IllegalArgumentException> { RemotePaths.normalizeBaseDir("/photo/../etc") }
    }

    @Test
    fun `parent of a path`() {
        assertEquals("/a/b", RemotePaths.parent("/a/b/c.jpg"))
        assertEquals("/", RemotePaths.parent("/c.jpg"))
    }

    @Test
    fun `sanitizes illegal characters and path separators`() {
        assertEquals("a_b_c_d.jpg", RemotePaths.sanitizeSegment("a/b\\c:d.jpg"))
        assertEquals("x_y.mp4", RemotePaths.sanitizeSegment("x\u0000y.mp4"))
    }

    @Test
    fun `strips trailing dots and spaces and falls back for empty names`() {
        assertEquals("photo", RemotePaths.sanitizeSegment("photo. . "))
        assertEquals("unnamed", RemotePaths.sanitizeSegment(".."))
        assertEquals("unnamed", RemotePaths.sanitizeSegment("   "))
    }

    @Test
    fun `truncates long names to 255 utf8 bytes keeping extension`() {
        val result = RemotePaths.sanitizeSegment("é".repeat(200) + ".jpg")
        assertTrue(result.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(result.endsWith(".jpg"))
    }

    @Test
    fun `resolveConflict returns path when free`() {
        assertEquals("/d/a.jpg", RemotePaths.resolveConflict("/d/a.jpg") { false })
    }

    @Test
    fun `resolveConflict appends counter before extension`() {
        val taken = setOf("/d/a.jpg", "/d/a (1).jpg")
        assertEquals("/d/a (2).jpg", RemotePaths.resolveConflict("/d/a.jpg") { it in taken })
    }

    @Test
    fun `resolveConflict handles names without extension`() {
        assertEquals("/d/README (1)", RemotePaths.resolveConflict("/d/README") { it == "/d/README" })
    }

    @Test
    fun `resolveConflict gives up eventually`() {
        assertThrows<IllegalStateException> { RemotePaths.resolveConflict("/d/a.jpg") { true } }
    }

    @Test
    fun `a conflict variant is the path itself or a name resolveConflict can give`() {
        val path = "/d/report.pdf"
        listOf(path, "/d/report (1).pdf", "/d/report (12).pdf").forEach { assertTrue(RemotePaths.isConflictVariant(path, it), it) }
        listOf(
            "/d/report (0).pdf", "/d/report (01).pdf", "/d/report (x).pdf", "/d/report ().pdf", "/d/report.pdf (1)", "/d/other (1).pdf",
            "/e/report (1).pdf", "/d/report (1).txt", "/d/report (1) (1).pdf", "/d/(1).pdf",
        ).forEach { assertTrue(!RemotePaths.isConflictVariant(path, it), it) }
        assertTrue(RemotePaths.isConflictVariant("/d/README", "/d/README (3)"))
        assertTrue(RemotePaths.isConflictVariant("/d/report (1).pdf", "/d/report (1) (1).pdf"))
    }

    private fun assertOverlap(expected: Boolean, a: String, b: String) {
        assertEquals(expected, RemotePaths.overlap(a, b), "$a | $b")
        assertEquals(expected, RemotePaths.overlap(b, a), "$b | $a")
    }

    @Test
    fun `folders overlap when equal or when one contains the other`() {
        assertOverlap(true, "/photos", "/photos")
        assertOverlap(true, "/photos", "/photos/2026/family")
        assertOverlap(true, "/photos/", "//photos//family//")
        assertOverlap(false, "/photos", "/photos2")
        assertOverlap(false, "/home/photos", "/home/family")
        assertOverlap(false, "/photos/family", "/family/photos")
    }

    @Test
    fun `folders overlap regardless of case and Unicode form`() {
        assertOverlap(true, "/Photos", "/photos/Family")
        assertOverlap(true, "/caf\u00e9", "/cafe\u0301/family")
        assertOverlap(true, "/CAF\u00c9", "/cafe\u0301")
        assertOverlap(true, "/\u03bf\u03c2", "/\u039f\u03a3")
        assertOverlap(false, "/caf\u00e9", "/cafe")
    }

    @Test
    fun `an invalid folder is never apart from another`() {
        listOf("", " ", "/", "//", "photos", "/photos/../family", "/./family", "/fam\u0000ily").forEach { assertOverlap(true, it, "/other") }
    }

    @Test
    fun `at or below a folder works in one direction only`() {
        assertTrue(RemotePaths.isAtOrBelow("/photos/Family/a.jpg", "/photos/family"))
        assertTrue(RemotePaths.isAtOrBelow("/photos/family", "/photos/family/"))
        assertTrue(!RemotePaths.isAtOrBelow("/photos/a.jpg", "/photos/family"))
        assertTrue(!RemotePaths.isAtOrBelow("/photos/family2/a.jpg", "/photos/family"))
    }
}
