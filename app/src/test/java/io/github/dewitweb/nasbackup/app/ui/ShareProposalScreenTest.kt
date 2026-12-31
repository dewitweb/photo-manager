// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.SharedCopyState
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareDate
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareDateOrigin
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareLeftOut
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareListProblem
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareObstacle
import io.github.dewitweb.nasbackup.app.sharedcopy.SharePhoto
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareProblem
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareProposal
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareProposalScreen
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareProposalViewModel
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareScreenState
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareStatus
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareSubmission
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareSubmitResult
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareTarget
import io.github.dewitweb.nasbackup.app.sharedcopy.SharedCopyLine
import io.github.dewitweb.nasbackup.app.sharedcopy.YearFolders
import io.github.dewitweb.nasbackup.core.share.ShareLayout
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/** The proposal screen with its view model, on a small screen. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl-w320dp-h533dp")
class ShareProposalScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val zone = ZoneId.of("Europe/Amsterdam")
    private val eve = LocalDate.of(2026, 12, 31)
    private val submitted = mutableListOf<ShareProposal>()
    private var submission: (ShareProposal) -> ShareSubmission = { ShareSubmission.Done(ShareSubmitResult(it.photos.size, 0, 0, emptyList())) }
    private var check: CompletableDeferred<Unit>? = null
    private var settingsOpened = 0
    private lateinit var vm: ShareProposalViewModel

    private fun photo(key: String, day: LocalDate? = eve, suggestion: String? = null) = SharePhoto(
        key, "content://$key", "$key.jpg", 1, 1, "a".repeat(64),
        day?.let { ShareDate(it, it.atTime(12, 0).atZone(zone).toInstant(), ShareDateOrigin.FILE) }, suggestion?.let(Instant::parse),
    )

    private fun proposal(vararg photos: SharePhoto, folders: YearFolders = YearFolders.Known(emptyList()), layout: ShareLayout = ShareLayout.PER_DAY) =
        ShareProposal(ShareTarget("h", "/photos"), layout, zone, photos.toList(), years = mapOf("2026" to folders))

    private fun show(proposal: ShareProposal) {
        vm = ShareProposalViewModel(
            prepare = { _, _ -> proposal },
            listFolders = { p -> p.withYears(p.yearsToList.associateWith { YearFolders.Known(emptyList()) }) },
            submit = { p, beforeStore -> submitted += p; check?.await(); beforeStore(); submission(p) },
            startBackup = { true },
            settleMillis = 0,
        )
        compose.setContent {
            val state by vm.state.collectAsState()
            state?.let { ShareProposalScreen(it, vm::edit, vm::show, vm::confirm, vm::retry, vm::restart, vm::backUp, vm::close, vm::acknowledge, onOpenSettings = { settingsOpened++ }) }
        }
        compose.runOnUiThread { vm.start(listOf("a")) }
        compose.waitForIdle()
    }

    private fun node(tag: String) = compose.onNodeWithTag(tag)

    private fun inList(tag: String) = node("shareList").performScrollToNode(hasTestTag(tag)).let { node(tag) }

    private fun press(tag: String) = inList(tag).performClick()

    private fun folder(day: LocalDate = eve) = (vm.state.value as ShareScreenState.Editing).proposal.groups.single { it.date == day }.folder.name

    @Test
    fun a_new_folder_shows_its_number_of_photos_and_is_approved_with_one_tap() {
        show(proposal(photo("a"), photo("b")))
        inList("shareGroup:$eve")
        node("shareGroupCount:$eve").assertTextEquals("2 foto's en video's")
        node("shareGroupFolder:$eve").assertTextEquals("2026/20261231")
        node("shareGroupState:$eve").assertTextEquals("Nieuwe map")
        node("shareReason").assertDoesNotExist()
        node("shareConfirm").assertIsEnabled().assertTextContains("2 foto's en video's kopiëren").performClick()
        node("shareDoneQueued").assertTextEquals("2 kopieën wachten op kopiëren.")
        assertEquals(1, submitted.size)
        node("shareDoneClose").performClick()
        node("shareProposal").assertDoesNotExist()
    }

    @Test
    fun more_folders_for_a_day_must_be_chosen_from_and_tell_what_is_known_of_them() {
        show(proposal(photo("a"), folders = YearFolders.Known(listOf("20261231 a"), waiting = listOf("20261231 b"), failed = listOf("20261231 c"))))
        node("shareConfirm").assertIsNotEnabled()
        node("shareReason").assertTextEquals("Kies eerst een map voor donderdag 31 december 2026.")
        press("shareFolder:$eve")
        node("shareUseFolder").assertIsNotEnabled()
        node("shareOption:20261231 a").assertTextContains("Deze map staat op de NAS.")
        node("shareOption:20261231 b").assertTextContains("De map staat misschien nog niet op de NAS.", substring = true)
        node("shareOption:20261231 c").performScrollTo().assertTextContains("Kopiëren naar deze map is eerder mislukt.", substring = true).performClick()
        node("shareUseFolder").assertIsEnabled().performClick()
        assertEquals("20261231 c", folder())
        inList("shareGroupState:$eve").assertTextEquals("Kopiëren naar deze map is eerder mislukt. De map staat misschien nog niet op de NAS.")
        node("shareConfirm").assertIsEnabled()
    }

    @Test
    fun a_description_shows_the_name_the_new_folder_gets() {
        show(proposal(photo("a"), folders = YearFolders.Known(listOf("20261231 a"))))
        press("shareFolder:$eve")
        node("shareOptionNew").performClick()
        node("shareNewName").assertTextEquals("De nieuwe map heet: 20261231")
        node("shareDescription").performScrollTo().performTextInput("a/b")
        node("shareNewName").assertTextEquals("De nieuwe map heet: 20261231 a_b")
        node("shareUseFolder").performClick()
        assertEquals("20261231 a_b", folder())
    }

    @Test
    fun a_linked_folder_is_explained_and_another_one_can_be_made() {
        show(proposal(photo("a"), folders = YearFolders.Known(emptyList(), links = listOf("20261231"))))
        inList("shareGroupState:$eve").assertTextContains("koppeling (symbolische link) op de NAS: 20261231.", substring = true)
        node("shareConfirm").assertIsNotEnabled()
        press("shareFolder:$eve")
        node("shareNewName").assertTextEquals("Deze naam is een koppeling. Vul een andere omschrijving in.")
        node("shareUseFolder").assertIsNotEnabled()
        node("shareDescription").performTextInput("c")
        node("shareUseFolder").performClick()
        assertEquals("20261231 c", folder())
    }

    @Test
    fun undated_photos_are_confirmed_get_a_day_or_are_left_out() {
        show(proposal(photo("a", null, "2026-06-15T10:00:00Z"), photo("b", null), photo("c", null)))
        node("shareReason").assertTextEquals("Kies eerst een dag voor 3 foto's en video's, of laat ze weg.")
        node("shareConfirm").assertIsNotEnabled()
        inList("shareSuggestion:a")
        compose.onNodeWithText("Voorstel van de telefoon: maandag 15 juni 2026. Dit kan fout zijn.").assertExists()
        press("shareSuggestion:a")
        assertEquals("20260615", folder(LocalDate.of(2026, 6, 15)))

        node("shareSuggestion:b").assertDoesNotExist()
        press("shareDay:b")
        node("shareUseDay").assertIsNotEnabled()
        node("shareDayCancel").performClick()
        press("shareWithout:b")
        node("shareReason").assertTextEquals("Kies eerst een dag voor 1 foto of video, of laat die weg.")
        press("shareWithout:c")
        node("shareConfirm").assertIsEnabled().assertTextContains("1 foto of video kopiëren")
    }

    @Test
    fun the_month_folder_of_a_NAS_photo_is_only_a_hint() {
        show(proposal(photo("a", null).copy(nasPath = "/photo/2026/06/a.jpg", month = YearMonth.of(2026, 6))))
        inList("shareDay:a")
        compose.onNodeWithText("Geen voorstel. De map op de NAS is van juni 2026. Dat kan fout zijn.").assertExists()
        node("shareSuggestion:a").assertDoesNotExist()
        press("shareDay:a")
        node("shareUseDay").assertIsNotEnabled()
        assertTrue("the picker opens at that month", compose.onAllNodesWithText("juni 2026", ignoreCase = true).fetchSemanticsNodes().isNotEmpty())
        node("shareDayCancel").performClick()
        node("shareConfirm").assertIsNotEnabled()
    }

    @Test
    fun a_NAS_file_that_is_no_proven_backup_is_explained_without_a_backup_button() {
        show(proposal(photo("a")).copy(notShareable = listOf(ShareLeftOut("/photo/x.jpg", "x.jpg", ShareObstacle.NAS_NOT_PROVEN))))
        inList("shareObstacle:NAS_NOT_PROVEN")
        compose.onNodeWithText("De app kan niet bewijzen", substring = true).assertExists()
        node("shareBackup").assertDoesNotExist()
    }

    @Test
    fun the_day_picker_gives_the_day_that_is_shown() {
        show(proposal(photo("a", null, "2026-06-15T22:30:00Z")))
        press("shareDay:a")
        node("shareUseDay").assertIsEnabled().performClick()
        assertEquals("20260616", folder(LocalDate.of(2026, 6, 16)))
    }

    @Test
    fun selected_photos_of_a_group_can_be_left_out_or_get_another_day() {
        show(proposal(photo("a"), photo("b")))
        press("sharePhotos:$eve")
        node("shareSelectedDay").assertIsNotEnabled()
        compose.onNodeWithText("b.jpg", useUnmergedTree = true).assertExists()
        node("sharePhoto:b").assertTextContains("donderdag 31 december 2026 (uit het bestand)").performClick()
        node("shareSelectedDay").performClick()
        node("shareDayCancel").performClick()
        node("shareSelectedWithout").performClick()
        node("shareConfirm").assertTextContains("1 foto of video kopiëren")
    }

    @Test
    fun one_folder_for_everything_and_back_closes_the_page_first() {
        show(proposal(photo("a"), photo("b", eve.minusDays(1))))
        press("shareOneFolder")
        assertEquals("20261230", folder(eve.minusDays(1)))
        press("sharePhotos:${eve.minusDays(1)}")
        node("sharePhotosList").assertIsDisplayed()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        node("sharePhotosList").assertDoesNotExist()
        node("shareConfirm").assertIsEnabled()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertNull(vm.state.value)
    }

    @Test
    fun photos_that_cannot_be_copied_or_were_copied_are_apart() {
        show(
            proposal(photo("a")).copy(
                notShareable = listOf(ShareLeftOut("x", "x.jpg", ShareObstacle.NOT_BACKED_UP), ShareLeftOut("y", null, ShareObstacle.GONE)),
                alreadyWaiting = listOf(photo("w")), alreadyShared = listOf(photo("s")),
            ),
        )
        inList("shareObstacle:NOT_BACKED_UP")
        compose.onNodeWithText("Er is geen bewezen back-up van het bestand zoals het nu is.").assertExists()
        press("shareBackup")
        inList("shareBackupResult").assertTextContains("De back-up staat klaar of is bezig.", substring = true)
        node("shareBackup").assertDoesNotExist()
        inList("shareObstacle:GONE")
        inList("shareAlreadyWaiting")
        press("shareAgain:s")
        node("shareConfirm").assertTextContains("2 foto's en video's kopiëren")
    }

    @Test
    fun a_busy_NAS_keeps_the_proposal_and_offers_a_retry() {
        show(proposal(photo("a")))
        submission = { ShareSubmission.NotListed(ShareListProblem.BUSY) }
        node("shareConfirm").performClick()
        inList("shareNotice")
        node("shareNoticeText").assertTextContains("Je keuzes blijven staan.", substring = true)
        assertEquals(1, submitted.size)
        submission = { ShareSubmission.Done(ShareSubmitResult(0, 1, 1, listOf(ShareLeftOut("a", "a.jpg", ShareObstacle.CHANGED)))) }
        node("shareRetry").performClick()
        assertEquals(2, submitted.size)
        node("shareDoneQueued").assertTextEquals("Er is niets nieuws klaargezet.")
        node("shareRefused:CHANGED").assertExists()
        compose.onNodeWithText("a.jpg").assertExists()
    }

    @Test
    fun changed_folders_are_named_and_marked_and_must_be_acknowledged_with_another_button() {
        show(proposal(photo("a"), photo("b", eve.minusDays(1))))
        submission = { p -> ShareSubmission.FoldersChanged(p.withYears(mapOf("2026" to YearFolders.Known(listOf("20261231 feest"))))) }
        node("shareConfirm").performClick()
        node("shareReason").assertTextEquals("Controleer eerst de veranderde mappen, bovenaan in de lijst.")
        inList("shareChanged:$eve").assertTextEquals("donderdag 31 december 2026: 2026/20261231 feest")
        node("shareChanged:${eve.minusDays(1)}").assertDoesNotExist()
        node("shareConfirm").assertIsNotEnabled().performClick()
        inList("shareGroup:${eve.minusDays(1)}")
        node("shareGroupChanged:${eve.minusDays(1)}").assertDoesNotExist()
        inList("shareGroup:$eve")
        node("shareGroupChanged:$eve").assertTextEquals("Deze map is veranderd.")
        assertEquals(1, submitted.size)

        press("shareAcknowledge")
        node("shareChanged").assertDoesNotExist()
        node("shareReason").assertDoesNotExist()
        assertEquals(1, submitted.size)
        node("shareConfirm").assertIsEnabled().performClick()
        assertEquals(2, submitted.size)
    }

    @Test
    fun back_stops_a_check_and_keeps_the_proposal() {
        check = CompletableDeferred()
        show(proposal(photo("a")))
        node("shareConfirm").performClick()
        node("shareConfirm").assertIsNotEnabled()
        node("shareClose").assertIsEnabled()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        inList("shareNoticeText").assertTextEquals("Je hebt het klaarzetten gestopt. Er is niets klaargezet.")
        node("shareConfirm").assertIsEnabled()
    }

    @Test
    fun a_login_problem_offers_the_settings_and_keeps_the_edits() {
        show(proposal(photo("a")))
        compose.runOnUiThread { vm.edit { it.withNewFolder(eve, "feest") } }
        submission = { ShareSubmission.NotListed(ShareListProblem.NEEDS_USER) }
        node("shareConfirm").performClick()
        press("shareOpenSettings")
        assertEquals(1, settingsOpened)
        assertEquals("20261231 feest", folder())
    }

    @Test
    fun a_changed_target_offers_only_to_start_again() {
        show(proposal(photo("a")))
        submission = { ShareSubmission.NotListed(ShareListProblem.TARGET_CHANGED) }
        node("shareConfirm").performClick()
        inList("shareNotice")
        node("shareRetry").assertDoesNotExist()
        node("shareRestart").performClick()
        node("shareNotice").assertDoesNotExist()
        assertTrue(vm.state.value is ShareScreenState.Editing)
    }

    @Test
    fun a_month_has_a_fixed_folder() {
        show(proposal(photo("a"), photo("b", eve.minusDays(3)), layout = ShareLayout.PER_MONTH))
        val month = eve.withDayOfMonth(1)
        inList("shareGroupFolder:$month").assertTextEquals("2026/12")
        node("shareGroupState:$month").assertTextEquals("De app maakt deze map als die nog niet bestaat.")
        node("shareFolder:$month").assertDoesNotExist()
        node("shareOneFolder").assertDoesNotExist()
        node("shareConfirm").assertIsEnabled()
    }

    @Test
    fun the_line_of_a_photo_tells_its_status_and_offers_a_retry_only_after_a_failure() {
        val retried = mutableListOf<String>()
        compose.setContent {
            Column {
                SharedCopyLine("w", ShareStatus(SharedCopyState.PENDING, null, false)) { retried += "w" }
                SharedCopyLine("d", ShareStatus(SharedCopyState.DONE, null, true)) { retried += "d" }
                SharedCopyLine("f", ShareStatus(SharedCopyState.FAILED, ShareProblem.REFUSED, false)) { retried += "f" }
                SharedCopyLine("g", ShareStatus(SharedCopyState.SOURCE_GONE, ShareProblem.SOURCE_CHANGED, false)) { retried += "g" }
            }
        }
        node("viewerSharedCopy:w").assertTextEquals("Wacht op kopiëren naar de gedeelde map.")
        node("viewerSharedCopy:d").assertTextEquals("Eerder gekopieerd naar de gedeelde map. De datum van de kopie kon niet worden gezet.")
        node("viewerSharedCopy:f").assertTextEquals("Kopiëren naar de gedeelde map is mislukt. De app mag op deze plaats in de gedeelde map niet schrijven.")
        node("viewerSharedCopy:g")
            .assertTextEquals("Niet gekopieerd naar de gedeelde map. Het bestand is veranderd na je keuze. Kies het opnieuw.")
        for (id in listOf("w", "d", "g")) node("viewerSharedCopyRetry:$id").assertDoesNotExist()
        node("viewerSharedCopyRetry:f").performClick()
        assertEquals(listOf("f"), retried)
    }
}
