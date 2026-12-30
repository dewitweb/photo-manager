// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.settings.BackupTargetState
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.PhoneDeleteMode

/** A photo/video on the phone: its backup key and MediaStore content URI. */
data class PhoneTarget(val key: String, val uri: String)

/** Why a phone delete leaves the NAS copy in place. */
enum class NasKeepReason { NOT_BACKED_UP, LOCKED, SHARED, NOT_CONFIGURED }

/** What happens to backup rows of files kept on the phone after their NAS copy was deleted. */
enum class AfterNasDelete { BACK_UP_AGAIN, EXCLUDE }

/** What one swipe deletes: phone files go to the Android trash first, then the NAS file is deleted. */
data class DeletePlan(
    val phone: List<PhoneTarget> = emptyList(),
    val nasPath: String? = null,
    val afterNas: AfterNasDelete = AfterNasDelete.BACK_UP_AGAIN,
    /** Set when the phone files are deleted but their NAS copy is kept on purpose (told to the user). */
    val nasKept: NasKeepReason? = null,
    /**
     * The backup row of a file another app removed, for a delete of the copy that is left. For its NAS copy: the NAS file
     * is deleted only while this row is still that missing file and nothing else uses the NAS file. For its phone file:
     * Android is only asked while the row is still that missing NAS copy with the same phone file.
     */
    val soleRef: String? = null,
    /** Size and time of the NAS file as the user saw it, for [soleRef]: a changed NAS file is kept. */
    val nasPin: NasPin? = null,
    /** The missing NAS path of a [soleRef] phone plan as the user saw it; Android is only asked while it is still missing. */
    val missingNasPath: String? = null,
    /**
     * The user's approval to delete [nasPath] with the [phone] files, taken when the user chose it. The NAS file is only
     * queued for the NAS set up then ([NasApproval.scope]); without an approval the NAS file is kept.
     */
    val approval: NasApproval? = null,
    val original: OriginalApproval? = null,
    /**
     * The user was promised that the [phone] files are safe on the NAS: each is only deleted while its backup row is of
     * the file as it is on the phone now.
     */
    val requireBackup: Boolean = false,
    /**
     * Backup keys of the phone copies the user chose to keep while [nasPath] is deleted: when one is gone by then, the NAS
     * file may be the last good copy and stays.
     */
    val keptOnPhone: Set<String> = emptySet(),
) {
    /** Phone keys and NAS path hidden from the gallery while the deletion can be undone. */
    val ids: Set<String> get() = phone.mapTo(LinkedHashSet()) { it.key } + listOfNotNull(nasPath)
}

/** One approval of a phone and NAS delete: its [id] and the NAS set up when the user chose it ([deleteScope]). */
data class NasApproval(val id: String, val scope: String)

data class OriginalContent(val scope: String, val path: String, val sha256: String, val size: Long, val modifiedAt: Long)

data class OriginalApproval(val content: OriginalContent, val references: List<BackupFileEntity>)

/** Size and modification time (epoch millis) of a NAS file as read at one moment. */
data class NasPin(val size: Long, val modifiedAt: Long)

/** What the user chose for the phone copies of a NAS file deleted in the NAS tab. */
enum class PhoneCopyChoice {
    DELETE_FROM_PHONE,
    KEEP_EXCLUDED,
    KEEP_BACK_UP_AGAIN,

    /** Every phone copy is excluded by a rule: they wait without a backup until the user includes them again. */
    KEEP_WHILE_EXCLUDED,
}

/** What the user chose for a Phone-tab delete in [PhoneDeleteMode.ASK]. */
enum class PhoneChoice { PHONE_ONLY, PHONE_AND_NAS }

sealed interface DeleteDecision {
    data object Locked : DeleteDecision
    data object NotOnNas : DeleteDecision

    /**
     * [canBackUpAgain] is false when no phone copy is known to take part in the backup: a backup would not follow.
     * [whileExcluded]: the exclusion rules cover every phone copy, so these rules alone decide whether a backup follows.
     */
    data class AskPhoneCopies(
        val canDeleteFromPhone: Boolean,
        val canBackUpAgain: Boolean = true,
        val whileExcluded: Boolean = false,
    ) : DeleteDecision

    /** Ask the user to confirm the delete of the NAS file at [path]; the app knows no phone copy of it. */
    data class ConfirmNas(val path: String) : DeleteDecision

