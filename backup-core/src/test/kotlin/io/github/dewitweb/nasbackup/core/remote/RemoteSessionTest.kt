// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.remote

import io.github.dewitweb.nasbackup.core.testing.FakeNas
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteSessionTest {
    private val nas = FakeNas()

    private fun TestScope.session(connect: () -> RemoteFs = nas::connect) =
        RemoteSession(connect, backgroundScope, idleTimeoutMillis = 1_000, io = StandardTestDispatcher(testScheduler))

    @Test
    fun `reuses one connection for consecutive operations`() = runTest {
        nas.put("/a.jpg", byteArrayOf(1))
        val session = session()
        repeat(3) { assertEquals(1L, session.use { it.stat("/a.jpg")!!.size }) }
        assertEquals(1, nas.connects)
    }

    @Test
    fun `regression - a dropped connection is replaced transparently`() = runTest {
        nas.put("/a.jpg", byteArrayOf(1))
        val session = session()
        session.use { it.close() }

        assertEquals(1L, session.use { it.stat("/a.jpg")!!.size })
        assertEquals(2, nas.connects)
    }

    @Test
    fun `closes the connection after being idle and reconnects on the next use`() = runTest {
        val session = session()
        session.use { it.stat("/") }
        advanceTimeBy(500)
        session.use { it.stat("/") }
        assertEquals(1, nas.connects)

        advanceTimeBy(1_001)
        runCurrent()
        session.use { it.stat("/") }
        assertEquals(2, nas.connects)
    }

    @Test
    fun `regression - a missing file on a healthy connection is reported without reconnecting`() = runTest {
        val session = session()
        session.use { it.stat("/") }
        val error = runCatching { session.use { it.openRead("/missing.jpg").use { s -> s.read() } } }.exceptionOrNull()
        assertEquals(true, error is java.io.IOException)
        assertEquals(1, nas.connects)
    }

    @Test
    fun `login problems are not retried`() = runTest {
        var attempts = 0
        val session = session { attempts++; throw AuthenticationFailedException("wrong password") }
        val error = runCatching { session.use { } }.exceptionOrNull()
        assertEquals(AuthenticationFailedException::class.java, error?.javaClass)
        assertEquals(1, attempts)
    }
}
