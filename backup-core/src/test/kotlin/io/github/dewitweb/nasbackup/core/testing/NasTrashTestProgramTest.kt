// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.testing

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

/** The whole program with the real SFTP connection, against the embedded server. */
class NasTrashTestProgramTest {
    @TempDir
    lateinit var tmp: Path

    private lateinit var root: Path
    private lateinit var server: TestSftpServer
    private val shown = mutableListOf<String>()
    private val asked = mutableListOf<String>()

    @BeforeEach
    fun setUp() {
        root = tmp.resolve("nas").createDirectories()
        root.resolve("share/testmap").createDirectories()
        root.resolve("share/testmap/foto.jpg").writeBytes(byteArrayOf(1, 2, 3))
        root.resolve("share/#recycle").createDirectories()
        root.resolve("disk2").createDirectories()
        server = TestSftpServer(root, tmp)
    }

    @AfterEach
    fun tearDown() = server.close()

    private fun run(
        answers: List<String> = listOf("127.0.0.1", "${server.port}", TestSftpServer.USER, "ja", "/share/testmap/", "/disk2"),
        password: String = TestSftpServer.PASSWORD,
    ): Int {
        val rest = ArrayDeque(answers)
        return NasTrashTestProgram(object : TrashTestDialog {
            override fun show(line: String) {
                shown += line
            }

            override fun ask(question: String): String? = rest.removeFirstOrNull().also { asked += question }

            override fun askPassword(question: String) = password.toCharArray()
        }).run()
    }

    private fun tree() = Files.walk(root).use { paths -> paths.map { root.relativize(it).toString() }.sorted().toList() }

    @Test
    fun `passes on the embedded server, cleans up and shares nothing private`() {
        val before = tree()
        val code = run()
        val summary = shown.dropWhile { !it.startsWith("----- KOPIEER VANAF") }
        assertEquals(NasTrashTestProgram.PASSED, code, shown.joinToString("\n"))
        assertTrue("Resultaat: GESLAAGD" in summary)
        assertEquals(TrashCheck.entries.size, summary.count { it.startsWith("GOED: ") }, summary.joinToString("\n"))
        assertTrue("SFTP-versie: 3" in summary)
        assertTrue(summary.any { it.startsWith("Uitbreidingen: ") && "posix-rename@openssh.com" in it })
        for (private in listOf("127.0.0.1", "${server.port}", server.fingerprint, "testmap", "share", "disk2", TrashTestFolder.PREFIX, "/")) {
            assertFalse(summary.any { private in it }, private)
        }
        assertFalse(Regex("\\b${TestSftpServer.USER}\\b") in summary.joinToString("\n"))
        assertFalse((shown + asked).any { TestSftpServer.PASSWORD in it })
        assertEquals(before, tree())
        assertEquals(listOf<Byte>(1, 2, 3), root.resolve("share/testmap/foto.jpg").readBytes().toList())
    }

    @Test
    fun `a wrong password, folder, port, address or answer gives a plain sentence`() {
        val before = tree()
        val port = "${server.port}"
        fun stops(text: String, answers: List<String>, password: String = TestSftpServer.PASSWORD) {
            shown.clear()
            assertEquals(NasTrashTestProgram.STOPPED, run(answers, password))
            assertTrue(shown.last().startsWith("Gestopt. ") && text in shown.last(), shown.last())
        }
        stops("Inloggen lukt niet", listOf("127.0.0.1", port, TestSftpServer.USER, "ja"), password = "wrong")
        stops("bestaat niet", listOf("127.0.0.1", port, TestSftpServer.USER, "ja", "/share/none", ""))
        stops("niet bevestigd", listOf("127.0.0.1", port, TestSftpServer.USER, "j"))
        stops("De poort", listOf("127.0.0.1", "abc"))
        stops("geen antwoord meer", listOf("127.0.0.1"))
        assertEquals(before, tree())
        server.stop()
        stops("Geen verbinding", listOf("127.0.0.1", port, TestSftpServer.USER))
    }

    @Test
    fun `the question for the test folder names the shared folder of the backup`() {
        run()
        assertTrue(asked.any { "dezelfde gedeelde map als de back-up" in it }, asked.joinToString("\n"))
    }

    @Test
    fun `a move that the server refuses fails the test`() {
        server.moveStatus = 4
        assertEquals(NasTrashTestProgram.NOT_PASSED, run())
        assertTrue("Resultaat: MISLUKT" in shown)
        assertTrue(shown.any { it.startsWith("FOUT: Bestand verplaatsen") && "FAILURE" in it })
    }
}
