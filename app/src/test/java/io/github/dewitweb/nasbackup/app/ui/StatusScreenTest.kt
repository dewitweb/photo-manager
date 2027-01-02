// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import android.content.Context
import android.provider.Settings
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
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.backup.VerifyResult
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.settings.BackupTargetState
import io.github.dewitweb.nasbackup.app.status.BackupAnswer
import io.github.dewitweb.nasbackup.app.status.BackupQuestion
import io.github.dewitweb.nasbackup.app.status.BackupQuestionDialog
import io.github.dewitweb.nasbackup.app.status.StatusScreen
import io.github.dewitweb.nasbackup.app.status.StatusUiState
import io.github.dewitweb.nasbackup.app.status.VerifyLosses
import io.github.dewitweb.nasbackup.app.status.WaitingReason
import io.github.dewitweb.nasbackup.app.status.millisToNextDay
import io.github.dewitweb.nasbackup.app.status.verifiedAtText
import io.github.dewitweb.nasbackup.app.status.verifyText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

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
        )
    }

    @Test
    fun differences_are_always_reachable_also_without_missing_files() {
        show(StatusUiState(configured = true, done = 3))

        compose.onNodeWithTag("countMissing").assertDoesNotExist()
        compose.onNodeWithTag("showDifferences").performClick()
        assertEquals(listOf("differences"), clicks)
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
        show(StatusUiState(configured = true, verifyResult = VerifyResult.Checked(checked = 10, missing = 2), verifyLosses = VerifyLosses(missing = 2)))
        compose.onNodeWithTag("verifyNas").performClick()
        assertEquals(listOf("verify"), clicks)
        compose.onNodeWithTag("verifyResult").assertTextEquals("2 bestanden ontbreken op de NAS. Ze worden alleen opnieuw geback-upt als je dat kiest.")
    }

    private val checked = VerifyResult.Checked(checked = 10, missing = 0)
    private val twoPm = LocalDateTime.of(2027, 1, 2, 14, 5)

    @Test
    fun regression_the_result_tells_when_the_check_ended() {
        val locale = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("nl"))
        Settings.System.putString(ApplicationProvider.getApplicationContext<Context>().contentResolver, Settings.System.TIME_12_24, "24")
        try {
            val at = ZonedDateTime.now().minusDays(1).withHour(14).withMinute(5)
            show(StatusUiState(configured = true, verifyResult = checked, verifiedAt = at.toInstant().toEpochMilli()))
            compose.onNodeWithTag("statusList").performScrollToNode(hasTestTag("verifiedAt"))
            compose.onNodeWithTag("verifyResult").assertTextEquals("Alle 10 geback-upte bestanden staan nog op de NAS.")
            val day = at.format(DateTimeFormatter.ofPattern("d MMMM", Locale.forLanguageTag("nl")))
            compose.onNodeWithTag("verifiedAt").assertTextEquals("Gecontroleerd op $day om 14:05.")
        } finally {
            Locale.setDefault(locale)
        }
    }

    @Test
    fun regression_the_time_of_a_check_gets_its_date_at_midnight_while_the_screen_is_open() {
        val locale = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("nl"))
        Settings.System.putString(ApplicationProvider.getApplicationContext<Context>().contentResolver, Settings.System.TIME_12_24, "24")
        try {
            val at = LocalDateTime.of(2027, 1, 2, 23, 50).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            // The screen opens at 23:59.
            val opened = compose.mainClock.currentTime
            val clock = { at + 9 * 60_000 + compose.mainClock.currentTime - opened }
            compose.setContent { Text(verifiedAtText(at, clock), Modifier.testTag("text")) }
            compose.mainClock.advanceTimeBy(58_000)
            compose.onNodeWithTag("text").assertTextEquals("Gecontroleerd om 23:50.")

            compose.mainClock.advanceTimeBy(3_000)
            compose.onNodeWithTag("text").assertTextEquals("Gecontroleerd op 2 januari om 23:50.")
        } finally {
            Locale.setDefault(locale)
        }
    }

    @Test
    fun the_next_day_starts_at_local_midnight_also_when_the_clock_changes() {
        fun hours(zone: String, year: Int, month: Int, day: Int) = ZoneId.of(zone).let {
            millisToNextDay(LocalDate.of(year, month, day).atStartOfDay(it).toInstant().toEpochMilli(), it) / 3_600_000.0
        }
        assertEquals(24.0, hours("Europe/Amsterdam", 2027, 1, 2), 0.0)
        assertEquals(23.0, hours("Europe/Amsterdam", 2027, 3, 28), 0.0)
        assertEquals(25.0, hours("Europe/Amsterdam", 2027, 10, 31), 0.0)
        // Here the clock went from 0:00 to 1:00, so that day started at 1:00.
        assertEquals(24.0, hours("America/Sao_Paulo", 2018, 11, 3), 0.0)
        assertEquals(23.0, hours("America/Sao_Paulo", 2018, 11, 4), 0.0)
    }

    private fun timesIn(language: String): List<String> {
        val locale = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag(language))
        try {
            val texts = mutableListOf<String>()
            compose.setContent {
                texts.clear()
                for (today in listOf(twoPm.toLocalDate(), twoPm.toLocalDate().plusDays(1))) {
                    for (hours24 in listOf(true, false)) texts += verifiedAtText(twoPm, today, hours24)
                }
            }
            compose.waitForIdle()
            return texts
        } finally {
            Locale.setDefault(locale)
        }
    }

    @Test
    fun the_time_of_a_check_has_the_date_only_when_it_was_not_today() {
        val (today, today12, later, later12) = timesIn("nl")
        assertEquals("Gecontroleerd om 14:05.", today)
        assertEquals("Gecontroleerd op 2 januari om 14:05.", later)
        assertTrue(today12, Regex("Gecontroleerd om 2:05\\W[pP]\\.?[mM]\\.").matches(today12))
        assertTrue(later12, Regex("Gecontroleerd op 2 januari om 2:05\\W[pP]\\.?[mM]\\.").matches(later12))
    }

    @Test
    @Config(qualifiers = "en")
    fun the_time_of_a_check_in_English() {
        val (today, today12, later, _) = timesIn("en")
        assertEquals("Checked at 14:05.", today)
        assertEquals("Checked on 2 January at 14:05.", later)
        assertTrue(today12, Regex("Checked at 2:05\\W[pP][mM]\\.").matches(today12))
    }

    @Test
    fun a_result_that_says_nothing_has_no_time() {
        show(StatusUiState(configured = true, verifyResult = VerifyResult.Checked(checked = 3, missing = 3), verifyAllBothGone = false, verifiedAt = 1_000))
        compose.onNodeWithTag("verifiedAt").assertDoesNotExist()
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
        compose.setContent { Text(verifyText(result, VerifyLosses(missing = result.missing)), Modifier.testTag("text")) }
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
    fun excluded_files_have_their_own_counts_and_are_told_apart_from_missing_ones() {
        show(StatusUiState(configured = true, excluded = 4, excludedNasGone = 2, verifyResult = VerifyResult.Checked(checked = 10, missing = 2), verifyLosses = VerifyLosses(excluded = 2)))
        compose.onNodeWithTag("countExcluded").assertTextEquals("4")
        compose.onNodeWithTag("countExcludedNasGone").assertTextEquals("2")
        compose.onNodeWithTag("countMissing").assertDoesNotExist()
        compose.onNodeWithTag("showMissing").performClick()
        assertEquals(listOf("missing"), clicks)
        compose.onNodeWithTag("statusList").performScrollToNode(hasTestTag("verifyResult"))
        compose.onNodeWithTag("verifyResult").assertTextEquals(
            "8 gecontroleerde bestanden staan nog op de NAS. Van 2 uitgesloten bestanden is de NAS-kopie verdwenen. " +
                "Ze worden niet opnieuw geback-upt zolang ze zijn uitgesloten.",
        )
    }

    @Test
    fun excluded_files_in_an_earlier_folder_have_their_own_count_and_unchecked_files_are_still_told() {
        show(
            StatusUiState(
                configured = true, excludedInOtherFolder = 3, verifyLosses = VerifyLosses(excluded = 2),
                verifyResult = VerifyResult.Checked(checked = 10, missing = 2, notChecked = 3),
            ),
        )
        compose.onNodeWithTag("countExcludedOtherFolder").assertTextEquals("3")
        compose.onNodeWithTag("countOtherFolder").assertDoesNotExist()
        compose.onNodeWithTag("statusList").performScrollToNode(hasTestTag("verifyResult"))
        val resources = ApplicationProvider.getApplicationContext<android.content.Context>().resources
        compose.onNodeWithTag("verifyResult").assertTextEquals(
            resources.getQuantityString(R.plurals.status_verify_present, 8, 8) + " " +
                resources.getQuantityString(R.plurals.status_verify_excluded, 2, 2) + " " +
                resources.getQuantityString(R.plurals.status_verify_not_checked, 3, 3),
        )
    }

    @Test
    fun confirmed_files_gone_from_both_are_not_told_and_not_counted_as_checked() {
        show(StatusUiState(configured = true, verifyResult = VerifyResult.Checked(checked = 1099, missing = 522)))
        compose.onNodeWithTag("verifyResult").assertTextEquals("Alle 577 geback-upte bestanden staan nog op de NAS.")
    }

    @Test
    fun unconfirmed_files_gone_from_both_are_told_and_the_found_ones_are_not_called_all() {
        show(
            StatusUiState(
                configured = true, verifyResult = VerifyResult.Checked(checked = 10, missing = 3), verifyLosses = VerifyLosses(bothGone = 3),
            ),
        )
        compose.onNodeWithTag("statusList").performScrollToNode(hasTestTag("verifyResult"))
        compose.onNodeWithTag("verifyResult").assertTextEquals(
            "7 gecontroleerde bestanden staan nog op de NAS. " +
                "3 bestanden staan niet meer op de NAS en ook niet meer op de telefoon. De app kan ze niet herstellen.",
        )
    }

    @Test
    fun missing_excluded_and_gone_from_both_files_are_told_apart() {
        show(
            StatusUiState(
                configured = true, verifyResult = VerifyResult.Checked(checked = 20, missing = 6),
                verifyLosses = VerifyLosses(missing = 2, excluded = 2, bothGone = 1),
            ),
        )
        compose.onNodeWithTag("statusList").performScrollToNode(hasTestTag("verifyResult"))
        compose.onNodeWithTag("verifyResult").assertTextEquals(
            "2 bestanden ontbreken op de NAS. Ze worden alleen opnieuw geback-upt als je dat kiest. " +
                "Van 2 uitgesloten bestanden is de NAS-kopie verdwenen. Ze worden niet opnieuw geback-upt zolang ze zijn uitgesloten. " +
                "1 bestand staat niet meer op de NAS en ook niet meer op de telefoon. De app kan het niet herstellen.",
        )
    }

    @Test
    fun without_a_backed_up_file_to_check_the_result_says_so() {
        var result by mutableStateOf(VerifyResult.Checked(checked = 3, missing = 3))
        compose.setContent { Text(verifyText(result), Modifier.testTag("text")) }
        compose.onNodeWithTag("text").assertTextEquals("Er zijn geen geback-upte bestanden om te controleren.")
        result = VerifyResult.Checked(checked = 0, missing = 0)
        compose.onNodeWithTag("text").assertTextEquals("Er zijn geen geback-upte bestanden om te controleren.")
    }

    @Test
    fun regression_a_check_that_found_none_of_its_files_shows_no_result_once_they_are_queued_again() {
        show(StatusUiState(configured = true, verifyResult = VerifyResult.Checked(checked = 3, missing = 3), verifyAllBothGone = false))
        compose.onNodeWithTag("verifyResult").assertDoesNotExist()
    }

    @Test
    fun a_check_of_files_gone_from_both_that_the_user_confirmed_still_says_there_is_nothing_to_check() {
        show(StatusUiState(configured = true, verifyResult = VerifyResult.Checked(checked = 3, missing = 3), verifyAllBothGone = true))
        compose.onNodeWithTag("verifyResult").assertTextEquals("Er zijn geen geback-upte bestanden om te controleren.")
    }

    @Test
    fun a_loss_that_is_not_named_keeps_the_found_ones_from_being_called_all() {
        var result by mutableStateOf(VerifyResult.Checked(checked = 10, missing = 3))
        compose.setContent { Text(verifyText(result, VerifyLosses(unnamed = 3)), Modifier.testTag("text")) }
        compose.onNodeWithTag("text").assertTextEquals("7 gecontroleerde bestanden staan nog op de NAS.")
        result = VerifyResult.Checked(checked = 3, missing = 3)
        compose.onNodeWithTag("text").assertTextEquals("0 gecontroleerde bestanden staan nog op de NAS.")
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

    private fun ask(question: BackupQuestion): List<BackupAnswer> {
        val answers = mutableListOf<BackupAnswer>()
        compose.setContent {
            StatusScreen(StatusUiState(configured = true), true, {}, {}, { clicks += "backup" }, {}, {}, question = question, onAnswer = { answers += it })
        }
        return answers
    }

    @Test
    fun the_question_about_files_missing_on_the_nas_gives_each_answer_and_starts_nothing_itself() {
        val answers = ask(BackupQuestion(listOf("a", "b")))
        compose.onNodeWithText("2 bestanden ontbreken op de NAS").assertIsDisplayed()
        compose.onNodeWithText("Ze staan nog wel op je telefoon. Wil je ze opnieuw back-uppen? Nieuwe bestanden worden in beide gevallen geback-upt.")
            .assertIsDisplayed()
        compose.onNodeWithText("De app kan niet lezen", substring = true).assertDoesNotExist()
        assertEquals(emptyList<BackupAnswer>(), answers)

        compose.onNodeWithText("Ook deze 2 back-uppen").performClick()
        compose.onNodeWithText("Deze 2 overslaan").performClick()
        compose.onNodeWithText("Annuleren").performClick()
        assertEquals(listOf(BackupAnswer.EVERYTHING, BackupAnswer.ONLY_NEW, BackupAnswer.CANCEL), answers)
        assertEquals(emptyList<String>(), clicks)
    }

    @Test
    fun the_question_about_one_file_on_the_nas_names_that_one_file() {
        ask(BackupQuestion(listOf("a")))
        compose.onNodeWithText("1 bestand ontbreekt op de NAS").assertIsDisplayed()
        compose.onNodeWithText("Het staat nog wel op je telefoon. Wil je het opnieuw back-uppen? Nieuwe bestanden worden in beide gevallen geback-upt.")
            .assertIsDisplayed()
        compose.onNodeWithText("Ook dit bestand back-uppen").assertIsDisplayed()
        compose.onNodeWithText("Dit bestand overslaan").assertIsDisplayed()
    }

    @Test
    fun the_question_about_three_files_on_the_nas_counts_them_in_the_buttons() {
        ask(BackupQuestion(listOf("a", "b", "c")))
        compose.onNodeWithText("3 bestanden ontbreken op de NAS").assertIsDisplayed()
        compose.onNodeWithText("Ook deze 3 back-uppen").assertIsDisplayed()
        compose.onNodeWithText("Deze 3 overslaan").assertIsDisplayed()
    }

    @Test
    fun the_question_tells_that_the_exclusions_cannot_be_read() {
        ask(BackupQuestion(listOf("a"), blocked = true))
        compose.onNodeWithText("De app kan niet lezen", substring = true).assertIsDisplayed()
    }

    @Test
    fun regression_the_question_does_not_promise_a_backup_of_new_files_while_the_exclusions_cannot_be_read() {
        var question by mutableStateOf(BackupQuestion(listOf("a"), blocked = true))
        compose.setContent { BackupQuestionDialog(question) {} }
        compose.onNodeWithText("Het staat nog wel op je telefoon. Wil je het opnieuw back-uppen?").assertIsDisplayed()
        question = BackupQuestion(listOf("a", "b"), blocked = true)
        compose.onNodeWithText("Ze staan nog wel op je telefoon. Wil je ze opnieuw back-uppen?").assertIsDisplayed()
    }

    @Test
    fun missing_files_are_named_without_saying_who_removed_them_and_unread_counts_are_unknown() {
        show(StatusUiState(configured = true, missing = 2, pending = null, failed = null))
        compose.onNodeWithText("Ontbrekende bestanden").assertIsDisplayed()
        compose.onNodeWithText("Ontbrekende bestanden bekijken").assertIsDisplayed()
        compose.onNodeWithTag("countPending").assertTextEquals("Onbekend")
        compose.onNodeWithTag("countFailed").assertTextEquals("Onbekend")
    }
}
