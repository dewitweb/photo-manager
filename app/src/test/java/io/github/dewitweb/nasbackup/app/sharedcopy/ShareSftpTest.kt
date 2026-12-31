// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.SharedCopyState
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareFixture.Companion.data
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.SftpRemoteFs
import io.github.dewitweb.nasbackup.core.testing.TestSftpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.FilterOutputStream
import java.io.OutputStream

/** [ShareRunner] with real connections to an embedded SFTP server. */
@RunWith(AndroidJUnit4::class)
class ShareSftpTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val f = ShareFixture()

    @After
    fun tearDown() = f.db.close()

    @Test
    fun `copies, keeps other content with the same name and goes on after a lost connection`() = runBlocking<Unit> {
        val root = tmp.newFolder("nas")
        val day = root.resolve("photos/2026/20261231").apply { mkdirs() }
        val keys = tmp.newFolder("keys").toPath()
        var server = TestSftpServer(root.toPath(), keys)
        try {
            f.settings = f.settings.copy(
                addresses = listOf(NasAddress("127.0.0.1", server.port)), username = TestSftpServer.USER, password = TestSftpServer.PASSWORD,
                hostKeyFingerprint = server.fingerprint,
            )
            f.host = f.settings.shareTarget()!!.host
            var connects = 0
            f.connect = { configs -> connects++; SftpRemoteFs.connect(configs.single()) }

            val first = f.approved(1)
            assertEquals(ShareRun(1, 0, 0), f.runner().run())
            assertArrayEquals(first, day.resolve("1.jpg").readBytes())
            assertEquals(ShareFixture.CAPTURED / 1000, day.resolve("1.jpg").lastModified() / 1000)

            val second = f.approved(2, name = "1.jpg")
            assertEquals(ShareRun(1, 0, 0), f.runner().run())
            assertArrayEquals(first, day.resolve("1.jpg").readBytes())
            assertArrayEquals(second, day.resolve("1 (1).jpg").readBytes())

            // The NAS restarts in the middle of the upload.
            val third = f.approved(3, data(3, 1_000_000))
            var writes = 0
            connects = 0
            f.connect = { configs ->
                connects++
                val base = SftpRemoteFs.connect(configs.single())
                object : RemoteFs by base {
                    override fun openWrite(path: String, offset: Long): OutputStream = object : FilterOutputStream(base.openWrite(path, offset)) {
                        override fun write(b: ByteArray, off: Int, len: Int) {
                            if (++writes == 5) {
                                val port = server.port
                                server.stop()
                                server = TestSftpServer(root.toPath(), keys, port = port)
                            }
                            out.write(b, off, len)
                        }
                    }
                }
            }
            assertEquals(ShareRun(1, 0, 0), f.runner().run())
            assertEquals(2, connects)
            assertEquals(SharedCopyState.DONE, f.state(3))
            assertArrayEquals(third, day.resolve("3.jpg").readBytes())
            assertEquals(setOf("1.jpg", "1 (1).jpg", "3.jpg"), day.list()!!.toSet())
        } finally {
            server.stop()
        }
    }
}
