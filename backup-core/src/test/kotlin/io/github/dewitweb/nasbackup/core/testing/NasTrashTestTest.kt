// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.testing

import io.github.dewitweb.nasbackup.core.remote.ChangeRefusedException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.testing.FakeNas.Change
import io.github.dewitweb.nasbackup.core.testing.FakeNas.Fault
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant

class NasTrashTestTest {
    private val folder = "/home/mijnmap"
    private val nas = FakeNas().apply {
        now = Instant.ofEpochSecond(1_000)
        put("$folder/foto.jpg", byteArrayOf(1, 2, 3))
        put("$folder/.photo-manager-trash-test-van-iemand-anders/x.bin", byteArrayOf(4))
        put("/disk2/map/y.jpg", byteArrayOf(5))
    }
    private val shown = mutableListOf<String>()

    /** [bare] is the rename of the server itself. */
    private inner class Connection(
        override val fs: RemoteFs = nas.connect(),
        private val bare: (RemoteFs, String, String) -> Unit = { fs, from, to -> fs.moveFile(from, to) },
    ) : TrashTestConnection {
        override val server = ServerFacts("FakeNas", 3, listOf("posix-rename@openssh.com"))
        override fun rawMove(from: String, to: String) = bare(fs, from, to)
    }

    private fun run(other: String? = null, connect: () -> TrashTestConnection = { Connection() }) =
        NasTrashTest(connect, folder, other, pause = { nas.now = nas.now!!.plusSeconds(3) }, show = { shown += it }).run()

    private fun contents() = nas.files.mapValues { it.value.toList() } to nas.dirs.toSet()

    private fun TrashTestReport.result(check: TrashCheck) = outcomes.getValue(check).result

    /** What a connection does after a successful request, for a NAS with its own recycle bin. */
    private fun recycling(moves: Boolean) = Connection(object : RemoteFs by nas.connect() {
        private val real = nas.connect()
        private fun keep(path: String) = nas.put("/home/#recycle" + path.removePrefix("/home"), nas.files.getValue(path))

        override fun moveFile(from: String, to: String) {
            val old = nas.files[from]
            real.moveFile(from, to)
            if (moves && old != null) nas.put("/home/#recycle" + from.removePrefix("/home"), old)
        }

        override fun removeFile(path: String) {
            keep(path)
            real.removeFile(path)
        }
    })

    @Test
    fun `a good server passes and everything else stays untouched`() {
        val before = contents()
        val report = run()
        assertEquals(Verdict.PASSED, report.verdict, report.summary().joinToString("\n"))
        assertEquals(CheckResult.NOT_TESTED, report.result(TrashCheck.OTHER_DISK))
        assertTrue("verandert de tijd van de map." in report.outcomes.getValue(TrashCheck.FOLDER_TIME).fact)
        assertEquals(before, contents())
    }

    @Test
    fun `a server that overwrites is never passed`() {
        val before = contents()
        val report = run {
            Connection(bare = { fs, from, to ->
                if (to in nas.files) nas.files[to] = nas.files.remove(from)!! else fs.moveFile(from, to)
            })
        }
        assertEquals(CheckResult.BAD, report.result(TrashCheck.EXISTING_FILE))
        assertEquals(setOf(Harm.OVERWRITTEN), report.harms)
        assertEquals(Verdict.FAILED, report.verdict)
        assertEquals(before, contents())
    }

    @Test
    fun `a server that loses the file is never passed`() {
        val report = run { Connection(bare = { _, from, _ -> nas.files.remove(from); throw RemoteFsException("failed") }) }
        assertEquals(setOf(Harm.LOST), report.harms)
        assertEquals(Verdict.FAILED, report.verdict)
    }

    @Test
    fun `a server that moves the file into the existing folder is never passed`() {
        val before = contents()
        val report = run {
            Connection(bare = { fs, from, to ->
                fs.moveFile(from, if (to in nas.dirs) "$to/${from.substringAfterLast('/')}" else to)
            })
        }
        assertEquals(CheckResult.BAD, report.result(TrashCheck.EXISTING_FOLDER))
        assertEquals(before, contents())
    }

    @Test
    fun `an old name in the recycle bin after a move is never passed`() {
        val report = run { recycling(moves = true) }
        assertEquals(setOf(Harm.IN_RECYCLE_BIN), report.harms)
        assertEquals(Verdict.FAILED, report.verdict)
        assertTrue(nas.files.keys.any { it.startsWith("/home/#recycle/") }, "the recycle bin is left alone")
        assertTrue(shown.any { "prullenbak van de NAS bevat nu" in it })
    }

    @Test
    fun `only removed files in the recycle bin is fine`() {
        val report = run { recycling(moves = false) }
        assertEquals(Verdict.PASSED, report.verdict, report.summary().joinToString("\n"))
        assertTrue("komt in de prullenbak" in report.outcomes.getValue(TrashCheck.RECYCLE_AFTER_REMOVE).fact)
    }

    @Test
    fun `a recycle bin that cannot be read gives no pass`() {
        nas.dirs += "/home/#recycle"
        nas.unreadable += "/home/#recycle"
        val report = run()
        assertEquals(CheckResult.NOT_TESTED, report.result(TrashCheck.RECYCLE_AFTER_MOVE))
        assertEquals(Verdict.INCOMPLETE, report.verdict)
    }

