// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.settings.SettingsPage
import io.github.dewitweb.nasbackup.app.settings.SettingsScreen
import io.github.dewitweb.nasbackup.app.settings.SettingsUiState
import io.github.dewitweb.nasbackup.app.sharedcopy.ProposalWaits
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class ProposalWaitsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val events = mutableListOf<String>()

    private fun back() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    @Test
    fun regression_back_on_the_settings_returns_to_the_proposal_after_their_own_pages() {
        var waits by mutableStateOf(false)
        compose.setContent {
            BackHandler { events += "leave" }
            Column {
                ProposalWaits(waits, onReturn = { events += "return" })
                SettingsScreen(
                    SettingsUiState(loaded = true), onEdit = {}, onAddFolder = {}, onRemoveFolder = {}, onSave = {}, onTest = {}, onConfirmHostKey = {},
                    onDismissTestResult = {}, initialPage = SettingsPage.CONNECTION,
                )
            }
        }
        compose.onNodeWithTag("proposalWaits").assertDoesNotExist()
        waits = true
        compose.waitForIdle()
        back()
        assertEquals("the page goes back to the menu", emptyList<String>(), events)
        compose.onNodeWithTag("settingsBack").assertDoesNotExist()
        back()
        assertEquals(listOf("return"), events)
        compose.onNodeWithText("Terug naar voorstel").performClick()
        assertEquals(listOf("return", "return"), events)
        waits = false
        compose.waitForIdle()
        back()
        assertEquals("leave", events.last())
    }
}
