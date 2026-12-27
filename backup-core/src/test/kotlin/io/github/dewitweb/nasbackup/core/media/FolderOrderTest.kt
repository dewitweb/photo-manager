// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.media

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class FolderOrderTest {
    private val names = listOf("2024", "2026", "9", "Camera", "whatsApp")

    @Test
    fun `ascending puts digits first, numbers by value and letters case-insensitive`() {
        assertEquals(listOf("9", "2024", "2026", "Camera", "whatsApp"), names.sortedWith(FolderOrder.comparator(false)))
    }

    @Test
    fun `descending is the exact reverse of ascending`() {
        assertEquals(names.sortedWith(FolderOrder.comparator(false)).reversed(), names.sortedWith(FolderOrder.comparator(true)))
    }

    @Test
    fun `digits inside a name are compared by value`() {
        assertEquals(listOf("Foto 2", "Foto 10", "Foto 100"), listOf("Foto 100", "Foto 10", "Foto 2").sortedWith(FolderOrder.ASCENDING))
    }
}