    /** The user chose to keep the phone copies, but no backed-up copy is on the phone any more. */
    data object PhoneCopiesGone : DeleteDecision

    /** Ask whether to delete from the phone only or also from the NAS; [nasKeep] tells why the NAS copy would stay. */
    data class NeedsChoice(val notOnNas: Boolean, val nasKeep: NasKeepReason?) : DeleteDecision
    data class Delete(val plan: DeletePlan) : DeleteDecision
}

/** A phone item as the policy sees it; [nasSharedWithOthers] when other backup rows use the same NAS file. */
data class PhoneFacts(
    val target: PhoneTarget,
    val locked: Boolean,
    val status: BackupStatus?,
    val remotePath: String?,
    /** [remotePath] is in the NAS folder set up now; a copy in an earlier folder does not count as a backup. */
    val inNasRoot: Boolean,
    val nasLocked: Boolean = false,
    val nasSharedWithOthers: Boolean = false,
) {
    val onNas: Boolean get() = status == BackupStatus.DONE && remotePath != null && inNasRoot
}

/**
 * A phone file whose backup is the NAS file; only MediaStore files can go to the Android trash. [excluded] from the backup
 * by a rule of the user; null when the rules cannot be read.
 */
data class PhoneCopy(val target: PhoneTarget, val locked: Boolean, val inMediaStore: Boolean = true, val excluded: Boolean? = false)

data class NasFacts(val path: String, val locked: Boolean, val phoneCopies: List<PhoneCopy>)

/** A phone item of a grouped delete; [nasRefs] are the keys of every live backup row (its own included) that uses its NAS file. */
data class BatchPhoneFacts(val facts: PhoneFacts, val nasRefs: Set<String> = emptySet())

/** Why an item of a grouped phone delete is left out before anything is deleted. */
enum class BatchSkip { LOCKED, NOT_ON_NAS }

/** Counts of a grouped phone delete, for the one question and the one notice of the whole group. */
data class BatchSummary(
    val phoneItems: Int,
    val nasFiles: Int,
    /** Phone items whose NAS copy is kept on purpose, by reason. */
    val nasKept: Map<NasKeepReason, Int>,
    val skipped: Map<BatchSkip, Int>,
)

/**
 * A grouped phone delete made of the single swipe plans. A NAS file used by more than one selected item is one plan with
 * all of them, so it is only deleted when every phone file that uses it is gone. [skipped] items are not deleted at all.
 */
data class BatchPlan(val plans: List<DeletePlan>, val skipped: Map<String, BatchSkip> = emptyMap()) {
    /** Phone keys and NAS paths hidden from the gallery while the deletion can be undone. */
    val ids: Set<String> get() = plans.flatMapTo(LinkedHashSet()) { it.ids }

    val summary: BatchSummary
        get() = BatchSummary(
            phoneItems = plans.sumOf { it.phone.size },
            nasFiles = plans.count { it.nasPath != null },
            nasKept = plans.mapNotNull { plan -> plan.nasKept?.let { it to plan.phone.size } }
                .groupBy({ it.first }, { it.second }).mapValues { it.value.sum() },
            skipped = skipped.values.groupingBy { it }.eachCount(),
        )
}

sealed interface BatchDecision {
    /**
     * Ask once for the whole group; the counts tell what each answer would do. [shownOnNas]: the keys of every item the
     * question does not show as missing on the NAS; "phone only" needs their backup ([DeletePlan.requireBackup]).
     */
    data class NeedsChoice(
        val ifPhoneOnly: BatchSummary,
        val ifPhoneAndNas: BatchSummary,
        val shownOnNas: Set<String> = emptySet(),
    ) : BatchDecision
    data class Delete(val plan: BatchPlan) : BatchDecision
}

/** Why the surviving copy of a file another app removed cannot be deleted. */
enum class SurvivorBlock { LOCKED, SHARED, NOT_ON_NAS, UNSUPPORTED, CHANGED }

/** Deleting the only copy left of a file another app removed; see [DeleteExecutor.decideSurvivor]. */
sealed interface SurvivorDecision {
    data class Blocked(val reason: SurvivorBlock) : SurvivorDecision

    /** Ask the user to confirm, with the warning that this may be the last copy. */
    data class Confirm(val plan: DeletePlan) : SurvivorDecision
}

