// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import android.content.Context
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
import io.github.dewitweb.nasbackup.app.delete.ChangedWhileWaiting
import io.github.dewitweb.nasbackup.app.delete.ConfirmNasDialog
import io.github.dewitweb.nasbackup.app.delete.DeleteDecision
import io.github.dewitweb.nasbackup.app.delete.DeleteOutcome
import io.github.dewitweb.nasbackup.app.delete.DeletePlan
import io.github.dewitweb.nasbackup.app.delete.DeleteResult
import io.github.dewitweb.nasbackup.app.delete.DeletionController
import io.github.dewitweb.nasbackup.app.delete.NasFileReport
import io.github.dewitweb.nasbackup.app.delete.OriginalDialog
import io.github.dewitweb.nasbackup.app.delete.PhoneFate
import io.github.dewitweb.nasbackup.app.delete.PhoneItemReport
import io.github.dewitweb.nasbackup.app.delete.PhoneItemState
import io.github.dewitweb.nasbackup.app.delete.PhoneTarget
import io.github.dewitweb.nasbackup.app.delete.NasCopyUnrecorded
import io.github.dewitweb.nasbackup.app.delete.NasDeleteBusy
import io.github.dewitweb.nasbackup.app.delete.NasDeleteRefused
import io.github.dewitweb.nasbackup.app.delete.NasDeleteOpen
import io.github.dewitweb.nasbackup.app.delete.NasDeleteUnknown
import io.github.dewitweb.nasbackup.app.delete.SoleCopyKeep
import io.github.dewitweb.nasbackup.app.delete.SoleCopyKept
import io.github.dewitweb.nasbackup.app.delete.TrashUnknown
import io.github.dewitweb.nasbackup.app.delete.TrashedWithoutBackup
import io.github.dewitweb.nasbackup.app.delete.batchFinishedText
import io.github.dewitweb.nasbackup.app.delete.finishedMessage
import io.github.dewitweb.nasbackup.app.delete.showBatchNotices
import io.github.dewitweb.nasbackup.app.delete.showDeletionNotices
import io.github.dewitweb.nasbackup.app.delete.scheduledMessage
import io.github.dewitweb.nasbackup.app.delete.NasKeepReason
import io.github.dewitweb.nasbackup.app.delete.PhoneChoice
import io.github.dewitweb.nasbackup.app.delete.PhoneChoiceDialog
import io.github.dewitweb.nasbackup.app.delete.PhoneCopiesDialog
import io.github.dewitweb.nasbackup.app.delete.PhoneCopyChoice
import io.github.dewitweb.nasbackup.core.media.RecycleBin
import io.github.dewitweb.nasbackup.core.media.RemoveResultUnknown
import io.github.dewitweb.nasbackup.core.remote.RemoveRefusedException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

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
        compose.setContent { PhoneCopiesDialog("/photo/2026/a.jpg", canDeleteFromPhone = false, RecycleBin.UNKNOWN, onChoose = { chosen += it }, onDismiss = { dismissed++ }) }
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
        compose.setContent { ConfirmNasDialog("/photo/2026/a.jpg", RecycleBin.UNKNOWN, onConfirm = { chosen += "nas" }, onDismiss = { dismissed++ }) }
        compose.onNodeWithText("a.jpg").assertExists()
        compose.onNodeWithText("Annuleren").performClick()
        assertEquals(1, dismissed)
        assertEquals(emptyList<Any>(), chosen)
        compose.onNodeWithText("Van NAS verwijderen").performClick()
        assertEquals(listOf<Any>("nas"), chosen)
    }

    private val dutchBinTexts = mapOf(
        RecycleBin.UNKNOWN to "Het NAS-bestand wordt mogelijk definitief verwijderd.",
        RecycleBin.FOUND to "Op de NAS is een prullenbakmap gevonden. Als de prullenbak uit staat, wordt het NAS-bestand definitief verwijderd.",
        RecycleBin.NOT_FOUND to "Op de NAS is geen prullenbak gevonden. Het NAS-bestand wordt mogelijk definitief verwijderd.",
    )
    private val englishBinTexts = mapOf(
        RecycleBin.UNKNOWN to "The delete of the NAS file can be permanent.",
        RecycleBin.FOUND to "A recycle bin folder was found on the NAS. If the recycle bin is off, the delete of the NAS file is permanent.",
        RecycleBin.NOT_FOUND to "No recycle bin was found on the NAS. The delete of the NAS file can be permanent.",
    )

    /** Shows [dialog] for each result: the text changes, and no button moves. */
    private fun assertTellsAboutTheRecycleBin(
        buttons: Int,
        texts: Map<RecycleBin, String> = dutchBinTexts,
        permanent: String = "definitief",
        dialog: @Composable (RecycleBin) -> Unit,
    ) {
        var bin by mutableStateOf(RecycleBin.UNKNOWN)
        compose.setContent { dialog(bin) }
        fun buttons() = compose.onAllNodes(hasClickAction()).let { all ->
            all.assertCountEquals(buttons)
            List(buttons) { all[it].getUnclippedBoundsInRoot() }
        }
        val before = buttons()
        texts.forEach { (result, text) ->
            bin = result
            compose.onNodeWithTag("recycleBinText").assertTextEquals(text)
            compose.onAllNodesWithText(permanent, substring = true).assertCountEquals(1)
            assertEquals("$result", before, buttons())
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun NAS_confirmation_tells_about_the_recycle_bin_without_moving_its_buttons() =
        assertTellsAboutTheRecycleBin(buttons = 2) { ConfirmNasDialog("/photo/2026/a.jpg", it, onConfirm = {}, onDismiss = {}) }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun original_dialog_tells_about_the_recycle_bin_without_moving_its_buttons() =
        assertTellsAboutTheRecycleBin(buttons = 2) { OriginalDialog("/photo/2026/a.jpg", it, onConfirm = {}, onDismiss = {}) }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun phone_copies_dialog_tells_about_the_recycle_bin_without_moving_its_buttons() =
        assertTellsAboutTheRecycleBin(buttons = 4) { PhoneCopiesDialog("/photo/2026/a.jpg", canDeleteFromPhone = true, it, onChoose = {}, onDismiss = {}) }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en")
    fun NAS_confirmation_in_English_does_not_move_its_buttons() =
        assertTellsAboutTheRecycleBin(2, englishBinTexts, "permanent") { ConfirmNasDialog("/photo/2026/a.jpg", it, onConfirm = {}, onDismiss = {}) }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en")
    fun original_dialog_in_English_does_not_move_its_buttons() =
        assertTellsAboutTheRecycleBin(2, englishBinTexts, "permanent") { OriginalDialog("/photo/2026/a.jpg", it, onConfirm = {}, onDismiss = {}) }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en")
    fun phone_copies_dialog_in_English_does_not_move_its_buttons() = assertTellsAboutTheRecycleBin(4, englishBinTexts, "permanent") {
        PhoneCopiesDialog("/photo/2026/a.jpg", canDeleteFromPhone = true, it, onChoose = {}, onDismiss = {})
    }

    /** The whole button is on the screen and takes a tap; [scroll]: it is in the part of the dialog that scrolls. */
    private fun tapReachable(text: String, scroll: Boolean = false) {
        val button = compose.onNode(hasText(text) and hasClickAction())
        if (scroll) button.performScrollTo()
        assertEquals(text, button.getUnclippedBoundsInRoot(), button.getBoundsInRoot())
        button.performClick()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "nl-w320dp-h480dp", fontScale = 2f)
    fun NAS_confirmation_on_a_small_screen_with_a_large_font_keeps_its_buttons_reachable() {
        compose.setContent {
            assertEquals(2f, LocalDensity.current.fontScale)
            ConfirmNasDialog("/photo/2026/a.jpg", RecycleBin.FOUND, onConfirm = { chosen += "nas" }, onDismiss = { dismissed++ })
        }
        tapReachable("Van NAS verwijderen")
        tapReachable("Annuleren")
        assertEquals(listOf<Any>("nas") to 1, chosen to dismissed)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "nl-w320dp-h480dp", fontScale = 2f)
    fun original_dialog_on_a_small_screen_with_a_large_font_keeps_its_buttons_reachable() {
        compose.setContent {
            OriginalDialog("/photo/2026/a.jpg", RecycleBin.FOUND, onConfirm = { chosen += "original" }, onDismiss = { dismissed++ })
        }
        tapReachable("Origineel verwijderen")
        tapReachable("Annuleren")
        assertEquals(listOf<Any>("original") to 1, chosen to dismissed)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "nl-w320dp-h480dp", fontScale = 2f)
    fun phone_copies_dialog_on_a_small_screen_with_a_large_font_keeps_every_choice_reachable() {
        compose.setContent {
            PhoneCopiesDialog("/photo/2026/a.jpg", canDeleteFromPhone = true, RecycleBin.FOUND, onChoose = { chosen += it }, onDismiss = { dismissed++ })
        }
        tapReachable("Ook van de telefoon verwijderen", scroll = true)
        tapReachable("Op telefoon houden, niet meer back-uppen", scroll = true)
        tapReachable("Op telefoon houden, volgende keer weer back-uppen", scroll = true)
        tapReachable("Annuleren")
        assertEquals(PhoneCopyChoice.entries.toSet() - PhoneCopyChoice.KEEP_WHILE_EXCLUDED to 1, chosen.toSet() to dismissed)
    }

    @Test
    fun a_NAS_delete_is_not_announced_as_permanent() {
        val text = ApplicationProvider.getApplicationContext<Context>().getString(scheduledMessage(DeletePlan(nasPath = "/a.jpg")))
        assertEquals("Van NAS verwijderd", text)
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
        val unproven = "is na de back-up gewijzigd of staat niet meer veilig op de NAS; wacht op de back-up. Ontbreekt de NAS-kopie, kies dan eerst Opnieuw back-uppen bij Status."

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
        assertEquals(R.string.delete_nas_refused, message(RemoveRefusedException("permission denied")))
        assertEquals(R.string.delete_nas_still_open, message(NasDeleteOpen()))
        assertEquals(R.string.delete_nas_busy, message(NasDeleteBusy("A backup runs")))
        assertEquals(R.string.delete_failed_nas, message(IllegalStateException("offline")))
    }

    @Test
    fun phone_copies_dialog_does_not_offer_a_new_backup_of_an_excluded_photo() {
        compose.setContent {
            PhoneCopiesDialog("/photo/a.jpg", canDeleteFromPhone = true, RecycleBin.UNKNOWN, onChoose = { chosen += it }, onDismiss = {}, canBackUpAgain = false, whileExcluded = true)
        }
        compose.onNodeWithTag("choiceBackUpAgain").assertDoesNotExist()
        compose.onNodeWithTag("choiceExclude").assertDoesNotExist()
        compose.onNodeWithTag("choiceDeleteFromPhone").assertExists()
        compose.onNodeWithText("Op telefoon houden, geen back-up zolang de foto is uitgesloten").performScrollTo().performClick()
        assertEquals(listOf<Any>(PhoneCopyChoice.KEEP_WHILE_EXCLUDED), chosen)
    }

    @Test
    fun a_waiting_single_and_grouped_delete_each_show_their_own_undo_after_the_return() = runTest {
        val visible = MutableStateFlow(false)
        val state = PhoneItemState(trashed = false, size = 1, modifiedAt = 1)
        val ran = mutableListOf<Any>()
        val controller = DeletionController(
            backgroundScope,
            { ran += it; DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false) },
            visible = visible,
            phoneState = { uris -> uris.associateWith { state } },
            undoMillis = 5_000,
            executeBatch = { ran += it; BatchReport(emptyList(), emptyList()) },
        )
        val snackbar = SnackbarHostState()
        val resources = ApplicationProvider.getApplicationContext<Context>().resources
        backgroundScope.launch { showDeletionNotices(controller, snackbar, resources) }
        backgroundScope.launch { showBatchNotices(controller, snackbar, resources) }
        val single = DeletePlan(phone = listOf(PhoneTarget("media:1", "u1")))
        val group = BatchPlan(listOf(DeletePlan(phone = listOf(PhoneTarget("media:2", "u2")))))
        controller.schedule(single)
        controller.scheduleBatch(group)
        advanceTimeBy(60_000)
        snackbar.currentSnackbarData?.dismiss()
        runCurrent()
        assertNull(snackbar.currentSnackbarData)

        visible.value = true
        advanceTimeBy(4_000)
        val first = snackbar.currentSnackbarData!!
        assertEquals(resources.getString(R.string.delete_scheduled_phone), first.visuals.message)
        first.performAction()
        runCurrent()
        assertEquals(setOf("media:2"), controller.hidden.value)
        val second = snackbar.currentSnackbarData!!
        assertEquals("Ongedaan maken", second.visuals.actionLabel)
        second.performAction()
        runCurrent()
        assertEquals(emptySet<String>(), controller.hidden.value)
        advanceTimeBy(60_000)
        assertTrue(ran.isEmpty())
    }

    private val resources get() = ApplicationProvider.getApplicationContext<Context>().resources
    private val single = DeletePlan(phone = listOf(PhoneTarget("media:1", "u1")))
    private val group = BatchPlan(listOf(DeletePlan(phone = listOf(PhoneTarget("media:2", "u2")))))
    private val ran = mutableListOf<Any>()

    private fun TestScope.deletions(outcome: DeleteOutcome = DeleteOutcome.Done(phoneTrashed = true, nasDeleted = false)) = DeletionController(
        backgroundScope, { ran += it; outcome }, visible = MutableStateFlow(true), phoneState = { emptyMap() }, undoMillis = 5_000,
        executeBatch = { ran += it; BatchReport(emptyList(), emptyList()) },
    )

    /** A screen that shows the notices until [leave]; the next one is the recreated screen. */
    private inner class Screen(private val test: TestScope, deletions: DeletionController) {
        private val snackbar = SnackbarHostState()
        private val job = test.backgroundScope.launch {
            launch { showDeletionNotices(deletions, snackbar, resources) }
            launch { showBatchNotices(deletions, snackbar, resources) }
        }
        val message get() = test.runCurrent().let { snackbar.currentSnackbarData }

        suspend fun leave() = job.cancelAndJoin()
    }

    private fun scheduleEach(test: suspend TestScope.(schedule: (DeletionController) -> Any?, plan: Any) -> Unit) {
        listOf<Pair<(DeletionController) -> Any?, Any>>({ c: DeletionController -> c.schedule(single) } to single, { c: DeletionController -> c.scheduleBatch(group) } to group)
            .forEach { (schedule, plan) ->
                ran.clear()
                runTest { test(schedule, plan) }
            }
    }

    @Test
    fun regression_a_recreated_screen_offers_undo_until_the_unchanged_undo_time_ends() = scheduleEach { schedule, plan ->
        val deletions = deletions()
        val before = Screen(this, deletions)
        schedule(deletions)
        val text = before.message!!.visuals.message
        advanceTimeBy(3_000)
        before.leave()
        val after = Screen(this, deletions)
        assertEquals(text to "Ongedaan maken", after.message!!.visuals.let { it.message to it.actionLabel })
        advanceTimeBy(1_999)
        val late = after.message!!
        assertTrue(ran.isEmpty())
        advanceTimeBy(2)
        assertNull(after.message)
        late.performAction()
        assertNull(after.message)
        advanceTimeBy(60_000)
        assertEquals(listOf(plan), ran)
        after.leave()
        assertNull(Screen(this, deletions).message)
    }

    @Test
    fun regression_undo_on_a_recreated_screen_cancels_the_delete() = scheduleEach { schedule, _ ->
        val deletions = deletions()
        val before = Screen(this, deletions)
        schedule(deletions)
        advanceTimeBy(3_000)
        before.leave()
        val after = Screen(this, deletions)
        after.message!!.performAction()
        assertNull(after.message)
        assertEquals(emptySet<String>(), deletions.hidden.value)
        advanceTimeBy(60_000)
        assertTrue(ran.isEmpty())
        after.leave()
        assertNull(Screen(this, deletions).message)
    }

    @Test
    fun a_delete_that_ended_or_was_scheduled_between_two_screens_shows_at_most_one_message() = scheduleEach { schedule, _ ->
        val deletions = deletions()
        val before = Screen(this, deletions)
        schedule(deletions)
        advanceTimeBy(4_000)
        before.leave()
        advanceTimeBy(2_000)
        assertEquals(1, ran.size)
        Screen(this, deletions).also { assertNull(it.message) }.leave()

        schedule(deletions)
        val after = Screen(this, deletions)
        after.message!!.dismiss()
        assertNull(after.message)
    }

    @Test
    fun regression_the_first_screen_offers_undo_again_when_a_second_one_closed() = scheduleEach { schedule, plan ->
        val deletions = deletions()
        val first = Screen(this, deletions)
        Screen(this, deletions).also { assertNull(it.message) }.leave()
        schedule(deletions)
        assertEquals("Ongedaan maken", first.message!!.visuals.actionLabel)
        first.message!!.performAction()
        assertNull(first.message)

        // The second screen closes while its message can still be undone.
        val second = Screen(this, deletions)
        second.message
        schedule(deletions)
        assertEquals("Ongedaan maken", second.message!!.visuals.actionLabel)
        assertNull(first.message)
        advanceTimeBy(3_000)
        second.leave()
        assertEquals("Ongedaan maken", first.message!!.visuals.actionLabel)
        advanceTimeBy(1_999)
        assertTrue(ran.isEmpty())
        advanceTimeBy(2)
        assertNull(first.message)
        advanceTimeBy(60_000)
        assertEquals(listOf(plan), ran)
    }

    @Test
    fun a_recreated_screen_shows_the_newest_of_a_single_and_a_grouped_delete() = runTest {
        for (groupFirst in listOf(true, false)) {
            val deletions = deletions()
            val before = Screen(this, deletions)
            if (groupFirst) deletions.scheduleBatch(group) else deletions.schedule(single)
            before.message
            if (groupFirst) deletions.schedule(single) else deletions.scheduleBatch(group)
            val text = before.message!!.visuals.message
            before.leave()
            val after = Screen(this, deletions)
            assertEquals(text, after.message!!.visuals.message)
            after.message!!.performAction()
            after.message
            assertEquals(if (groupFirst) setOf("media:2") else setOf("media:1"), deletions.hidden.value)
            after.leave()
        }
    }

    @Test
    fun regression_a_failed_delete_is_told_after_a_recreation_until_its_message_was_seen() = runTest {
        val failed = resources.getString(R.string.delete_failed)
        val deletions = deletions(DeleteOutcome.Failed(phoneTrashed = false))
        val before = Screen(this, deletions)
        deletions.schedule(single)
        advanceTimeBy(4_000)
        before.leave()
        advanceTimeBy(2_000)
        val second = Screen(this, deletions)
        assertEquals(failed, second.message!!.visuals.message)
        // Recreated while the message shows.
        second.leave()
        val third = Screen(this, deletions)
        assertEquals(failed, third.message!!.visuals.message)
        third.message!!.dismiss()
        assertNull(third.message)
        third.leave()
        assertNull(Screen(this, deletions).message)
        assertEquals(listOf<Any>(single), ran)
    }

    @Test
    fun a_grouped_delete_of_which_an_item_changed_while_waiting_says_that_nothing_was_deleted() {
        val plan = BatchPlan(listOf(DeletePlan(phone = listOf(PhoneTarget("media:1", "u1")), nasPath = "/a.jpg")))
        val report = BatchReport.none(plan, PhoneFate.NOT_RUN, BatchNote.CHANGED, ChangedWhileWaiting())
        val resources = ApplicationProvider.getApplicationContext<Context>().resources
        assertEquals(resources.getString(R.string.delete_batch_changed_waiting), batchFinishedText(resources, BatchNotice.Finished(plan, report)))
    }
}
