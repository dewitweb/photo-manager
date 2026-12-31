// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.backup.VerifyResult
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.settings.BackupTargetState
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareProblem
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareSummary
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareWait
import io.github.dewitweb.nasbackup.app.status.StatusScreen
import io.github.dewitweb.nasbackup.app.status.StatusUiState
import io.github.dewitweb.nasbackup.app.status.WaitingReason
import io.github.dewitweb.nasbackup.app.status.verifyText
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class StatusScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val clicks = mutableListOf<String>()

    private fun show(state: StatusUiState, permission: Boolean = true, target: BackupTargetState = BackupTargetState.READY) = compose.setContent {
        StatusScreen(
            state = state,
            hasMediaPermission = permission,
            onRequestPermission = { clicks += "permission" },
            onOpenSettings = { clicks += "settings" },
            onBackupNow = { clicks += "backup" },
            onRetryFailed = { clicks += "retry" },
            onVerifyNas = { clicks += "verify" },
            onShowMissing = { clicks += "missing" },
            onShowDifferences = { clicks += "differences" },
            target = target,
            onRetrySharedCopies = { clicks += "retryShared" },
            onDismissSharedCopies = { clicks += "dismissShared" },
        )
    }

    @Test
    fun copies_to_the_shared_folder_that_wait_or_failed_are_told_with_the_reason() {
        show(StatusUiState(configured = true, sharedCopies = ShareSummary(2, 1, ShareWait.NEEDS_WIFI, listOf(ShareProblem.NAME_TAKEN))))
        compose.onNodeWithTag("statusList").performScrollToNode(hasTestTag("sharedCopies"))
        compose.onNodeWithTag("sharedCopiesWaiting").assertTextEquals("2 foto's en video's wachten. De app wacht op wifi zonder datalimiet.")
        compose.onNodeWithTag("sharedCopiesFailed")
            .assertTextEquals("1 foto of video is mislukt. De naam werd steeds door een ander bestand gebruikt. Probeer het opnieuw.")
        compose.onNodeWithTag("sharedCopiesRetry").performClick()
        assertEquals(listOf("retryShared"), clicks)
    }

    @Test
    fun an_unknown_reason_does_not_promise_that_copying_goes_on_now() {
        show(StatusUiState(configured = true, sharedCopies = ShareSummary(waiting = 1)))
        compose.onNodeWithTag("statusList").performScrollToNode(hasTestTag("sharedCopies"))
        compose.onNodeWithTag("sharedCopiesWaiting").assertTextEquals("1 foto of video wacht. De app kopieert op de achtergrond zodra dat kan.")
    }

    @Test
    fun failed_copies_for_an_earlier_shared_folder_are_apart_and_can_be_hidden() {
        show(
            StatusUiState(
                configured = true,
                sharedCopies = ShareSummary(failedElsewhere = 2, problemsElsewhere = listOf(ShareProblem.FOLDER_CHANGED), canDismissElsewhere = true),
            ),
        )
        compose.onNodeWithTag("statusList").performScrollToNode(hasTestTag("sharedCopies"))
        compose.onNodeWithTag("sharedCopiesElsewhere").assertTextEquals(
            "2 foto's en video's zijn mislukt voor een eerdere NAS of gedeelde map. De gedeelde map in de instellingen is een andere dan bij je keuze. " +
                "Kies de foto opnieuw om die naar deze map te kopiëren.",
        )
        compose.onNodeWithTag("sharedCopiesRetry").assertDoesNotExist()
        compose.onNodeWithTag("sharedCopiesDismiss").performClick()
        assertEquals(listOf("dismissShared"), clicks)
    }

    @Test
    fun regression_without_a_shared_folder_failed_copies_are_told_but_cannot_be_hidden() {
        show(StatusUiState(configured = true, sharedCopies = ShareSummary(failedElsewhere = 2, problemsElsewhere = listOf(ShareProblem.NAS_ERROR))))
        compose.onNodeWithTag("statusList").performScrollToNode(hasTestTag("sharedCopies"))
        compose.onNodeWithTag("sharedCopiesElsewhere").assertExists()
        compose.onNodeWithTag("sharedCopiesDismiss").assertDoesNotExist()
    }

    @Test
    fun without_waiting_or_failed_shared_copies_nothing_is_told() {
        show(StatusUiState(configured = true, done = 1))
        compose.onNodeWithTag("sharedCopies").assertDoesNotExist()
    }

    @Test
    fun differences_are_always_reachable_also_without_missing_files() {
        show(StatusUiState(configured = true, done = 3))

        compose.onNodeWithTag("countMissing").assertDoesNotExist()
        compose.onNodeWithTag("showDifferences").performClick()
        assertEquals(listOf("differences"), clicks)
    }

    @Test
    fun a_shared_folder_that_stops_the_backup_is_named() {
        show(StatusUiState(sharedDirProblem = NasSettings.Problem.SHARED_DIR_OVERLAP))
        compose.onNodeWithText("De gedeelde map en een back-upmap zijn gelijk", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Stel eerst de verbinding met je NAS in.").assertDoesNotExist()
    }

    @Test
    fun without_a_NAS_invites_to_set_one_up_instead_of_showing_counts() {
        show(StatusUiState(done = 10), target = BackupTargetState.NONE)

        compose.onNodeWithTag("setUpNas").assertIsDisplayed()
        compose.onNodeWithTag("countDone").assertDoesNotExist()
        compose.onNodeWithTag("backupNow").assertDoesNotExist()
        compose.onNodeWithText("Naar instellingen").performClick()
        assertEquals(listOf("settings"), clicks)
    }

    @Test
    fun shows_counts_and_failed_files_and_retries() {
        val failed = BackupFileEntity("media:1", "media", "u", "a.jpg", "DCIM/a.jpg", 1, 1, 1, BackupStatus.FAILED, lastError = "timeout")
        show(StatusUiState(configured = true, done = 10, pending = 2, failed = 1, failedFiles = listOf(failed)))

        compose.onNodeWithTag("countDone").assertTextEquals("10")
        compose.onNodeWithTag("countPending").assertTextEquals("2")
        compose.onNodeWithTag("countFailed").assertTextEquals("1")
        compose.onNodeWithTag("statusList").performScrollToNode(hasText("timeout"))
        compose.onNodeWithText("DCIM/a.jpg").assertIsDisplayed()
        compose.onNodeWithText("timeout").assertIsDisplayed()

        compose.onNodeWithTag("statusList").performScrollToNode(hasTestTag("retryFailed"))
        compose.onNodeWithTag("retryFailed").performClick()
        compose.onNodeWithTag("backupNow").performClick()
        assertEquals(listOf("retry", "backup"), clicks)
    }

    @Test
    fun last_verification_count_is_separate_from_safely_on_nas() {
        show(StatusUiState(configured = true, done = 3, onNasAtVerification = 7))
        compose.onNodeWithTag("countDone").assertTextEquals("3")
        compose.onNodeWithTag("countOnNasAtVerification").assertTextEquals("7")
        compose.onNodeWithText("Op NAS (laatste controle)").assertIsDisplayed()
    }

    @Test
    fun last_verification_count_is_unknown_before_a_check() {
        show(StatusUiState(configured = true))
        compose.onNodeWithTag("countOnNasAtVerification").assertTextEquals("Onbekend")
    }

    @Test
    fun status_actions_remain_reachable_with_the_verification_count() {
        show(StatusUiState(configured = true, done = 3, onNasAtVerification = 7, failed = 1, missing = 2))
        val list = compose.onNodeWithTag("statusList")
        for ((tag, action) in listOf(
            "showMissing" to "missing", "backupNow" to "backup", "retryFailed" to "retry",
            "verifyNas" to "verify", "showDifferences" to "differences",
        )) {
            list.performScrollToNode(hasTestTag(tag))
            compose.onNodeWithTag(tag).performClick()
            assertEquals(action, clicks.last())
        }
    }

    @Test
    fun backup_is_disabled_without_configuration_or_permission() {
        show(StatusUiState(configured = false), permission = false)
        compose.onNodeWithTag("statusList").performScrollToNode(hasTestTag("backupNow"))
        compose.onNodeWithTag("backupNow").assertIsNotEnabled()
        compose.onNodeWithTag("statusList").performScrollToNode(hasTestTag("grantPermission"))
        compose.onNodeWithTag("grantPermission").performClick()
        compose.onNodeWithTag("statusList").performScrollToNode(hasText("Naar instellingen"))
        compose.onNodeWithText("Naar instellingen").performClick()
        assertEquals(listOf("permission", "settings"), clicks)
    }

    @Test
    fun shows_progress_while_running_and_disables_backup_now() {
        show(StatusUiState(configured = true, running = 3 to 8))
        compose.onNodeWithTag("running").assertTextEquals("Bezig: 3 van 8")
        compose.onNodeWithTag("backupNow").assertIsNotEnabled()
    }

    @Test
    fun shows_waiting_for_conditions() {
        show(StatusUiState(configured = true, waiting = true))
        compose.onNodeWithTag("waiting").assertIsDisplayed()
        compose.onNodeWithTag("backupNow").assertIsEnabled()
    }

    @Test
    fun verify_nas_is_clickable_and_shows_the_result() {
        show(StatusUiState(configured = true, verifyResult = VerifyResult.Checked(checked = 10, missing = 2)))
        compose.onNodeWithTag("verifyNas").performClick()
        assertEquals(listOf("verify"), clicks)
        compose.onNodeWithTag("verifyResult").assertTextEquals("2 bestanden ontbreken op de NAS. Ze worden alleen opnieuw geback-upt als je dat kiest.")
    }

    @Test
    fun files_in_an_earlier_nas_folder_have_their_own_line() {
        show(StatusUiState(configured = true, done = 3, inOtherFolder = 4))
        compose.onNodeWithTag("countDone").assertTextEquals("3")
        compose.onNodeWithTag("countOtherFolder").assertTextEquals("4")
        compose.onNodeWithText("In een eerdere NAS-map").assertIsDisplayed()
    }

    @Test
    fun no_line_for_an_earlier_nas_folder_without_such_files() {
        show(StatusUiState(configured = true, done = 3))
        compose.onNodeWithTag("countOtherFolder").assertDoesNotExist()
    }

    @Test
    fun verify_result_never_says_all_files_are_there_when_some_were_not_checked() {
        var result by mutableStateOf(VerifyResult.Checked(checked = 0, missing = 0, notChecked = 2))
        compose.setContent { Text(verifyText(result), Modifier.testTag("text")) }
        val notChecked = "2 bestanden zijn niet gecontroleerd. Ze horen bij een andere NAS-map, of hun map is er nu niet."
        compose.onNodeWithTag("text").assertTextEquals(notChecked)
        result = VerifyResult.Checked(checked = 5, missing = 0, notChecked = 2)
        compose.onNodeWithTag("text").assertTextEquals("5 gecontroleerde bestanden staan nog op de NAS. $notChecked")
        result = VerifyResult.Checked(checked = 5, missing = 3, notChecked = 2)
        compose.onNodeWithTag("text").assertTextEquals("3 bestanden ontbreken op de NAS. Ze worden alleen opnieuw geback-upt als je dat kiest. $notChecked")
        result = VerifyResult.Checked(checked = 5, missing = 0)
        compose.onNodeWithTag("text").assertTextEquals("Alle 5 geback-upte bestanden staan nog op de NAS.")
    }

    @Test
    fun verify_nas_is_disabled_while_checking() {
        show(StatusUiState(configured = true, verifying = true))
        compose.onNodeWithTag("verifyNas").assertIsNotEnabled()
    }

    @Test
    fun waiting_shows_the_low_battery_with_its_percentage_above_backup_now() {
        show(
            StatusUiState(configured = true, waiting = true, waitingReasons = listOf(WaitingReason.BatteryLow(1))),
        )
        compose.onNodeWithTag("waitingBattery").assertTextEquals(
            "Batterij te laag (1%). De back-up start vanzelf als de telefoon verder is opgeladen.",
        )
        compose.onNodeWithTag("waitingNeutral").assertDoesNotExist()
        compose.onNodeWithTag("waitingWifi").assertDoesNotExist()
    }

    @Test
    fun waiting_shows_only_the_missing_conditions() {
        show(
            StatusUiState(
                configured = true,
                waiting = true,
                waitingReasons = listOf(WaitingReason.NoWifi, WaitingReason.NotCharging),
            ),
        )
        compose.onNodeWithTag("waitingWifi").assertTextEquals("Wacht op wifi zonder datalimiet. De back-up start vanzelf als die er is.")
        compose.onNodeWithTag("waitingCharging").assertTextEquals(
            "Wacht op opladen. De back-up start vanzelf als de telefoon oplaadt.",
        )
        compose.onNodeWithTag("waitingBattery").assertDoesNotExist()
        compose.onNodeWithTag("waitingNeutral").assertDoesNotExist()
    }

    @Test
    fun waiting_without_a_missing_condition_shows_the_neutral_text() {
        show(StatusUiState(configured = true, waiting = true))
        compose.onNodeWithTag("waiting").assertIsDisplayed()
        compose.onNodeWithTag("waitingNeutral").assertTextEquals("De back-up staat klaar en start vanzelf.")
    }
}