/** Without a backup target a swipe only deletes from the phone; the stored mode is kept for when a NAS is set up again. */
fun effectiveDeleteMode(settings: NasSettings): PhoneDeleteMode =
    if (settings.targetState == BackupTargetState.NONE) PhoneDeleteMode.PHONE_ONLY else settings.phoneSwipeDelete

/** Decides what a delete swipe may do. Pure: the facts are loaded by the caller. */
object DeletePolicy {
    /**
     * A [choice] (asked in [PhoneDeleteMode.ASK]) overrides the [mode]. [shownOnNas]: that question told the user the file
     * is on the NAS, so "phone only" keeps a file that is not (any more).
     */
    fun phone(facts: PhoneFacts, mode: PhoneDeleteMode, choice: PhoneChoice? = null, shownOnNas: Boolean = false): DeleteDecision {
        if (facts.locked) return DeleteDecision.Locked
        val onNas = facts.onNas
        val phoneOnly = DeletePlan(phone = listOf(facts.target))
        val phoneIfOnNas = if (onNas) DeleteDecision.Delete(phoneOnly.copy(requireBackup = true)) else DeleteDecision.NotOnNas
        val nasKeep = when {
            !onNas -> NasKeepReason.NOT_BACKED_UP
            facts.nasLocked -> NasKeepReason.LOCKED
            facts.nasSharedWithOthers -> NasKeepReason.SHARED
            else -> null
        }
        val phoneAndNas = nasKeep?.let { phoneOnly.copy(nasKept = it) } ?: phoneOnly.copy(nasPath = facts.remotePath)
        return when (choice) {
            PhoneChoice.PHONE_ONLY -> if (shownOnNas) phoneIfOnNas else DeleteDecision.Delete(phoneOnly)
            PhoneChoice.PHONE_AND_NAS -> DeleteDecision.Delete(phoneAndNas)
            null -> when (mode) {
                PhoneDeleteMode.PHONE_ONLY -> DeleteDecision.Delete(phoneOnly)
                PhoneDeleteMode.PHONE_IF_ON_NAS -> phoneIfOnNas
                PhoneDeleteMode.PHONE_AND_NAS -> DeleteDecision.Delete(phoneAndNas)
                PhoneDeleteMode.ASK -> DeleteDecision.NeedsChoice(notOnNas = !onNas, nasKeep = nasKeep)
            }
        }
    }

    /** A NAS-tab delete; [confirmed]: the user confirmed it in a dialog, on facts that may have changed since. */
    fun nas(facts: NasFacts, confirmed: Boolean = false): DeleteDecision = when {
        facts.locked -> DeleteDecision.Locked
        facts.phoneCopies.isNotEmpty() -> askPhoneCopies(facts)
        confirmed -> DeleteDecision.Delete(DeletePlan(nasPath = facts.path))
        else -> DeleteDecision.ConfirmNas(facts.path)
    }

    /**
     * The NAS-tab delete after the user answered [DeleteDecision.AskPhoneCopies]. That answer confirms the NAS delete too,
     * but only while there is a phone copy: without one the NAS file may be the last copy, so the user is asked again.
     */
    fun nas(facts: NasFacts, choice: PhoneCopyChoice): DeleteDecision {
        if (facts.locked) return DeleteDecision.Locked
        if (facts.phoneCopies.isEmpty()) {
            return if (choice == PhoneCopyChoice.DELETE_FROM_PHONE) DeleteDecision.ConfirmNas(facts.path) else DeleteDecision.PhoneCopiesGone
        }
        val plan = DeletePlan(nasPath = facts.path)
        val keepPhone = plan.copy(keptOnPhone = facts.phoneCopies.mapTo(HashSet()) { it.target.key })
        return when (choice) {
            PhoneCopyChoice.DELETE_FROM_PHONE ->
                if (canDeleteFromPhone(facts)) DeleteDecision.Delete(plan.copy(phone = facts.phoneCopies.map { it.target })) else DeleteDecision.Locked
            // The exclusions changed since the question: what was chosen would not happen, so the user chooses again.
            PhoneCopyChoice.KEEP_EXCLUDED ->
                if (whileExcluded(facts)) askPhoneCopies(facts) else DeleteDecision.Delete(keepPhone.copy(afterNas = AfterNasDelete.EXCLUDE))
            PhoneCopyChoice.KEEP_WHILE_EXCLUDED ->
                if (whileExcluded(facts)) DeleteDecision.Delete(keepPhone.copy(afterNas = AfterNasDelete.BACK_UP_AGAIN)) else askPhoneCopies(facts)
            PhoneCopyChoice.KEEP_BACK_UP_AGAIN ->
                if (canBackUpAgain(facts)) DeleteDecision.Delete(keepPhone.copy(afterNas = AfterNasDelete.BACK_UP_AGAIN)) else askPhoneCopies(facts)
        }
    }

