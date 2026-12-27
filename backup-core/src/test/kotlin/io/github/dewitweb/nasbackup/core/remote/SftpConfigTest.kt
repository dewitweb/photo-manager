// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.remote

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class SftpConfigTest {
    private fun config(host: String = "nas.local", port: Int = 22, user: String = "user") =
        SftpConfig(host = host, port = port, username = user, password = "hunter2")

    @Test
    fun `toString never reveals the password`() {
        val text = config().toString()
        assertFalse(text.contains("hunter2"))
        assertTrue(text.contains("password=***"))
    }

    @Test
    fun `rejects invalid host, port and username`() {
        assertThrows<IllegalArgumentException> { config(host = " ") }
        assertThrows<IllegalArgumentException> { config(port = 0) }
        assertThrows<IllegalArgumentException> { config(port = 70000) }
        assertThrows<IllegalArgumentException> { config(user = "") }
    }
}
