// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.testing

import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.SftpConfig
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException
import java.io.Console
import java.util.Locale
import kotlin.system.exitProcess

/** The questions and texts of the program; a test can answer them. */
interface TrashTestDialog {
    fun show(line: String)

    /** Null when there is no more input. */
    fun ask(question: String): String?

    /** Never shown while typing. */
    fun askPassword(question: String): CharArray?
}

/** Asks for the connection, runs [NasTrashTest] and shows the result. Returns the exit code: 0 only for a passed test. */
class NasTrashTestProgram(
    private val dialog: TrashTestDialog,
    private val connect: (SftpConfig) -> TrashTestConnection = ::SftpTrashTestConnection,
) {
    fun run(): Int = try {
        val report = test()
        dialog.show("")
        dialog.show("----- KOPIEER VANAF HIER -----")
        report.summary().forEach(dialog::show)
        dialog.show("----- KOPIEER TOT HIER -----")
        if (report.verdict == Verdict.PASSED) PASSED else NOT_PASSED
    } catch (e: TrashTestStopped) {
        dialog.show("Gestopt. ${e.message}")
        STOPPED
    } catch (e: Exception) {
        dialog.show("Gestopt door een onverwachte fout (${e.javaClass.simpleName}).")
        STOPPED
    }

    private fun test(): TrashTestReport {
        dialog.show("Dit programma test of de app bestanden op de NAS veilig kan verplaatsen.")
        dialog.show("Het maakt een eigen nieuwe map en ruimt die na de test op. Andere bestanden blijven zoals ze zijn.")
        val host = required("Adres van de NAS: ")
        val port = ask("Poort (Enter voor 22): ").ifEmpty { "22" }.toIntOrNull()?.takeIf { it in 1..65535 }
            ?: throw TrashTestStopped("De poort moet een getal zijn van 1 tot en met 65535.")
        val user = required("Gebruikersnaam: ")
        val fingerprint = confirmedFingerprint(SftpConfig(host, port, user, password = ""))
        val password = dialog.askPassword("Wachtwoord (u ziet niets tijdens het typen): ") ?: throw noInput()
        val config = SftpConfig(host, port, user, String(password), fingerprint)
        password.fill(' ')
        // First log in, so that a wrong password is clear before the next questions.
        open(config).close()
        val folder = folder(required("Bestaande testmap in dezelfde gedeelde map als de back-up, bijvoorbeeld /home/test: "))
        val other = ask("Bestaande map op een andere schijf (Enter om over te slaan): ").ifEmpty { null }?.let(::folder)
        return NasTrashTest({ open(config) }, folder, other, show = dialog::show).run()
    }

    private fun folder(text: String) = text.trimEnd('/').ifEmpty { "/" }

    private fun ask(question: String): String = (dialog.ask(question) ?: throw noInput()).trim()

    private fun required(question: String): String =
        ask(question).ifEmpty { throw TrashTestStopped("Dit antwoord is nodig. Start het programma opnieuw.") }

    private fun noInput() = TrashTestStopped("Er kwam geen antwoord meer.")

    /** Without a fingerprint the connection always stops before the log in. */
    private fun confirmedFingerprint(config: SftpConfig): String {
        val fingerprint = try {
            connect(config).close()
            throw TrashTestStopped("De NAS gaf geen vingerafdruk.")
        } catch (e: UnknownHostKeyException) {
            e.fingerprint
        } catch (e: TrashTestStopped) {
            throw e
        } catch (e: Exception) {
            throw noConnection(e)
        }
        dialog.show("Vingerafdruk van de NAS: $fingerprint")
        dialog.show("Vergelijk deze met de vingerafdruk in de app of op de NAS.")
        if (ask("Is dit uw NAS? Typ ja om door te gaan: ").lowercase(Locale.ROOT) != "ja") {
            throw TrashTestStopped("U hebt de NAS niet bevestigd. Er is niets gedaan.")
        }
        return fingerprint
    }

    private fun open(config: SftpConfig): TrashTestConnection = try {
        connect(config)
    } catch (e: AuthenticationFailedException) {
        throw TrashTestStopped("Inloggen lukt niet. Controleer de gebruikersnaam en het wachtwoord.", e)
    } catch (e: HostKeyMismatchException) {
        throw TrashTestStopped("De NAS heeft ineens een andere vingerafdruk.", e)
    } catch (e: Exception) {
        throw noConnection(e)
    }

    private fun noConnection(cause: Exception) =
        TrashTestStopped("Geen verbinding met de NAS. Controleer het adres en de poort, en of SFTP aan staat.", cause)

    companion object {
        const val PASSED = 0
        const val STOPPED = 1
        const val NOT_PASSED = 2
    }
}

private class ConsoleDialog(private val console: Console) : TrashTestDialog {
    override fun show(line: String) {
        console.printf("%s%n", line)
    }

    override fun ask(question: String): String? = console.readLine("%s", question)

    override fun askPassword(question: String): CharArray? = console.readPassword("%s", question)
}

/** Newer Java versions also give a console without a terminal, which could show the password. */
private fun terminal(): Console? = System.console()?.takeIf { console ->
    val isTerminal = Console::class.java.methods.firstOrNull { it.name == "isTerminal" } ?: return@takeIf true
    isTerminal.invoke(console) == true
}

/**
 * Tests the NAS trash on a real NAS. Only for manual use; this is not part of the app. Run
 * `./gradlew :backup-core:nasTrashTest` first; the java command is with that task in build.gradle.kts.
 */
fun main() {
    // No message about the missing log library.
    System.setProperty("slf4j.internal.verbosity", "ERROR")
    val console = terminal()
    if (console == null) {
        println("Start dit programma in een gewone terminal. Anders is het wachtwoord zichtbaar.")
        exitProcess(NasTrashTestProgram.STOPPED)
    }
    exitProcess(NasTrashTestProgram(ConsoleDialog(console)).run())
}
