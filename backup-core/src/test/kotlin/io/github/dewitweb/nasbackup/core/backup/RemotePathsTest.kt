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
}
