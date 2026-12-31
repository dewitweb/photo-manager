// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import io.github.dewitweb.nasbackup.core.backup.ProtectedRemoteFs
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.remote.RemoteNode
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
import io.github.dewitweb.nasbackup.core.remote.SftpRemoteFs
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import io.github.dewitweb.nasbackup.core.testing.TestSftpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.OutputStream
import java.nio.file.Files
import java.time.Instant

class ConnectionTesterTest {
    /** Fails the test at any change at or below [dir]; an [AssertionError] is not taken as an error of the NAS. */
    private class ReadOnlyBelow(private val dir: String, private val inner: RemoteFs) : RemoteFs by inner {
        private fun check(path: String) {
            if (ProtectedRemoteFs.atOrUnder(path, dir)) throw AssertionError("The test changed $path")
        }

        override fun mkdirs(path: String) = check(path).let { inner.mkdirs(path) }

        override fun openWrite(path: String, offset: Long): OutputStream = check(path).let { inner.openWrite(path, offset) }

        override fun rename(from: String, to: String) {
            check(from)
            check(to)
            inner.rename(from, to)
        }

        override fun delete(path: String) = check(path).let { inner.delete(path) }

        override fun removeFile(path: String) = check(path).let { inner.removeFile(path) }

        override fun setModifiedAt(path: String, instant: Instant) = check(path).let { inner.setModifiedAt(path, instant) }
    }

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

    @Test
    fun `the shared folder is checked apart from the login and nothing is written there`() {
        val root = tmp.newFolder("nas").toPath()
        Files.createDirectories(root.resolve("photos/2026"))
        Files.createDirectories(root.resolve("empty"))
        Files.write(root.resolve("file"), byteArrayOf(1))
        Files.createSymbolicLink(root.resolve("link"), root.resolve("photos"))
        TestSftpServer(root, tmp.root.toPath()).use { server ->
            val address = NasAddress("127.0.0.1", server.port)
            val local = settings.copy(
                addresses = listOf(address), username = TestSftpServer.USER, password = TestSftpServer.PASSWORD, hostKeyFingerprint = server.fingerprint,
            )
            mapOf(
                "//photos/" to SharedDirCheck("/photos", SharedDirState.FOUND),
                "/empty" to SharedDirCheck("/empty", SharedDirState.EMPTY),
                "/missing/photos" to SharedDirCheck("/missing/photos", SharedDirState.MISSING),
                "/file" to SharedDirCheck("/file", SharedDirState.NOT_A_FOLDER),
                "/file/photos" to SharedDirCheck("/file/photos", SharedDirState.NOT_A_FOLDER),
                "/link" to SharedDirCheck("/link", SharedDirState.LINK),
                "/link/2026" to SharedDirCheck("/link/2026", SharedDirState.LINK),
                "" to null,
            ).forEach { (dir, check) ->
                val tester = ConnectionTester { config -> SftpRemoteFs.connect(config).let { if (check == null) it else ReadOnlyBelow(check.dir, it) } }
                assertEquals(dir, ConnectionTestResult.Ok(address, emptyList(), check), tester.test(local.copy(sharedDir = dir)))
            }
        }
        assertEquals(setOf("photos", "empty", "file", "link", "photo"), root.toFile().list()?.toSet())
        assertEquals(listOf("2026"), root.resolve("photos").toFile().list()?.toList())
        assertEquals(emptyList<String>(), root.resolve("empty").toFile().list()?.toList())
    }

    @Test
    fun `a shared folder that cannot be read is reported and the login stays good`() {
        nas.connect().use { it.mkdirs("/photos") }
        nas.unreadable += "/photos"
        val connect = {
            val inner = nas.connect()
            object : RemoteFs by inner {
                override fun lstat(path: String) = inner.stat(path)?.let { RemoteNode(RemoteNodeType.DIRECTORY, null, null) }
            }
        }
        assertEquals(
            ConnectionTestResult.Ok(home, emptyList(), SharedDirCheck("/photos", SharedDirState.UNREADABLE)),
            ConnectionTester { connect() }.test(settings.copy(sharedDir = "/photos")),
        )
    }
}
