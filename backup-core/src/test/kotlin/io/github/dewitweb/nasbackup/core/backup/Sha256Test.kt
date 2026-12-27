// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.backup

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import kotlin.random.Random

class Sha256Test {
    @Test
    fun `hashes known vectors`() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", Sha256.of(ByteArray(0)))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", Sha256.of("abc".toByteArray()))
    }

    @Test
    fun `streaming hash equals one-shot hash and counts bytes across buffers`() {
        val data = Random(1).nextBytes(Sha256.BUFFER_SIZE * 3 + 5)
        val progress = mutableListOf<Long>()
        val result = Sha256.of(ByteArrayInputStream(data)) { progress += it }
        assertEquals(Sha256.of(data), result.hex)
        assertEquals(data.size.toLong(), result.bytes)
        assertEquals(data.size.toLong(), progress.last())
    }
}
