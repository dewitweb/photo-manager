// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.SharedCopyState
import io.github.dewitweb.nasbackup.app.gallery.NasSessionProvider
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareFixture.Companion.data
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.SftpRemoteFs
import io.github.dewitweb.nasbackup.core.share.ShareLayout
import io.github.dewitweb.nasbackup.core.testing.TestSftpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId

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

    @Test
    fun `a photo that is only on the NAS goes from its proposal to the shared folder, also after a restart of the NAS`() = runBlocking<Unit> {
        val root = tmp.newFolder("nas")
        root.resolve("photos").mkdirs()
        val content = exifJpeg(0x9003 to "2026:12:31 23:30:00") + data(1, 1_000_000)
        val path = "/photo/2026/06/IMG-20260612-WA0001.jpg"
        val backup = root.resolve(path.drop(1)).apply { parentFile!!.mkdirs(); writeBytes(content); setLastModified(1_700_000_000_000) }
        val keys = tmp.newFolder("keys").toPath()
        var server = TestSftpServer(root.toPath(), keys)
        val scope = CoroutineScope(SupervisorJob())
        try {
            f.settings = f.settings.copy(
                addresses = listOf(NasAddress("127.0.0.1", server.port)), username = TestSftpServer.USER, password = TestSftpServer.PASSWORD,
                hostKeyFingerprint = server.fingerprint,
            )
            var connects = 0
            f.connect = { configs -> connects++; ShareFixture.BackupGuard(SftpRemoteFs.connect(configs.single())) }
            f.db.files().upsert(listOf(f.file(1, content).copy(uri = "", remotePath = path, status = BackupStatus.PHONE_GONE)))
            val sessions = NasSessionProvider({ f.settings }, scope, { configs -> { f.connect(configs) } })
            val proposer = ShareProposer(
                f.db.files(), f.copies, ShareQueue(f.copies, f.db.files(), flow { emit(f.settings) }, kick = {}),
                phone = { _, _ -> error("the phone is not asked") }, dates = { _, _ -> error("the phone is not read") },
                folders = ShareFolderLister(sessions, { f.settings }, f.nasLock), nas = SftpShareNasFiles(sessions), zone = { ZoneId.of("Europe/Amsterdam") },
            )
            val proposal = proposer.prepareFromNas(listOf(path), f.settings, ShareLayout.PER_DAY)!!
            assertEquals("2026/20261231", proposal.groups.single().let { "${it.yearFolder}/${it.folder.name}" })
            assertEquals(1, (proposer.submit(proposal) as ShareSubmission.Done).result.queued)

            // The NAS restarts while the backup is read for the copy.
            var reads = 0
            connects = 0
            val connect = f.connect
            f.connect = { configs ->
                val base = connect(configs)
                object : RemoteFs by base {
                    override fun openRead(path: String, offset: Long): InputStream = object : FilterInputStream(base.openRead(path, offset)) {
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (path.startsWith("/photo/") && ++reads == 25) {
                                val port = server.port
                                server.stop()
                                server = TestSftpServer(root.toPath(), keys, port = port)
                            }
                            return super.read(b, off, len)
                        }
                    }
                }
            }
            assertEquals(ShareRun(1, 0, 0), f.runner().run())

            assertEquals("two, and two again", 4, connects)
            val day = root.resolve("photos/2026/20261231")
            assertArrayEquals(content, day.resolve(backup.name).readBytes())
            assertEquals(listOf(backup.name), day.list()!!.toList())
            assertEquals(Instant.parse("2026-12-31T22:30:00Z").toEpochMilli(), day.resolve(backup.name).lastModified())
            assertArrayEquals(content, backup.readBytes())
            assertEquals(1_700_000_000_000, backup.lastModified())
            assertEquals(listOf(backup.name), backup.parentFile!!.list()!!.toList())
        } finally {
            scope.cancel()
            server.stop()
        }
    }
}
