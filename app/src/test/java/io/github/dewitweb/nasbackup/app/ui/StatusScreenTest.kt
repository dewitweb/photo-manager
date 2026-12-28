// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.backup.VerifyResult
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.settings.BackupTargetState
import io.github.dewitweb.nasbackup.app.status.StatusScreen
import io.github.dewitweb.nasbackup.app.status.StatusUiState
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
        compose.onNodeWithText("DCIM/a.jpg").assertIsDisplayed()
        compose.onNodeWithText("timeout").assertIsDisplayed()

        compose.onNodeWithTag("retryFailed").performClick()
        compose.onNodeWithTag("backupNow").performClick()
        assertEquals(listOf("retry", "backup"), clicks)
    }

    @Test
    fun backup_is_disabled_without_configuration_or_permission() {
        show(StatusUiState(configured = false), permission = false)
        compose.onNodeWithTag("backupNow").assertIsNotEnabled()
        compose.onNodeWithTag("grantPermission").performClick()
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
    fun verify_nas_is_disabled_while_checking() {
        show(StatusUiState(configured = true, verifying = true))
        compose.onNodeWithTag("verifyNas").assertIsNotEnabled()
    }
}
