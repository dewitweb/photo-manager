// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.testing

import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
import io.github.dewitweb.nasbackup.core.testing.CheckResult.BAD
import io.github.dewitweb.nasbackup.core.testing.CheckResult.GOOD
import io.github.dewitweb.nasbackup.core.testing.CheckResult.NOT_TESTED
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeoutException

private const val NO_BIN_FACT = "Er is geen prullenbak gevonden om te controleren."

/**
 * The separate checks of [NasTrashTest], to be called in the order of this class. Each looks at the files afterwards and
 * does not trust the reply of the NAS. [pause] waits long enough for a time in whole seconds to change.
 */
internal class TrashTestChecks(
    private val first: TrashTestConnection,
    private val second: TrashTestConnection,
    private val work: TrashTestFolder,
    private val bins: RecycleBinSearch,
    private val pause: () -> Unit,
) {
    private val fs: RemoteFs = first.fs
    private val source = work.path("van")
    private val target = work.path("naar")

    private lateinit var moving: Sample
    private lateinit var movedTo: String
    private var moved = false
    private var folderTimes: Pair<Instant?, Instant?>? = null
    private var clockDifference: Long? = null
    private val movedFrom = mutableListOf<String>()

    private var binsAfterMove: RecycleBinSearch.Result? = null
    private var binsAfterRemove: RecycleBinSearch.Result? = null

    fun prepare() {
        work.makeDir(fs, source)
        moving = work.makeFile(fs, source)
        movedTo = work.record(RemotePaths.join(target, moving.path.substringAfterLast('/')))
    }

    fun inspect(): CheckOutcome {
        val file = fs.lstat(moving.path)
        val good = fs.lstat(source)?.type == RemoteNodeType.DIRECTORY && file?.type == RemoteNodeType.FILE &&
            file.size == moving.bytes.size.toLong() && file.modifiedAt != null && fs.lstat(movedTo) == null
        return if (good) CheckOutcome(GOOD, "Soort, grootte en tijd kloppen.") else CheckOutcome(BAD, "Soort, grootte of tijd ontbreekt of klopt niet.")
    }

    fun move(): CheckOutcome {
        work.makeDir(fs, target)
        val before = fs.lstat(target)?.modifiedAt
        clockDifference = before?.let { Duration.between(Instant.now(), it).seconds }
        pause()
        val outcome = moveAndLook(moving, movedTo)
        moved = outcome.result == GOOD
        if (moved) folderTimes = before to fs.lstat(target)?.modifiedAt
        return outcome
    }

    fun secondConnection(): CheckOutcome {
        if (!moved) return notMoved()
        val good = second.fs.lstat(moving.path) == null && second.fs.holds(movedTo, moving)
        return if (good) CheckOutcome(GOOD, "De tweede verbinding ziet alleen de nieuwe plek.")
        else CheckOutcome(BAD, "De tweede verbinding ziet iets anders.")
    }

    fun folderTime(): CheckOutcome {
        val (before, after) = folderTimes ?: return notMoved()
        if (before == null || after == null) return CheckOutcome(BAD, "De NAS geeft geen tijd voor een map.")
        val change = if (before == after) "verandert de tijd van de map niet" else "verandert de tijd van de map"
        return CheckOutcome(GOOD, "Een verplaatsing $change. Verschil met de klok van deze computer: $clockDifference seconden.")
    }

    fun moveBack(): CheckOutcome {
        if (!moved) return notMoved()
        return moveAndLook(Sample(movedTo, moving.bytes), moving.path)
    }

    private fun notMoved() = CheckOutcome(NOT_TESTED, "Het verplaatsen was niet gelukt.")

    private fun moveAndLook(sample: Sample, to: String): CheckOutcome {
        val before = fs.lstat(sample.path)
        movedFrom += sample.path
        val reply = replyTo { fs.moveFile(sample.path, to) }
        val atOld = fs.holds(sample.path, sample)
        val atNew = fs.holds(to, sample)
        val sameTime = before?.modifiedAt != null && fs.lstat(to)?.modifiedAt == before.modifiedAt
        return when {
            !atOld && !atNew -> CheckOutcome(BAD, "Het bestand staat nergens meer heel.", Harm.LOST)
            atOld && atNew -> CheckOutcome(BAD, "Het bestand staat op beide plekken${reply.asReason()}.")
            atOld -> CheckOutcome(BAD, "Het bestand is niet verplaatst${reply.asReason()}.")
            reply != null -> CheckOutcome(BAD, "Het bestand is verplaatst, maar de NAS gaf een fout${reply.asReason()}.")
            fs.lstat(sample.path) != null -> CheckOutcome(BAD, "Op de oude plek staat nog iets.")
            !sameTime -> CheckOutcome(BAD, "De inhoud klopt, maar de wijzigingstijd niet.")
            else -> CheckOutcome(GOOD, "Oude plek leeg; grootte, tijd en inhoud op de nieuwe plek kloppen.")
        }
    }

    /** Sent without our own look at the target: only the server can prevent the overwrite here. */
    fun existingFile(): CheckOutcome {
        val from = work.makeFile(fs, source)
        val existing = work.makeFile(fs, target)
        val reply = replyTo { first.rawMove(from.path, existing.path) }
        val targetSafe = fs.holds(existing.path, existing)
        return refused(reply, fs.holds(from.path, from), targetSafe, fs.holds(existing.path, from), "Beide bestanden zijn ongewijzigd")
    }

    fun existingFolder(): CheckOutcome {
        val from = work.makeFile(fs, source)
        val folder = work.path("vol")
        work.makeDir(fs, folder)
        val inside = work.makeFile(fs, folder)
        // Some tools move a file into an existing folder; then it must be found and cleaned up.
        val into = work.record(RemotePaths.join(folder, from.path.substringAfterLast('/')))
        val reply = replyTo { first.rawMove(from.path, folder) }
        val folderSafe = fs.holds(inside.path, inside)
        return refused(reply, fs.holds(from.path, from), folderSafe, fs.holds(into, from), "Het bestand en de map zijn ongewijzigd")
    }

    private fun refused(reply: String?, sourceSafe: Boolean, targetSafe: Boolean, atTarget: Boolean, unchanged: String) = when {
        !targetSafe -> CheckOutcome(BAD, "Wat er al stond, is weg of gewijzigd.", Harm.OVERWRITTEN)
        !sourceSafe && !atTarget -> CheckOutcome(BAD, "Het bestand is weg.", Harm.LOST)
        !sourceSafe || atTarget -> CheckOutcome(BAD, "Het bestand is toch verplaatst.")
        reply == null -> CheckOutcome(BAD, "$unchanged, maar de NAS meldde dat het gelukt is.")
        else -> CheckOutcome(GOOD, "Geweigerd, $reply. $unchanged.")
    }

    fun missingSource(): CheckOutcome {
        val to = work.newPath(target)
        val reply = replyTo { fs.moveFile(work.newPath(source), to) }
        return if (reply != null && fs.lstat(to) == null) CheckOutcome(GOOD, "Geweigerd, $reply.")
        else CheckOutcome(BAD, "De NAS meldde geen fout of maakte iets.")
    }

    fun missingFolder(): CheckOutcome {
        val from = work.makeFile(fs, source)
        val folder = work.path("ontbreekt").also { work.recordFolder(it) }
        val to = work.newPath(folder)
        val reply = replyTo { fs.moveFile(from.path, to) }
        val safe = fs.holds(from.path, from)
        return when {
            !safe && !fs.holds(to, from) -> CheckOutcome(BAD, "Het bestand is weg.", Harm.LOST)
            reply != null && safe && fs.lstat(folder) == null -> CheckOutcome(GOOD, "Geweigerd, $reply. Het bestand is ongewijzigd.")
            else -> CheckOutcome(BAD, "De NAS meldde geen fout of maakte de map.")
        }
    }

    /** Before anything is removed: the names of moved files must not be in a recycle bin. */
    fun searchAfterMove() {
        binsAfterMove = bins.search(movedFrom)
    }

    fun otherDisk(other: TrashTestFolder?): CheckOutcome {
        if (other == null) return CheckOutcome(NOT_TESTED, "Geen tweede map opgegeven.")
        replyTo { other.create(fs) }?.let { return CheckOutcome(NOT_TESTED, "Geen testmap op de tweede plek, de NAS gaf $it.") }
        val from = work.makeFile(fs, source)
        val to = other.newPath(other.root)
        val reply = replyTo { fs.moveFile(from.path, to) }
        val atOld = fs.holds(from.path, from)
        val atNew = fs.holds(to, from)
        return when {
            !atOld && !atNew -> CheckOutcome(BAD, "Het bestand staat nergens meer heel.", Harm.LOST)
            atOld && reply != null && fs.lstat(to) == null -> CheckOutcome(GOOD, "Geweigerd, $reply. Het bestand is ongewijzigd.")
            !atOld && reply == null && fs.lstat(from.path) == null ->
                CheckOutcome(GOOD, "Het verplaatsen lukte hier. Inhoud klopt. Misschien is het dezelfde schijf.")
            else -> CheckOutcome(BAD, "Er staat iets op beide plekken, of de melding klopt niet${reply.asReason()}.")
        }
    }

    fun existingDir(): CheckOutcome {
        val inside = work.makeFile(fs, target)
        val reply = replyTo { fs.makeDir(target) }
        return when {
            !fs.holds(inside.path, inside) -> CheckOutcome(BAD, "De inhoud van de map is weg.", Harm.LOST)
            reply == null -> CheckOutcome(BAD, "De NAS meldde geen fout.")
            else -> CheckOutcome(GOOD, "Geweigerd, $reply. De inhoud is ongewijzigd.")
        }
    }

    fun fullDir(): CheckOutcome {
        val inside = work.makeFile(fs, target)
        val reply = replyTo { fs.removeEmptyDir(target) }
        val full = when {
            !fs.holds(inside.path, inside) -> CheckOutcome(BAD, "De inhoud van de map is weg.", Harm.LOST)
            reply == null -> CheckOutcome(BAD, "De NAS meldde geen fout.")
            else -> CheckOutcome(GOOD, "Geweigerd, $reply. De inhoud is ongewijzigd.")
        }
        if (full.harm != null) return full
        if (!removesEmptyDir()) return CheckOutcome(BAD, "Een lege map van de test is na verwijderen nog te zien.")
        return full
    }

    /** Makes an empty folder of its own and removes it; true when it is gone. */
    private fun removesEmptyDir(): Boolean {
        val folder = work.path("leeg")
        work.makeDir(fs, folder)
        fs.removeEmptyDir(folder)
        return fs.lstat(folder) == null
    }

    fun recycleAfterRemove(): CheckOutcome {
        val file = work.makeFile(fs, source)
        fs.removeFile(file.path)
        if (fs.lstat(file.path) != null) return CheckOutcome(BAD, "Het bestand staat er nog na het verwijderen.")
        val result = bins.search(listOf(file.path)).also { binsAfterRemove = it }
        return when {
            result.found -> CheckOutcome(GOOD, "Een verwijderd bestand komt in de prullenbak van de NAS.")
            result.bins == 0 && result.complete -> CheckOutcome(NOT_TESTED, NO_BIN_FACT, noRecycleBin = true)
            result.complete -> CheckOutcome(GOOD, "Een verwijderd bestand komt niet in een prullenbak (${result.bins} gevonden).")
            else -> CheckOutcome(NOT_TESTED, "Niet alles in de prullenbak was te bekijken.")
        }
    }

    /** Call this after [recycleAfterRemove]: that shows where the NAS keeps files when not everything could be searched. */
    fun recycleAfterMove(): CheckOutcome {
        val result = binsAfterMove ?: return CheckOutcome(NOT_TESTED, "Niet gezocht.")
        return when {
            movedFrom.isEmpty() || !moved -> notMoved()
            result.found -> CheckOutcome(BAD, "De oude naam staat in de prullenbak van de NAS.", Harm.IN_RECYCLE_BIN)
            result.bins == 0 && result.complete -> CheckOutcome(NOT_TESTED, NO_BIN_FACT, noRecycleBin = true)
            result.complete -> CheckOutcome(GOOD, "Niet gevonden (${result.bins} prullenbakken doorzocht).")
            binsAfterRemove?.atUsualPlace == true ->
                CheckOutcome(GOOD, "Niet gevonden op de plek waar een verwijderd bestand wel komt. De rest is niet helemaal doorzocht.")
            else -> CheckOutcome(NOT_TESTED, "Niet gevonden, maar niet alles in de prullenbak was te bekijken.")
        }
    }

    /** True when the deleted test files are in a recycle bin, where this program leaves them. */
    val leavesRecycledFiles: Boolean get() = binsAfterRemove?.found == true || binsAfterMove?.found == true

    private fun replyTo(request: () -> Unit): String? = try {
        request()
        null
    } catch (e: Exception) {
        // Without any answer the NAS can still do it later, so that is never a refusal.
        if (generateSequence<Throwable>(e) { it.cause }.take(10).any { it is TimeoutException }) throw e
        replyOf(e)
    }

    private fun String?.asReason() = if (this == null) "" else ", $this"
}
