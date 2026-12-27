// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.remote

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.InputStream
import java.io.OutputStream

class FallbackConnectorTest {
    private val home = SftpConfig(host = "192.168.1.10", username = "u", password = "p")
    private val away = SftpConfig(host = "nas.example.org", port = 2222, username = "u", password = "p")
    private val tried = mutableListOf<String>()

    private object DummyFs : RemoteFs {
        override fun stat(path: String) = null
        override fun list(path: String) = emptyList<RemoteEntry>()
        override fun mkdirs(path: String) = Unit
        override fun openWrite(path: String, offset: Long): OutputStream = OutputStream.nullOutputStream()
        override fun openRead(path: String, offset: Long): InputStream = InputStream.nullInputStream()
        override fun rename(from: String, to: String) = Unit
        override fun delete(path: String) = Unit
        override fun close() = Unit
    }

    private fun connector(behaviour: (SftpConfig) -> RemoteFs) = FallbackConnector(listOf(home, away)) {
        tried += it.host
        behaviour(it)
    }

    @Test
    fun `uses the first reachable address`() {
        assertSame(DummyFs, connector { DummyFs }.connect())
        assertEquals(listOf("192.168.1.10"), tried)
    }

    @Test
    fun `falls back to the next address when unreachable`() {
        val c = connector { if (it == home) throw RemoteFsException("timeout") else DummyFs }
        assertSame(DummyFs, c.connect())
        assertEquals(listOf("192.168.1.10", "nas.example.org"), tried)
        assertEquals(away, c.lastSuccessful)
    }

    @Test
    fun `tries the last successful address first next time`() {
        var homeReachable = false
        val c = connector { if (it == home && !homeReachable) throw RemoteFsException("timeout") else DummyFs }
        c.connect()
        tried.clear()
        homeReachable = true
        c.connect()
        assertEquals(listOf("nas.example.org"), tried)
    }

    @Test
    fun `reports all addresses when none is reachable`() {
        val e = assertThrows<NasUnreachableException> { connector { throw RemoteFsException("timeout ${it.host}") }.connect() }
        assertEquals(2, e.suppressed.size)
        assert(e.message!!.contains("192.168.1.10:22") && e.message!!.contains("nas.example.org:2222"))
    }

    @Test
    fun `regression - authentication failure is not retried on other addresses`() {
        assertThrows<AuthenticationFailedException> { connector { throw AuthenticationFailedException("bad password") }.connect() }
        assertEquals(listOf("192.168.1.10"), tried)
    }

    @Test
    fun `regression - host key mismatch is not retried on other addresses`() {
        assertThrows<HostKeyMismatchException> { connector { throw HostKeyMismatchException("a", "b") }.connect() }
        assertEquals(listOf("192.168.1.10"), tried)
    }

    @Test
    fun `requires at least one endpoint`() {
        assertThrows<IllegalArgumentException> { FallbackConnector(emptyList()) }
    }
}
