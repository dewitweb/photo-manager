// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.testing

import io.github.dewitweb.nasbackup.core.backup.ProtectedRemoteFs
import io.github.dewitweb.nasbackup.core.backup.RemotePaths

/** The test cannot start or go on; [message] is a plain sentence for the user. */
class TrashTestStopped(override val message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Checks on a real server whether a file can be moved safely, for the trash on the NAS (docs/nas-trash-design.md, step 1).
 * It works only inside one new folder in the existing [folder], and one in [otherDisk] when given, and removes only what
 * it made there. Of everything else it only reads folder names in recycle bins.
 */
class NasTrashTest(
    private val connect: () -> TrashTestConnection,
    private val folder: String,
    private val otherDisk: String? = null,
    private val pause: () -> Unit = { Thread.sleep(2_100) },
    private val show: (String) -> Unit = {},
) {
    private val outcomes = mutableMapOf<TrashCheck, CheckOutcome>()
    private var stopped = false

    fun run(): TrashTestReport {
        listOfNotNull(folder, otherDisk).forEach(::requirePlainPath)
        connect().use { first ->
            listOfNotNull(folder, otherDisk).forEach { requireFolder(first, it) }
            return connect().use { second -> run(first, second) }
        }
    }

    private fun requirePlainPath(path: String) {
        if (path == "/" || !ProtectedRemoteFs.plainAbsolutePath(path)) {
            throw TrashTestStopped("Geef een volledige map op de NAS, die met / begint. De hoofdmap / zelf kan niet.")
        }
        if (path.split('/').any { it.lowercase() in PROTECTED_FOLDERS }) {
            throw TrashTestStopped("Kies een map die niet in of onder #recycle, .recycle, @eaDir of .photo-manager-trash ligt.")
        }
    }

    private fun requireFolder(connection: TrashTestConnection, path: String) {
        val entry = try {
            connection.fs.stat(path)
        } catch (e: Exception) {
            throw TrashTestStopped("De map $path is niet te lezen (${replyOf(e)}).", e)
        }
        if (entry?.isDirectory != true) throw TrashTestStopped("De map $path bestaat niet op de NAS. Er is niets gemaakt.")
    }

    private fun run(first: TrashTestConnection, second: TrashTestConnection): TrashTestReport {
        val work = TrashTestFolder(folder)
        val other = otherDisk?.let(::TrashTestFolder)
        val folders = listOfNotNull(work, other)
        folders.forEach { show("De test werkt alleen in deze nieuwe map: ${it.root}") }
        val checks = TrashTestChecks(first, second, work, RecycleBinSearch(first.fs, folder), pause)
        val left: List<String>
        try {
            try {
                work.create(first.fs)
                checks.prepare()
            } catch (e: Exception) {
                throw TrashTestStopped("De NAS laat geen testbestand maken in de testmap (${replyOf(e)}).", e)
            }
            runChecks(checks, other) { listOf(first, second).forEach { it.fs.lstat(work.root) } }
        } finally {
            left = cleanUp(first, folders)
            left.forEach { show("Niet helemaal opgeruimd. Kijk zelf naar deze map: $it") }
        }
        if (checks.leavesRecycledFiles) {
            show("De prullenbak van de NAS bevat nu kleine testbestanden. Dit programma laat die staan; u kunt ze zelf verwijderen.")
        }
        // In the order of the report; the recycle bin check after a move only ends later.
        return TrashTestReport(TrashCheck.entries.associateWith { outcomes.getValue(it) }, first.server, left)
    }

    private fun runChecks(checks: TrashTestChecks, other: TrashTestFolder?, ping: () -> Unit) {
        fun check(check: TrashCheck, block: () -> CheckOutcome) {
            val outcome = if (stopped) CheckOutcome(CheckResult.NOT_TESTED, "De test was al gestopt.") else outcomeOf(block, ping)
            outcomes[check] = outcome
            show(TrashTestReport.line(check, outcome))
        }
        check(TrashCheck.INSPECT, checks::inspect)
        check(TrashCheck.MOVE, checks::move)
        check(TrashCheck.SECOND_CONNECTION, checks::secondConnection)
        check(TrashCheck.FOLDER_TIME, checks::folderTime)
        check(TrashCheck.MOVE_BACK, checks::moveBack)
        check(TrashCheck.EXISTING_FILE, checks::existingFile)
        check(TrashCheck.EXISTING_FOLDER, checks::existingFolder)
        check(TrashCheck.MISSING_SOURCE, checks::missingSource)
        check(TrashCheck.MISSING_FOLDER, checks::missingFolder)
        if (!stopped) checks.searchAfterMove()
        check(TrashCheck.OTHER_DISK) { checks.otherDisk(other) }
        check(TrashCheck.EXISTING_DIR, checks::existingDir)
        check(TrashCheck.FULL_DIR, checks::fullDir)
        check(TrashCheck.RECYCLE_AFTER_REMOVE, checks::recycleAfterRemove)
        check(TrashCheck.RECYCLE_AFTER_MOVE, checks::recycleAfterMove)
    }

    /** An error is a failed check, unless the connection is gone: then nothing is known and the test stops. */
    private fun outcomeOf(block: () -> CheckOutcome, ping: () -> Unit): CheckOutcome {
        val outcome = try {
            block()
        } catch (e: Exception) {
            CheckOutcome(CheckResult.BAD, "Onverwachte fout, ${replyOf(e)}.")
        }
        if (outcome.harm != null) return outcome
        return try {
            ping()
            outcome
        } catch (_: Exception) {
            stopped = true
            CheckOutcome(CheckResult.NOT_TESTED, "De verbinding met de NAS is weg.")
        }
    }

    /** The folders with something left. Uses a new connection when the old one is gone. */
    private fun cleanUp(connection: TrashTestConnection, folders: List<TrashTestFolder>): List<String> {
        val left = folders.filterNot { it.cleanUp(connection.fs) }
        if (left.isEmpty()) return emptyList()
        return try {
            connect().use { fresh -> left.filterNot { it.cleanUp(fresh.fs) } }
        } catch (_: Exception) {
            left
        }.map { it.root }
    }

    private companion object {
        /** Folders of the NAS trash and of the system; a test folder may not be in or under one of them (lowercase). */
        val PROTECTED_FOLDERS = setOf("#recycle", ".recycle", "@eadir", ".photo-manager-trash")
    }
}
