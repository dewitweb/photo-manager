// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.remote.SftpRemoteFs
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import io.github.dewitweb.nasbackup.core.testing.TestSftpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.OutputStream

class ConnectionTesterTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val home = NasAddress("192.168.1.10")
    private val away = NasAddress("nas.example.org", 2222)
    private val settings = NasSettings(
        addresses = listOf(home, away),
        username = "user",
        password = "secret",
        hostKeyFingerprint = "SHA256:x",
        photoBaseDir = "/photo/Phone",
    )
    private val nas = FakeNas()

    @Test
    fun `ok via the first reachable address and leaves no probe file behind`() {
        val tried = mutableListOf<String>()
        val result = ConnectionTester { cfg ->
            tried += cfg.host
            if (cfg.host == home.host) throw RemoteFsException("timeout") else nas.connect()
        }.test(settings)

        assertEquals(ConnectionTestResult.Ok(away, emptyList()), result)
        assertEquals(listOf(home.host, away.host), tried)
        assertTrue(nas.dirs.contains("/photo/Phone"))
        assertTrue(nas.files.isEmpty())
    }

    @Test
    fun `reports folders that cannot be written`() {
        val readOnly = {
            val inner = nas.connect()
            object : RemoteFs by inner {
                override fun openWrite(path: String, offset: Long): OutputStream =
                    if (path.startsWith("/photo")) throw RemoteFsException("permission denied") else inner.openWrite(path, offset)
            }
        }
        val result = ConnectionTester { readOnly() }.test(settings.copy(folderBaseDir = "/homes/user/Phone"))
        assertEquals(ConnectionTestResult.Ok(home, listOf("/photo/Phone")), result)
    }

    @Test
    fun `regression - backup folders with dot segments are reported as not writable instead of ending the test with an error`() {
        val result = ConnectionTester { nas.connect() }.test(settings.copy(photoBaseDir = "/homes/../x", folderBaseDir = "/a/./b"))
        assertEquals(ConnectionTestResult.Ok(home, listOf("/homes/../x", "/a/./b")), result)
        assertEquals(setOf("/"), nas.dirs)
    }

    @Test
    fun `host key and password problems stop immediately`() {
        assertEquals(
            ConnectionTestResult.HostKeyChanged(home, "SHA256:x", "SHA256:y"),
            ConnectionTester { throw HostKeyMismatchException("SHA256:x", "SHA256:y") }.test(settings),
        )
        assertEquals(ConnectionTestResult.WrongPassword, ConnectionTester { throw AuthenticationFailedException("no") }.test(settings))
    }

    @Test
    fun `unreachable lists an error per address`() {
        val result = ConnectionTester { throw RemoteFsException("timeout ${it.host}") }.test(settings) as ConnectionTestResult.Unreachable
        assertEquals(listOf(home, away), result.errors.map { it.first })
    }

    @Test
    fun `first connection to a real SFTP server shows its fingerprint, which then works when confirmed`() {
        val root = tmp.newFolder("nas").toPath()
        TestSftpServer(root, tmp.root.toPath()).use { server ->
            val local = settings.copy(
                addresses = listOf(NasAddress("127.0.0.1", server.port)),
                username = TestSftpServer.USER,
                password = TestSftpServer.PASSWORD,
                hostKeyFingerprint = null,
            )
            val tester = ConnectionTester(SftpRemoteFs::connect)

            val first = tester.test(local) as ConnectionTestResult.UnknownHostKey
            assertEquals(server.fingerprint, first.fingerprint)

            val confirmed = tester.test(local.copy(hostKeyFingerprint = first.fingerprint))
            assertEquals(ConnectionTestResult.Ok(NasAddress("127.0.0.1", server.port), emptyList()), confirmed)
            assertTrue(root.resolve("photo/Phone").toFile().isDirectory)
        }
    }
}