    /**
     * A grouped Phone-tab delete: [phone] decides each item. A NAS file that other rows also use is deleted only when all
     * those rows are in this group and each of them alone would delete it; otherwise it is kept, as for one swipe.
     * [shownOnNas] comes from the answered [BatchDecision.NeedsChoice].
     */
    fun phones(
        items: List<BatchPhoneFacts>,
        mode: PhoneDeleteMode,
        choice: PhoneChoice? = null,
        shownOnNas: Set<String> = emptySet(),
    ): BatchDecision {
        val unique = items.distinctBy { it.facts.target.key }
        if (choice == null && unique.any { phone(it.facts, mode) is DeleteDecision.NeedsChoice }) {
            return BatchDecision.NeedsChoice(
                ifPhoneOnly = group(unique, mode, PhoneChoice.PHONE_ONLY).summary,
                ifPhoneAndNas = group(unique, mode, PhoneChoice.PHONE_AND_NAS).summary,
                // A locked item is shown as left out, never as missing on the NAS.
                shownOnNas = unique.filter { it.facts.locked || it.facts.onNas }.mapTo(HashSet()) { it.facts.target.key },
            )
        }
        return BatchDecision.Delete(group(unique, mode, choice, shownOnNas))
    }

    private fun group(items: List<BatchPhoneFacts>, mode: PhoneDeleteMode, choice: PhoneChoice?, shownOnNas: Set<String> = emptySet()): BatchPlan {
        val skipped = LinkedHashMap<String, BatchSkip>()
        val single = ArrayList<Pair<BatchPhoneFacts, DeletePlan>>()
        for (item in items) {
            val key = item.facts.target.key
            when (val decision = phone(item.facts, mode, choice, shownOnNas = key in shownOnNas)) {
                DeleteDecision.Locked -> skipped[key] = BatchSkip.LOCKED
                DeleteDecision.NotOnNas -> skipped[key] = BatchSkip.NOT_ON_NAS
                is DeleteDecision.Delete -> single += item to decision.plan
                is DeleteDecision.NeedsChoice, is DeleteDecision.AskPhoneCopies, is DeleteDecision.ConfirmNas,
                DeleteDecision.PhoneCopiesGone -> error("Asked once for the whole group: $decision")
            }
        }
        val shared = single.filter { it.second.nasKept == NasKeepReason.SHARED }.groupBy { it.first.facts.remotePath }
        val deletable = shared.filter { (path, members) ->
            val keys = members.mapTo(HashSet()) { it.first.facts.target.key }
            path != null && members.all { (item, _) ->
                item.nasRefs.isNotEmpty() && keys.containsAll(item.nasRefs) &&
                    (phone(item.facts.copy(nasSharedWithOthers = false), mode, choice) as? DeleteDecision.Delete)?.plan?.nasPath == path
            }
        }
        val plans = ArrayList<DeletePlan>()
        val grouped = HashSet<String>()
        for ((item, plan) in single) {
            val path = item.facts.remotePath
            val members = deletable[path]
            when {
                members == null || plan.nasKept != NasKeepReason.SHARED -> plans += plan
                grouped.add(path!!) -> plans += DeletePlan(phone = members.flatMap { it.second.phone }, nasPath = path)
            }
        }
        return BatchPlan(plans, skipped)
    }

    private fun askPhoneCopies(facts: NasFacts) = DeleteDecision.AskPhoneCopies(canDeleteFromPhone(facts), canBackUpAgain(facts), whileExcluded(facts))

    private fun canBackUpAgain(facts: NasFacts) = facts.phoneCopies.any { it.excluded == false }

    private fun whileExcluded(facts: NasFacts) = facts.phoneCopies.all { it.excluded == true }

    private fun canDeleteFromPhone(facts: NasFacts) = facts.phoneCopies.none { it.locked } && facts.phoneCopies.all { it.inMediaStore }
}
