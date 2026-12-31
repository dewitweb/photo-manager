// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.io

import io.github.dewitweb.nasbackup.core.testing.OldAndroidInputStream
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.io.IOException

class InputStreamsTest {
    private val data = ByteArray(5_000) { (it % 251).toByte() }

    private fun input() = OldAndroidInputStream(ByteArrayInputStream(data))

    @Test
    fun `reads on until there is enough or the stream ends`() {
        val input = input()
        assertArrayEquals(data.copyOf(3_500), input.readUpTo(3_500))
        assertArrayEquals(data.copyOfRange(3_500, 5_000), input.readUpTo(3_500))
        assertEquals(0, input.readUpTo(3_500).size)
        assertArrayEquals(data, input().readExactly(5_000))
        assertNull(input().readExactly(5_001))
    }

    @Test
    fun `regression - never asks for much at once, as sshj then reads far ahead`() {
        val asked = mutableListOf<Int>()
        val large = ByteArray(256 * 1024) { (it % 251).toByte() }
        val input = object : ByteArrayInputStream(large) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                asked += len
                return super.read(b, off, len)
            }
        }
        assertArrayEquals(large, input.readUpTo(large.size))
        assertEquals(8 * 1024, asked.max())
    }

    @Test
    fun `skips on until the place is reached, also when skip does nothing, and tells when the stream is shorter`() {
        val input = input()
        input.skipExactly(4_999)
        assertEquals(data.last(), input.read().toByte())
        val stuck = object : ByteArrayInputStream(data) {
            override fun skip(n: Long) = 0L
        }
        stuck.skipExactly(10)
        assertEquals(data[10], stuck.read().toByte())
        assertThrows<IOException> { input().skipExactly(5_001) }
    }
}