    @Test
    fun `the other disk may refuse or move, and both folders are cleaned up`() {
        val before = contents()
        assertEquals(CheckResult.GOOD, run("/disk2/map").result(TrashCheck.OTHER_DISK))
        assertEquals(before, contents())
        val refused = run("/disk2/map") {
            val real = nas.connect()
            Connection(object : RemoteFs by real {
                override fun moveFile(from: String, to: String) =
                    if (to.startsWith("/disk2/")) throw RemoteFsException("other disk") else real.moveFile(from, to)
            })
        }
        assertEquals(CheckResult.GOOD, refused.result(TrashCheck.OTHER_DISK))
        assertTrue(refused.outcomes.getValue(TrashCheck.OTHER_DISK).fact.startsWith("Geweigerd"))
        assertEquals(Verdict.PASSED, refused.verdict)
        assertEquals(before, contents())
    }

    @Test
    fun `a missing or unsafe test folder stops before anything is made`() {
        val before = contents()
        for (path in listOf("/home/none", "$folder/foto.jpg", "/", "relative", "/home/../home")) {
            assertThrows<TrashTestStopped> { NasTrashTest({ Connection() }, path).run() }
            assertThrows<TrashTestStopped> { NasTrashTest({ Connection() }, folder, path).run() }
        }
        assertEquals(before, contents())
    }

    @Test
    fun `a lost connection gives no pass, and a new connection cleans up`() {
        for (fault in listOf(Fault.LOST_BEFORE, Fault.LOST_AFTER)) {
            val before = contents()
            nas.faults[Change.MOVE_FILE] = fault
            val report = run()
            assertEquals(Verdict.INCOMPLETE, report.verdict)
            assertEquals(CheckResult.NOT_TESTED, report.result(TrashCheck.EXISTING_FILE))
            assertEquals(before, contents())
        }
    }

    @Test
    fun `a failure while preparing still cleans up`() {
        val before = contents()
        nas.faults[Change.MAKE_DIR] = Fault.LOST_AFTER
        assertThrows<TrashTestStopped> { run() }
        assertEquals(before, contents())
    }

    @Test
    fun `what somebody else puts in the folder stays, and only the screen names the folder`() {
        val report = run {
            val real = nas.connect()
            Connection(object : RemoteFs by real {
                override fun makeDir(path: String) {
                    real.makeDir(path)
                    if (path.endsWith("/naar")) nas.put("$path/vreemd.jpg", byteArrayOf(9))
                }
            })
        }
        val foreign = nas.files.keys.single { it.endsWith("/vreemd.jpg") }
        assertArrayEquals(byteArrayOf(9), nas.files[foreign])
        val left = report.left.single()
        assertTrue(foreign.startsWith("$left/"))
        assertTrue(shown.any { it.startsWith("Niet helemaal opgeruimd") && left in it })
        assertTrue("Testbestanden opgeruimd: nee" in report.summary())
        assertFalse(report.summary().any { left in it || "mijnmap" in it })
    }

    @Test
    fun `no recycle bin found gives NIET GETEST with a line, and still passes`() {
        val report = run()
        assertEquals(CheckResult.NOT_TESTED, report.result(TrashCheck.RECYCLE_AFTER_MOVE))
        assertEquals(Verdict.PASSED, report.verdict, report.summary().joinToString("\n"))
        assertTrue(TrashTestReport.NO_RECYCLE_BIN in report.summary())
    }

    @Test
    fun `a folder in or under a recycle or system folder is refused before anything is connected`() {
        for (trash in listOf("#recycle", ".recycle", "@eaDir", ".photo-manager-trash")) nas.put("/home/$trash/x/a.bin", byteArrayOf(1))
        val before = contents()
        var opened = 0
        val connect = { opened++; Connection() }
        for (path in listOf("/home/#recycle/x", "/home/.Recycle", "/home/@EADIR/x", "/home/.photo-manager-trash/x")) {
            val error = assertThrows<TrashTestStopped> { NasTrashTest(connect, path).run() }
            assertTrue("niet in of onder" in error.message, error.message)
            assertThrows<TrashTestStopped> { NasTrashTest(connect, folder, path).run() }
        }
        assertEquals(0, opened)
        assertEquals(before, contents())
    }

    @Test
    fun `a refused test folder on the other disk is not tested, and nothing is left`() {
        val before = contents()
        val report = run("/disk2/map") {
            val real = nas.connect()
            Connection(object : RemoteFs by real {
                override fun makeDir(path: String) {
                    if (path.startsWith("/disk2/")) throw ChangeRefusedException("other disk")
                    real.makeDir(path)
                }
            })
        }
        assertEquals(CheckResult.NOT_TESTED, report.result(TrashCheck.OTHER_DISK))
        assertTrue(report.outcomes.getValue(TrashCheck.OTHER_DISK).fact.startsWith("Geen testmap"))
        assertEquals(Verdict.PASSED, report.verdict, report.summary().joinToString("\n"))
        assertEquals(before, contents())
    }

    @Test
    fun `an empty folder that stays after removal is never passed`() {
        val report = run {
            val real = nas.connect()
            Connection(object : RemoteFs by real {
                override fun removeEmptyDir(path: String) {
                    if (!path.endsWith("/leeg")) real.removeEmptyDir(path)
                }
            })
        }
        assertEquals(CheckResult.BAD, report.result(TrashCheck.FULL_DIR))
        assertEquals(Verdict.FAILED, report.verdict)
    }

    @Test
    fun `a normal move that fails is not passed`() {
        val report = run {
            Connection(object : RemoteFs by nas.connect() {
                override fun moveFile(from: String, to: String) = throw ChangeRefusedException("no")
            })
        }
        assertEquals(CheckResult.BAD, report.result(TrashCheck.MOVE))
        assertEquals(CheckResult.NOT_TESTED, report.result(TrashCheck.MOVE_BACK))
        assertEquals(Verdict.FAILED, report.verdict)
    }
}
