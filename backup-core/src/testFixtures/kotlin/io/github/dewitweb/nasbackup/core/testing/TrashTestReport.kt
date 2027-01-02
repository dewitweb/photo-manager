// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.testing

enum class CheckResult(val text: String) { GOOD("GOED"), BAD("FOUT"), NOT_TESTED("NIET GETEST") }

/** What must never happen on a NAS that the trash can use. */
enum class Harm(val text: String) {
    OVERWRITTEN("een bestaand bestand is overschreven"),
    LOST("een testbestand is verloren gegaan"),
    IN_RECYCLE_BIN("een verplaatst bestand staat ook in de prullenbak van de NAS"),
}

/** All checks in the order of the report. Without a [required] check the test can still pass. */
enum class TrashCheck(val title: String, val required: Boolean = true) {
    INSPECT("Gegevens van bestand en map lezen"),
    MOVE("Bestand verplaatsen"),
    SECOND_CONNECTION("Tweede verbinding ziet de verplaatsing"),
    FOLDER_TIME("Tijd van een nieuwe map"),
    MOVE_BACK("Bestand terugzetten"),
    EXISTING_FILE("Verplaatsen naar een bestaand bestand"),
    EXISTING_FOLDER("Verplaatsen naar een bestaande map"),
    MISSING_SOURCE("Een bestand verplaatsen dat er niet is"),
    MISSING_FOLDER("Verplaatsen naar een map die er niet is"),
    RECYCLE_AFTER_MOVE("Oude naam niet in de prullenbak van de NAS"),
    OTHER_DISK("Verplaatsen naar een andere schijf", required = false),
    EXISTING_DIR("Een map maken die er al is"),
    FULL_DIR("Een volle map verwijderen"),
    RECYCLE_AFTER_REMOVE("Prullenbak van de NAS na verwijderen", required = false),
}

/**
 * [fact] goes into the summary that the user shares, so it never holds a path, name or address.
 * [noRecycleBin]: no recycle bin of the NAS was found; the check is not tested for that reason and does not block a pass.
 */
data class CheckOutcome(val result: CheckResult, val fact: String, val harm: Harm? = null, val noRecycleBin: Boolean = false)

enum class Verdict(val text: String) { PASSED("GESLAAGD"), FAILED("MISLUKT"), INCOMPLETE("NIET VOLLEDIG") }

/** The result of one run. [left] has the folders that could not be removed; they are not in [summary]. */
class TrashTestReport(
    val outcomes: Map<TrashCheck, CheckOutcome>,
    private val server: ServerFacts,
    val left: List<String>,
) {
    val harms: Set<Harm> = outcomes.values.mapNotNull { it.harm }.toSortedSet()

    val verdict: Verdict = when {
        harms.isNotEmpty() || outcomes.values.any { it.result == CheckResult.BAD } -> Verdict.FAILED
        TrashCheck.entries.any { blocksPass(it) } -> Verdict.INCOMPLETE
        else -> Verdict.PASSED
    }

    private fun blocksPass(check: TrashCheck): Boolean {
        val outcome = outcomes[check] ?: return check.required
        return check.required && outcome.result != CheckResult.GOOD && !outcome.noRecycleBin
    }

    fun summary(): List<String> = buildList {
        add("Test van de NAS-prullenbak")
        add("Server: ${clean(server.software)}")
        add("SFTP-versie: ${server.sftpVersion ?: UNKNOWN}")
        add("Uitbreidingen: ${server.extensions?.joinToString(", ") { clean(it) }?.ifEmpty { "geen" } ?: UNKNOWN}")
        outcomes.forEach { (check, outcome) -> add(line(check, outcome)) }
        if (outcomes.values.any { it.noRecycleBin }) add(NO_RECYCLE_BIN)
        add("Testbestanden opgeruimd: ${if (left.isEmpty()) "ja" else "nee"}")
        harms.forEach { add("Let op: ${it.text}.") }
        add("Resultaat: ${verdict.text}")
    }

    companion object {
        private const val UNKNOWN = "onbekend"
        private const val MAX_TEXT = 100

        const val NO_RECYCLE_BIN = "Geen prullenbak van de NAS gevonden. Heeft deze NAS wel een prullenbak, dan is dit onderdeel niet bewezen."

        fun line(check: TrashCheck, outcome: CheckOutcome) = "${outcome.result.text}: ${check.title}. ${outcome.fact}"

        /** Text from the server: printable characters only, and not too long. */
        private fun clean(text: String?) = text?.filter { it in ' '..'~' }?.take(MAX_TEXT)?.ifBlank { null } ?: UNKNOWN
    }
}
