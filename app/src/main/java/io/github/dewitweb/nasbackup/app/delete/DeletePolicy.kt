// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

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
) {
    /** Phone keys and NAS path hidden from the gallery while the deletion can be undone. */
    val ids: Set<String> get() = phone.mapTo(LinkedHashSet()) { it.key } + listOfNotNull(nasPath)
}

/** What the user chose for the phone copies of a NAS file deleted in the NAS tab. */
enum class PhoneCopyChoice { DELETE_FROM_PHONE, KEEP_EXCLUDED, KEEP_BACK_UP_AGAIN }

/** What the user chose for a Phone-tab delete in [PhoneDeleteMode.ASK]. */
enum class PhoneChoice { PHONE_ONLY, PHONE_AND_NAS }

sealed interface DeleteDecision {
    data object Locked : DeleteDecision
    data object NotOnNas : DeleteDecision
    data class AskPhoneCopies(val canDeleteFromPhone: Boolean) : DeleteDecision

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
    val nasLocked: Boolean = false,
    val nasSharedWithOthers: Boolean = false,
)

/** A phone file whose backup is the NAS file; only MediaStore files can go to the Android trash. */
data class PhoneCopy(val target: PhoneTarget, val locked: Boolean, val inMediaStore: Boolean = true)

data class NasFacts(val path: String, val locked: Boolean, val phoneCopies: List<PhoneCopy>)

/** Without a backup target a swipe only deletes from the phone; the stored mode is kept for when a NAS is set up again. */
fun effectiveDeleteMode(settings: NasSettings): PhoneDeleteMode =
    if (settings.targetState == BackupTargetState.NONE) PhoneDeleteMode.PHONE_ONLY else settings.phoneSwipeDelete

/** Decides what a delete swipe may do. Pure: the facts are loaded by the caller. */
object DeletePolicy {
    /** A [choice] (asked in [PhoneDeleteMode.ASK]) overrides the [mode]. */
    fun phone(facts: PhoneFacts, mode: PhoneDeleteMode, choice: PhoneChoice? = null): DeleteDecision {
        if (facts.locked) return DeleteDecision.Locked
        val onNas = facts.status == BackupStatus.DONE && facts.remotePath != null
        val phoneOnly = DeletePlan(phone = listOf(facts.target))
        val nasKeep = when {
            !onNas -> NasKeepReason.NOT_BACKED_UP
            facts.nasLocked -> NasKeepReason.LOCKED
            facts.nasSharedWithOthers -> NasKeepReason.SHARED
            else -> null
        }
        val phoneAndNas = nasKeep?.let { phoneOnly.copy(nasKept = it) } ?: phoneOnly.copy(nasPath = facts.remotePath)
        return when (choice) {
            PhoneChoice.PHONE_ONLY -> DeleteDecision.Delete(phoneOnly)
            PhoneChoice.PHONE_AND_NAS -> DeleteDecision.Delete(phoneAndNas)
            null -> when (mode) {
                PhoneDeleteMode.PHONE_ONLY -> DeleteDecision.Delete(phoneOnly)
                PhoneDeleteMode.PHONE_IF_ON_NAS -> if (onNas) DeleteDecision.Delete(phoneOnly) else DeleteDecision.NotOnNas
                PhoneDeleteMode.PHONE_AND_NAS -> DeleteDecision.Delete(phoneAndNas)
                PhoneDeleteMode.ASK -> DeleteDecision.NeedsChoice(notOnNas = !onNas, nasKeep = nasKeep)
            }
        }
    }

    fun nas(facts: NasFacts): DeleteDecision = when {
        facts.locked -> DeleteDecision.Locked
        facts.phoneCopies.isNotEmpty() -> DeleteDecision.AskPhoneCopies(canDeleteFromPhone(facts))
        else -> DeleteDecision.Delete(DeletePlan(nasPath = facts.path))
    }

    /** The NAS-tab delete after the user answered [DeleteDecision.AskPhoneCopies]. */
    fun nas(facts: NasFacts, choice: PhoneCopyChoice): DeleteDecision {
        if (facts.locked) return DeleteDecision.Locked
        val plan = DeletePlan(nasPath = facts.path)
        return when (choice) {
            PhoneCopyChoice.DELETE_FROM_PHONE ->
                if (canDeleteFromPhone(facts)) DeleteDecision.Delete(plan.copy(phone = facts.phoneCopies.map { it.target })) else DeleteDecision.Locked
            PhoneCopyChoice.KEEP_EXCLUDED -> DeleteDecision.Delete(plan.copy(afterNas = AfterNasDelete.EXCLUDE))
            PhoneCopyChoice.KEEP_BACK_UP_AGAIN -> DeleteDecision.Delete(plan.copy(afterNas = AfterNasDelete.BACK_UP_AGAIN))
        }
    }

    private fun canDeleteFromPhone(facts: NasFacts) = facts.phoneCopies.none { it.locked } && facts.phoneCopies.all { it.inMediaStore }
}
