// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.dbbackup.DbBackupDialogs
import io.github.dewitweb.nasbackup.app.dbbackup.DbBackupMessage
import io.github.dewitweb.nasbackup.app.dbbackup.DbBackupUiState
import io.github.dewitweb.nasbackup.app.dbbackup.SnapshotChoice
import io.github.dewitweb.nasbackup.app.dbbackup.SnapshotEntry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class DbBackupDialogsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val choice = SnapshotChoice(emptyList(), offer = true, installId = "id", scope = "scope")
    private var state by mutableStateOf(DbBackupUiState(choice = choice))
    private var cancelled = 0
    private var declined = 0

    private fun show() = compose.setContent {
        DbBackupDialogs(
            state, onRestore = {}, onDecline = { declined++ }, onRetryOffer = {}, onCloseOffer = {}, onOpenSettings = {},
            onResolveUnmatched = { _, _ -> }, onDismissMessage = {}, onCancelRestoreWait = { cancelled++ },
        )
    }

    @Test
    fun `a waiting restore says so and can be cancelled, a running one not`() {
        state = state.copy(busy = true, waiting = true)
        show()
        compose.onNodeWithText("Er loopt een back-up. Het terugzetten begint vanzelf als die klaar is.").assertIsDisplayed()
        compose.onNodeWithTag("dbRestoreDecline").assertDoesNotExist()
        compose.onNodeWithTag("dbRestoreCancelWait").performClick()
        assertEquals(1 to 0, cancelled to declined)

        state = state.copy(waiting = false)
        compose.waitForIdle()
        compose.onNodeWithTag("dbRestoreWaiting").assertDoesNotExist()
        compose.onNodeWithTag("dbRestoreCancelWait").assertDoesNotExist()
        compose.onNodeWithTag("dbRestoreDecline").assertIsNotEnabled()
    }

    @Test
    fun `regression - another database backup cannot be selected while an action is busy`() {
        val entry = SnapshotEntry("one", Instant.parse("2026-05-01T10:00:00Z"), null, SnapshotEntry.Compatibility.COMPATIBLE)
        state = DbBackupUiState(choice = choice.copy(snapshots = listOf(entry)))
        show()
        compose.onNodeWithTag("snapshot:one").assertIsEnabled()
        compose.onNode(isSelectable()).assertIsEnabled()

        state = state.copy(busy = true, waiting = true)
        compose.waitForIdle()
        compose.onNodeWithTag("snapshot:one").assertIsNotEnabled()
        compose.onNode(isSelectable()).assertIsNotEnabled()
    }

    @Test
    fun `changed NAS settings say that nothing was restored`() {
        state = DbBackupUiState(message = DbBackupMessage.RestoreTargetChanged)
        show()
        compose.onNodeWithText("De NAS-instellingen zijn intussen gewijzigd. Er is niets teruggezet. Kies opnieuw een database-back-up.").assertIsDisplayed()
    }
}
