// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.settings.BackupTargetState
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.PhoneDeleteMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeletePolicyTest {
    private val target = PhoneTarget("media:1", "content://media/1")
    private val path = "/photo/Camera/2026/12/a.jpg"
    private val done = PhoneFacts(target, locked = false, status = BackupStatus.DONE, remotePath = path, inNasRoot = true)
    private val phoneOnly = DeletePlan(phone = listOf(target))
    private val phoneWithBackup = phoneOnly.copy(requireBackup = true)

    private val settingsByState = mapOf(
        BackupTargetState.NONE to NasSettings(),
        BackupTargetState.INCOMPLETE to NasSettings(addresses = listOf(NasAddress("nas.local"))),
        BackupTargetState.READY to NasSettings(listOf(NasAddress("nas.local")), "w", "p", photoBaseDir = "/photo"),
    )

    @Test
    fun `without a NAS every mode only deletes from the phone, otherwise the stored mode applies`() {
        val notOnNas = done.copy(status = BackupStatus.PENDING, remotePath = null)
        settingsByState.forEach { (state, base) ->
            assertEquals(state, base.targetState)
            PhoneDeleteMode.entries.forEach { mode ->
                val settings = base.copy(phoneSwipeDelete = mode)
                val effective = effectiveDeleteMode(settings)
                assertEquals("$state $mode", if (state == BackupTargetState.NONE) PhoneDeleteMode.PHONE_ONLY else mode, effective)
                listOf(done, notOnNas).forEach { facts ->
                    val decision = DeletePolicy.phone(facts, effective)
                    if (state == BackupTargetState.NONE) assertEquals("$state $mode", DeleteDecision.Delete(phoneOnly), decision)
                    else assertEquals("$state $mode", DeletePolicy.phone(facts, mode), decision)
                }
            }
        }
    }

    @Test
    fun `the stored mode is used again once a NAS is set up`() {
        val none = NasSettings(phoneSwipeDelete = PhoneDeleteMode.ASK)
        assertEquals(PhoneDeleteMode.PHONE_ONLY, effectiveDeleteMode(none))
        assertEquals(PhoneDeleteMode.ASK, none.phoneSwipeDelete)
        val ready = settingsByState.getValue(BackupTargetState.READY).copy(phoneSwipeDelete = none.phoneSwipeDelete)
        assertEquals(PhoneDeleteMode.ASK, effectiveDeleteMode(ready))
    }

    @Test
    fun `a locked phone item is never deleted`() {
        PhoneDeleteMode.entries.forEach { mode ->
            assertEquals(DeleteDecision.Locked, DeletePolicy.phone(done.copy(locked = true), mode))
        }
        PhoneChoice.entries.forEach { choice ->
            assertEquals(DeleteDecision.Locked, DeletePolicy.phone(done.copy(locked = true), PhoneDeleteMode.ASK, choice))
        }
    }

    @Test
    fun `ask mode asks and tells why the NAS copy would stay`() {
        val mode = PhoneDeleteMode.ASK
        assertEquals(DeleteDecision.NeedsChoice(notOnNas = false, nasKeep = null), DeletePolicy.phone(done, mode))
        assertEquals(
            DeleteDecision.NeedsChoice(notOnNas = true, nasKeep = NasKeepReason.NOT_BACKED_UP),
            DeletePolicy.phone(done.copy(status = BackupStatus.PENDING, remotePath = null), mode),
        )
        assertEquals(DeleteDecision.NeedsChoice(notOnNas = false, nasKeep = NasKeepReason.LOCKED), DeletePolicy.phone(done.copy(nasLocked = true), mode))
        assertEquals(
            DeleteDecision.NeedsChoice(notOnNas = false, nasKeep = NasKeepReason.SHARED),
            DeletePolicy.phone(done.copy(nasSharedWithOthers = true), mode),
        )
    }

    @Test
    fun `a choice gives the same plan as the matching mode`() {
        val facts = listOf(
            done,
            done.copy(status = BackupStatus.PENDING, remotePath = null),
            done.copy(status = BackupStatus.FAILED),
            done.copy(nasLocked = true),
            done.copy(nasSharedWithOthers = true),
        )
        facts.forEach { f ->
            PhoneDeleteMode.entries.forEach { mode ->
                assertEquals(DeletePolicy.phone(f, PhoneDeleteMode.PHONE_ONLY), DeletePolicy.phone(f, mode, PhoneChoice.PHONE_ONLY))
                assertEquals(DeletePolicy.phone(f, PhoneDeleteMode.PHONE_AND_NAS), DeletePolicy.phone(f, mode, PhoneChoice.PHONE_AND_NAS))
            }
        }
    }

    @Test
    fun `phone only always trashes just the phone file`() {
        assertEquals(DeleteDecision.Delete(phoneOnly), DeletePolicy.phone(done, PhoneDeleteMode.PHONE_ONLY))
        assertEquals(DeleteDecision.Delete(phoneOnly), DeletePolicy.phone(done.copy(status = null, remotePath = null), PhoneDeleteMode.PHONE_ONLY))
    }

    @Test
    fun `phone if on NAS only deletes files safely on the NAS`() {
        assertEquals(DeleteDecision.Delete(phoneWithBackup), DeletePolicy.phone(done, PhoneDeleteMode.PHONE_IF_ON_NAS))
        listOf(null, BackupStatus.PENDING, BackupStatus.FAILED, BackupStatus.EXCLUDED).forEach { status ->
            assertEquals(DeleteDecision.NotOnNas, DeletePolicy.phone(done.copy(status = status), PhoneDeleteMode.PHONE_IF_ON_NAS))
        }
    }

    @Test
    fun `phone and NAS deletes both unless the NAS copy is locked, shared or missing`() {
        val mode = PhoneDeleteMode.PHONE_AND_NAS
        assertEquals(DeleteDecision.Delete(phoneOnly.copy(nasPath = path)), DeletePolicy.phone(done, mode))
        assertEquals(DeleteDecision.Delete(phoneOnly.copy(nasKept = NasKeepReason.LOCKED)), DeletePolicy.phone(done.copy(nasLocked = true), mode))
        assertEquals(DeleteDecision.Delete(phoneOnly.copy(nasKept = NasKeepReason.SHARED)), DeletePolicy.phone(done.copy(nasSharedWithOthers = true), mode))
        assertEquals(
            DeleteDecision.Delete(phoneOnly.copy(nasKept = NasKeepReason.NOT_BACKED_UP)),
            DeletePolicy.phone(done.copy(status = BackupStatus.PENDING, remotePath = null), mode),
        )
    }

    @Test
    fun `NAS tab blocks locked files and deletes files no longer on the phone only once confirmed`() {
        assertEquals(DeleteDecision.Locked, DeletePolicy.nas(NasFacts(path, locked = true, phoneCopies = emptyList())))
        val nasOnly = NasFacts(path, locked = false, phoneCopies = emptyList())
        assertEquals(DeleteDecision.ConfirmNas(path), DeletePolicy.nas(nasOnly))
        assertEquals(DeleteDecision.Delete(DeletePlan(nasPath = path)), DeletePolicy.nas(nasOnly, confirmed = true))
    }

    @Test
    fun `a confirmed NAS delete is decided again when the file is locked or a phone copy is known by then`() {
        assertEquals(DeleteDecision.Locked, DeletePolicy.nas(NasFacts(path, locked = true, phoneCopies = emptyList()), confirmed = true))
        assertEquals(
            DeleteDecision.AskPhoneCopies(canDeleteFromPhone = true),
            DeletePolicy.nas(NasFacts(path, locked = false, phoneCopies = listOf(PhoneCopy(target, locked = false))), confirmed = true),
        )
    }

    @Test
    fun `regression - deleting the phone copies too asks again when they are gone by then`() {
        val gone = NasFacts(path, locked = false, phoneCopies = emptyList())
        assertEquals(DeleteDecision.ConfirmNas(path), DeletePolicy.nas(gone, PhoneCopyChoice.DELETE_FROM_PHONE))
        assertEquals(DeleteDecision.PhoneCopiesGone, DeletePolicy.nas(gone, PhoneCopyChoice.KEEP_EXCLUDED))
        assertEquals(DeleteDecision.PhoneCopiesGone, DeletePolicy.nas(gone, PhoneCopyChoice.KEEP_BACK_UP_AGAIN))
    }

    @Test
    fun `NAS tab asks what to do with phone copies and offers deleting them only when allowed`() {
        val copy = PhoneCopy(target, locked = false)
        assertEquals(DeleteDecision.AskPhoneCopies(canDeleteFromPhone = true), DeletePolicy.nas(NasFacts(path, false, listOf(copy))))
        assertEquals(
            DeleteDecision.AskPhoneCopies(canDeleteFromPhone = false),
            DeletePolicy.nas(NasFacts(path, false, listOf(copy, copy.copy(locked = true)))),
        )
        assertEquals(
            DeleteDecision.AskPhoneCopies(canDeleteFromPhone = false),
            DeletePolicy.nas(NasFacts(path, false, listOf(copy.copy(inMediaStore = false)))),
        )
    }

    @Test
    fun `NAS tab choices give the matching plan`() {
        val second = PhoneTarget("media:2", "content://media/2")
        val facts = NasFacts(path, false, listOf(PhoneCopy(target, false), PhoneCopy(second, false)))
        assertEquals(
            DeleteDecision.Delete(DeletePlan(phone = listOf(target, second), nasPath = path)),
            DeletePolicy.nas(facts, PhoneCopyChoice.DELETE_FROM_PHONE),
        )
        assertEquals(
            DeleteDecision.Delete(DeletePlan(nasPath = path, afterNas = AfterNasDelete.EXCLUDE, keptOnPhone = setOf("media:1", "media:2"))),
            DeletePolicy.nas(facts, PhoneCopyChoice.KEEP_EXCLUDED),
        )
        assertEquals(
            DeleteDecision.Delete(DeletePlan(nasPath = path, afterNas = AfterNasDelete.BACK_UP_AGAIN, keptOnPhone = setOf("media:1", "media:2"))),
            DeletePolicy.nas(facts, PhoneCopyChoice.KEEP_BACK_UP_AGAIN),
        )
        val lockedCopy = facts.copy(phoneCopies = listOf(PhoneCopy(target, locked = true)))
        assertEquals(DeleteDecision.Locked, DeletePolicy.nas(lockedCopy, PhoneCopyChoice.DELETE_FROM_PHONE))
        assertEquals(DeleteDecision.Locked, DeletePolicy.nas(facts.copy(locked = true), PhoneCopyChoice.KEEP_EXCLUDED))
    }

    private fun batchItem(id: Int, remote: String? = "/photo/$id.jpg", locked: Boolean = false, refs: Set<Int> = setOf(id)) = BatchPhoneFacts(
        PhoneFacts(
            PhoneTarget("media:$id", "content://media/$id"), locked,
            status = if (remote == null) BackupStatus.PENDING else BackupStatus.DONE, remotePath = remote,
            inNasRoot = remote != null, nasSharedWithOthers = refs.size > 1,
        ),
        refs.mapTo(HashSet()) { "media:$it" },
    )

    private fun phoneOnly(id: Int, kept: NasKeepReason? = null) = DeletePlan(phone = listOf(PhoneTarget("media:$id", "content://media/$id")), nasKept = kept)

    @Test
    fun `a grouped delete decides each item like one swipe and deletes a shared NAS file only with all its users`() {
        val items = listOf(
            batchItem(1, locked = true),
            batchItem(2, remote = null),
            batchItem(3, remote = "/photo/b.jpg", refs = setOf(3, 4)),
            batchItem(5, remote = "/photo/c.jpg", refs = setOf(5, 9)),
            batchItem(4, remote = "/photo/b.jpg", refs = setOf(3, 4)),
            batchItem(6),
        )
        val plan = (DeletePolicy.phones(items, PhoneDeleteMode.PHONE_AND_NAS) as BatchDecision.Delete).plan

        val group = DeletePlan(phone = listOf(PhoneTarget("media:3", "content://media/3"), PhoneTarget("media:4", "content://media/4")), nasPath = "/photo/b.jpg")
        val alone = phoneOnly(6).copy(nasPath = "/photo/6.jpg")
        assertEquals(listOf(phoneOnly(2, NasKeepReason.NOT_BACKED_UP), group, phoneOnly(5, NasKeepReason.SHARED), alone), plan.plans)
        assertEquals(mapOf("media:1" to BatchSkip.LOCKED), plan.skipped)
    }

    @Test
    fun `a shared NAS file stays when one of its three phone files is locked`() {
        val refs = setOf(1, 2, 3)
        val items = listOf(batchItem(1, "/photo/a.jpg", locked = true, refs = refs), batchItem(2, "/photo/a.jpg", refs = refs), batchItem(3, "/photo/a.jpg", refs = refs))
        val plan = (DeletePolicy.phones(items, PhoneDeleteMode.PHONE_AND_NAS) as BatchDecision.Delete).plan
        assertEquals(listOf(phoneOnly(2, NasKeepReason.SHARED), phoneOnly(3, NasKeepReason.SHARED)), plan.plans)
        assertEquals(mapOf("media:1" to BatchSkip.LOCKED), plan.skipped)
    }

    @Test
    fun `a grouped delete in phone-if-on-NAS mode never deletes a NAS file, even one only the group uses`() {
        val items = listOf(batchItem(1), batchItem(2, remote = null), batchItem(3, "/photo/b.jpg", refs = setOf(3, 4)), batchItem(4, "/photo/b.jpg", refs = setOf(3, 4)))
        val plan = (DeletePolicy.phones(items, PhoneDeleteMode.PHONE_IF_ON_NAS) as BatchDecision.Delete).plan
        assertEquals(listOf(phoneOnly(1), phoneOnly(3), phoneOnly(4)).map { it.copy(requireBackup = true) }, plan.plans)
        assertEquals(mapOf("media:2" to BatchSkip.NOT_ON_NAS), plan.skipped)
    }

    @Test
    fun `ask mode asks once for the group with the counts of each answer`() {
        val items = listOf(batchItem(1, locked = true), batchItem(2, remote = null), batchItem(3), batchItem(4, "/photo/b.jpg", refs = setOf(4, 9)))
        val question = DeletePolicy.phones(items, PhoneDeleteMode.ASK) as BatchDecision.NeedsChoice
        assertEquals(BatchSummary(3, 0, emptyMap(), mapOf(BatchSkip.LOCKED to 1)), question.ifPhoneOnly)
        assertEquals(
            BatchSummary(3, 1, mapOf(NasKeepReason.NOT_BACKED_UP to 1, NasKeepReason.SHARED to 1), mapOf(BatchSkip.LOCKED to 1)),
            question.ifPhoneAndNas,
        )
        val answered = DeletePolicy.phones(items, PhoneDeleteMode.ASK, PhoneChoice.PHONE_ONLY) as BatchDecision.Delete
        assertEquals(listOf(phoneOnly(2), phoneOnly(3), phoneOnly(4)), answered.plan.plans)
    }

    @Test
    fun `phone only after a question that showed the file on the NAS needs its backup`() {
        val pending = done.copy(status = BackupStatus.PENDING, remotePath = null)
        fun answer(facts: PhoneFacts, choice: PhoneChoice, shown: Boolean) = DeletePolicy.phone(facts, PhoneDeleteMode.ASK, choice, shownOnNas = shown)

        assertEquals(DeleteDecision.Delete(phoneWithBackup), answer(done, PhoneChoice.PHONE_ONLY, shown = true))
        assertEquals(DeleteDecision.NotOnNas, answer(pending, PhoneChoice.PHONE_ONLY, shown = true))
        // Shown as not on the NAS: the user accepted that, also when it is backed up by now.
        assertEquals(DeleteDecision.Delete(phoneOnly), answer(pending, PhoneChoice.PHONE_ONLY, shown = false))
        assertEquals(DeleteDecision.Delete(phoneOnly), answer(done, PhoneChoice.PHONE_ONLY, shown = false))
        assertEquals(DeleteDecision.Delete(phoneOnly.copy(nasPath = path)), answer(done, PhoneChoice.PHONE_AND_NAS, shown = true))
    }

    @Test
    fun `a grouped question tells per item what it showed on the NAS, and phone only follows that`() {
        val items = listOf(batchItem(1, locked = true, remote = null), batchItem(2, remote = null), batchItem(3), batchItem(4))
        val question = DeletePolicy.phones(items, PhoneDeleteMode.ASK) as BatchDecision.NeedsChoice
        // The locked item was shown as left out, not as missing on the NAS.
        assertEquals(setOf("media:1", "media:3", "media:4"), question.shownOnNas)

        val now = listOf(batchItem(1, remote = null), batchItem(2, remote = null), batchItem(3), batchItem(4, remote = null))
        val plan = (DeletePolicy.phones(now, PhoneDeleteMode.ASK, PhoneChoice.PHONE_ONLY, question.shownOnNas) as BatchDecision.Delete).plan
        assertEquals(listOf(phoneOnly(2), phoneOnly(3).copy(requireBackup = true)), plan.plans)
        assertEquals(mapOf("media:1" to BatchSkip.NOT_ON_NAS, "media:4" to BatchSkip.NOT_ON_NAS), plan.skipped)
    }

    @Test
    fun `backing up again is not offered nor accepted when the user excluded every phone copy`() {
        val excluded = PhoneCopy(target, locked = false, excluded = true)
        val facts = NasFacts(path, false, listOf(excluded))
        val ask = DeleteDecision.AskPhoneCopies(canDeleteFromPhone = true, canBackUpAgain = false, whileExcluded = true)
        assertEquals(ask, DeletePolicy.nas(facts))
        assertEquals(ask, DeletePolicy.nas(facts, PhoneCopyChoice.KEEP_BACK_UP_AGAIN))
        assertEquals(ask, DeletePolicy.nas(facts, PhoneCopyChoice.KEEP_EXCLUDED))
        val kept = (DeletePolicy.nas(facts, PhoneCopyChoice.KEEP_WHILE_EXCLUDED) as DeleteDecision.Delete).plan
        assertEquals(AfterNasDelete.BACK_UP_AGAIN to setOf(target.key), kept.afterNas to kept.keptOnPhone)

        // Unreadable rules prove nothing: only "not any more" is certain.
        val unknown = facts.copy(phoneCopies = listOf(excluded.copy(excluded = null)))
        assertEquals(ask.copy(whileExcluded = false), DeletePolicy.nas(unknown))
        assertEquals(ask.copy(whileExcluded = false), DeletePolicy.nas(unknown, PhoneCopyChoice.KEEP_WHILE_EXCLUDED))
        assertTrue(DeletePolicy.nas(unknown, PhoneCopyChoice.KEEP_EXCLUDED) is DeleteDecision.Delete)

        // A copy that is not excluded brings the content back.
        val mixed = facts.copy(phoneCopies = listOf(excluded, excluded.copy(excluded = false)))
        assertEquals(ask.copy(canBackUpAgain = true, whileExcluded = false), DeletePolicy.nas(mixed))
        assertTrue(DeletePolicy.nas(mixed, PhoneCopyChoice.KEEP_BACK_UP_AGAIN) is DeleteDecision.Delete)
    }
}
