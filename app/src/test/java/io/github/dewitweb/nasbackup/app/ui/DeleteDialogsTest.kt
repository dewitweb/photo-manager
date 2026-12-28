// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.delete.BackupUnproven
import io.github.dewitweb.nasbackup.app.delete.BatchChoiceDialog
import io.github.dewitweb.nasbackup.app.delete.BatchDecision
import io.github.dewitweb.nasbackup.app.delete.BatchNote
import io.github.dewitweb.nasbackup.app.delete.BatchNotice
import io.github.dewitweb.nasbackup.app.delete.BatchPlan
import io.github.dewitweb.nasbackup.app.delete.BatchReport
import io.github.dewitweb.nasbackup.app.delete.BatchSkip
import io.github.dewitweb.nasbackup.app.delete.BatchSummary
import io.github.dewitweb.nasbackup.app.delete.ConfirmNasDialog
import io.github.dewitweb.nasbackup.app.delete.DeleteDecision
import io.github.dewitweb.nasbackup.app.delete.DeleteOutcome
import io.github.dewitweb.nasbackup.app.delete.DeletePlan
import io.github.dewitweb.nasbackup.app.delete.DeleteResult
import io.github.dewitweb.nasbackup.app.delete.NasFileReport
import io.github.dewitweb.nasbackup.app.delete.PhoneFate
import io.github.dewitweb.nasbackup.app.delete.PhoneItemReport
import io.github.dewitweb.nasbackup.app.delete.PhoneTarget
import io.github.dewitweb.nasbackup.app.delete.NasCopyUnrecorded
import io.github.dewitweb.nasbackup.app.delete.NasDeleteBusy
import io.github.dewitweb.nasbackup.app.delete.NasDeleteRefused
import io.github.dewitweb.nasbackup.app.delete.NasDeleteUnknown
import io.github.dewitweb.nasbackup.app.delete.SoleCopyKeep
import io.github.dewitweb.nasbackup.app.delete.SoleCopyKept
import io.github.dewitweb.nasbackup.app.delete.TrashUnknown
import io.github.dewitweb.nasbackup.app.delete.TrashedWithoutBackup
import io.github.dewitweb.nasbackup.app.delete.batchFinishedText
import io.github.dewitweb.nasbackup.app.delete.finishedMessage
import io.github.dewitweb.nasbackup.app.delete.NasKeepReason
import io.github.dewitweb.nasbackup.app.delete.PhoneChoice
import io.github.dewitweb.nasbackup.app.delete.PhoneChoiceDialog
import io.github.dewitweb.nasbackup.app.delete.PhoneCopiesDialog
import io.github.dewitweb.nasbackup.app.delete.PhoneCopyChoice
import io.github.dewitweb.nasbackup.core.media.RemoveResultUnknown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class DeleteDialogsTest {
    @get:Rule
    val compose = createComposeRule()

    private val chosen = mutableListOf<Any>()
    private var dismissed = 0

    private fun ask(question: DeleteDecision.NeedsChoice) = compose.setContent {
        PhoneChoiceDialog(question, onChoose = { chosen += it }, onDismiss = { dismissed++ })
    }

    @Test
    fun ask_dialog_offers_both_options_with_hints() {
        ask(DeleteDecision.NeedsChoice(notOnNas = true, nasKeep = NasKeepReason.NOT_BACKED_UP))
        compose.onNodeWithText("Nog niet veilig op de NAS").assertExists()
        compose.onNodeWithText("NAS-kopie blijft: nog niet veilig op de NAS").assertExists()
        compose.onNodeWithTag("choicePhoneOnly").assertIsEnabled()
        compose.onNodeWithTag("choicePhoneAndNas").assertIsEnabled().performClick()
        assertEquals(listOf<Any>(PhoneChoice.PHONE_AND_NAS), chosen)
    }

    @Test
    fun ask_dialog_without_problems_shows_no_hints() {
        ask(DeleteDecision.NeedsChoice(notOnNas = false, nasKeep = null))
        compose.onNodeWithText("Nog niet veilig op de NAS").assertDoesNotExist()
        compose.onNodeWithText("NAS-kopie blijft", substring = true).assertDoesNotExist()
        compose.onNodeWithTag("choicePhoneOnly").performClick()
        assertEquals(listOf<Any>(PhoneChoice.PHONE_ONLY), chosen)
    }

    @Test
    fun ask_dialog_names_a_locked_NAS_copy_and_cancel_chooses_nothing() {
        ask(DeleteDecision.NeedsChoice(notOnNas = false, nasKeep = NasKeepReason.LOCKED))
        compose.onNodeWithText("NAS-kopie blijft: vergrendeld").assertExists()
        compose.onNodeWithText("Annuleren").performClick()
        assertEquals(1, dismissed)
        assertEquals(emptyList<Any>(), chosen)
    }

    @Test
    fun phone_copies_dialog_disables_deleting_from_the_phone_when_not_allowed() {
        compose.setContent { PhoneCopiesDialog("/photo/2026/a.jpg", canDeleteFromPhone = false, onChoose = { chosen += it }, onDismiss = { dismissed++ }) }
        compose.onNodeWithText("a.jpg").assertExists()
        compose.onNodeWithText("/photo/2026").assertExists()
        // Every choice deletes the NAS file, and the dialog says so.
        compose.onNodeWithText("Bij elke keuze hieronder wordt het bestand op de NAS verwijderd.", substring = true).assertExists()
        compose.onNodeWithTag("choiceDeleteFromPhone").assertIsNotEnabled()
        compose.onNodeWithTag("choiceExclude").performClick()
        assertEquals(listOf<Any>(PhoneCopyChoice.KEEP_EXCLUDED), chosen)
    }

    @Test
    fun NAS_confirmation_names_the_file_and_only_its_button_confirms() {
        compose.setContent { ConfirmNasDialog("/photo/2026/a.jpg", onConfirm = { chosen += "nas" }, onDismiss = { dismissed++ }) }
        compose.onNodeWithText("a.jpg").assertExists()
        compose.onNodeWithText("Annuleren").performClick()
        assertEquals(1, dismissed)
        assertEquals(emptyList<Any>(), chosen)
        compose.onNodeWithText("Van NAS verwijderen").performClick()
        assertEquals(listOf<Any>("nas"), chosen)
    }

    @Test
    fun grouped_ask_dialog_shows_what_each_answer_does_for_the_whole_selection() {
        val phoneOnly = BatchSummary(3, 0, emptyMap(), mapOf(BatchSkip.LOCKED to 1))
        val phoneAndNas = BatchSummary(3, 2, mapOf(NasKeepReason.SHARED to 1), mapOf(BatchSkip.LOCKED to 1))
        compose.setContent { BatchChoiceDialog(BatchDecision.NeedsChoice(phoneOnly, phoneAndNas), onChoose = { chosen += it }, onDismiss = { dismissed++ }) }
        compose.onNodeWithText("4 items verwijderen").assertExists()
        compose.onNodeWithText("2 bestanden van de NAS", substring = true).assertExists()
        compose.onNodeWithText("NAS-kopie blijft bij 1: andere back-upgegevens in de app verwijzen naar dit NAS-bestand", substring = true).assertExists()
        compose.onAllNodesWithText("1 vergrendeld, niet verwijderd.", substring = true).assertCountEquals(2)
        compose.onNodeWithTag("choicePhoneAndNas").performClick()
        assertEquals(listOf<Any>(PhoneChoice.PHONE_AND_NAS), chosen)
    }

    @Test
    fun grouped_result_reports_partial_counts_honestly() {
        val plan = BatchPlan(
            listOf(DeletePlan(phone = listOf(PhoneTarget("media:1", "u1"), PhoneTarget("media:2", "u2"), PhoneTarget("media:3", "u3")), nasPath = "/a.jpg")),
        )
        val report = BatchReport(
            phone = listOf(
                PhoneItemReport("media:1", PhoneFate.TRASHED, BatchNote.UPDATE_PENDING),
                PhoneItemReport("media:2", PhoneFate.NOT_RUN, BatchNote.UPDATE_PENDING),
                PhoneItemReport("media:3", PhoneFate.UNCONFIRMED),
            ),
            nas = listOf(NasFileReport("/a.jpg", false, BatchNote.UPDATE_PENDING)),
        )
        val resources = ApplicationProvider.getApplicationContext<Context>().resources
        assertEquals(
            "1 staat in de prullenbak van de telefoon. 1 is niet verwijderd en staat nog op de telefoon. " +
                "Van 1 is niet bekend of het in de prullenbak staat; kijk in de prullenbak van Android. 1 bestand op de NAS bewaard. " +
                "1 verwijdering is niet in de app vastgelegd; de volgende controle werkt dit bij. " +
                "Er wordt een app-update geïnstalleerd; probeer de rest na de update opnieuw.",
            batchFinishedText(resources, BatchNotice.Finished(plan, report)),
        )
    }

    @Test
    fun grouped_result_tells_why_items_without_a_proven_backup_stay_or_must_be_restored() {
        val plans = (1..5).map { DeletePlan(phone = listOf(PhoneTarget("media:$it", "u$it")), requireBackup = true) }
        fun text(vararg items: PhoneItemReport) =
            batchFinishedText(ApplicationProvider.getApplicationContext<Context>().resources, BatchNotice.Finished(BatchPlan(plans), BatchReport(items.toList(), emptyList())))
        val changed = PhoneItemReport("media:1", PhoneFate.SKIPPED, BatchNote.CHANGED)
        val unproven = "is na de back-up gewijzigd of staat niet meer veilig op de NAS; wacht op de back-up."

        // Trying again at once does not help before the next backup.
        assertEquals("1 is niet verwijderd en staat nog op de telefoon. 1 $unproven", text(changed))
        assertEquals(
            "2 staan in de prullenbak van de telefoon. 2 zijn niet verwijderd en staan nog op de telefoon. 1 $unproven " +
                "Van 1 wordt de NAS-kopie nu verwijderd. " +
                "1 staat in de prullenbak zonder bewezen back-up van deze versie; zet het terug uit de prullenbak om het te bewaren. " +
                "Selecteer ze opnieuw om het nog eens te proberen.",
            text(
                changed, PhoneItemReport("media:2", PhoneFate.SKIPPED, BatchNote.NAS_DELETING), PhoneItemReport("media:3", PhoneFate.TRASHED),
                PhoneItemReport("media:4", PhoneFate.TRASHED, BatchNote.NOT_BACKED_UP),
            ),
        )
    }

    @Test
    fun single_result_names_a_missing_backup_proof() {
        val plan = DeletePlan(phone = listOf(PhoneTarget("media:1", "u1")), requireBackup = true)
        fun message(trashed: Boolean, cause: Throwable) = finishedMessage(DeleteResult(plan, DeleteOutcome.Failed(trashed, cause)))
        assertEquals(R.string.delete_backup_unproven, message(false, BackupUnproven(BatchNote.CHANGED)))
        assertEquals(R.string.delete_nas_deleting, message(false, BackupUnproven(BatchNote.NAS_DELETING)))
        assertEquals(R.string.delete_nas_delete_open, message(false, BackupUnproven(BatchNote.NAS_DELETE_OPEN)))
        assertEquals(R.string.delete_trash_unknown, message(false, TrashUnknown(null)))
        assertEquals(R.string.delete_nas_in_use, message(false, NasDeleteRefused(phoneCopyGone = false)))
        assertEquals(R.string.delete_phone_copies_gone, message(false, NasDeleteRefused(phoneCopyGone = true)))
        assertEquals(R.string.delete_trashed_without_backup, message(true, TrashedWithoutBackup()))
    }

    @Test
    fun a_NAS_delete_without_an_answer_or_a_record_never_says_that_the_photo_is_kept() {
        fun message(cause: Throwable) = finishedMessage(DeleteResult(DeletePlan(nasPath = "/a.jpg"), DeleteOutcome.Failed(false, cause)))
        assertEquals(R.string.delete_nas_unknown, message(NasDeleteUnknown(IllegalStateException())))
        assertEquals(R.string.delete_nas_unrecorded, message(NasCopyUnrecorded(IllegalStateException())))
        assertEquals(R.string.delete_nas_still_there, message(RemoveResultUnknown(IllegalStateException("refused"))))
        assertEquals(
            mapOf(
                SoleCopyKeep.LOCKED to R.string.gallery_locked, SoleCopyKeep.CHANGED to R.string.delete_nas_changed,
                SoleCopyKeep.RESTORING to R.string.delete_nas_restoring, SoleCopyKeep.ORIGINAL to R.string.nas_original_changed,
            ),
            SoleCopyKeep.entries.associateWith { message(SoleCopyKept(it)) },
        )
        val stillThere = ApplicationProvider.getApplicationContext<Context>().getString(message(RemoveResultUnknown(IllegalStateException("timeout"))))
        assertTrue(stillThere, "De NAS kan het verwijderen later nog afmaken." in stillThere)
        assertEquals(R.string.delete_nas_busy, message(NasDeleteBusy("A backup runs")))
        assertEquals(R.string.delete_failed_nas, message(IllegalStateException("offline")))
    }
}
