// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.settings.BackupTargetState
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.PhoneDeleteMode
import org.junit.Assert.assertEquals
import org.junit.Test

class DeletePolicyTest {
    private val target = PhoneTarget("media:1", "content://media/1")
    private val path = "/photo/Camera/2026/12/a.jpg"
    private val done = PhoneFacts(target, locked = false, status = BackupStatus.DONE, remotePath = path)
    private val phoneOnly = DeletePlan(phone = listOf(target))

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
        assertEquals(DeleteDecision.Delete(phoneOnly), DeletePolicy.phone(done, PhoneDeleteMode.PHONE_IF_ON_NAS))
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
    fun `NAS tab blocks locked files and deletes files no longer on the phone`() {
        assertEquals(DeleteDecision.Locked, DeletePolicy.nas(NasFacts(path, locked = true, phoneCopies = emptyList())))
        assertEquals(DeleteDecision.Delete(DeletePlan(nasPath = path)), DeletePolicy.nas(NasFacts(path, locked = false, phoneCopies = emptyList())))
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
            DeleteDecision.Delete(DeletePlan(nasPath = path, afterNas = AfterNasDelete.EXCLUDE)),
            DeletePolicy.nas(facts, PhoneCopyChoice.KEEP_EXCLUDED),
        )
        assertEquals(
            DeleteDecision.Delete(DeletePlan(nasPath = path, afterNas = AfterNasDelete.BACK_UP_AGAIN)),
            DeletePolicy.nas(facts, PhoneCopyChoice.KEEP_BACK_UP_AGAIN),
        )
        val lockedCopy = facts.copy(phoneCopies = listOf(PhoneCopy(target, locked = true)))
        assertEquals(DeleteDecision.Locked, DeletePolicy.nas(lockedCopy, PhoneCopyChoice.DELETE_FROM_PHONE))
        assertEquals(DeleteDecision.Locked, DeletePolicy.nas(facts.copy(locked = true), PhoneCopyChoice.KEEP_EXCLUDED))
    }
}
