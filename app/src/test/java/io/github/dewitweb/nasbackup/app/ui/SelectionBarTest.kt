// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.gallery.SelectionBar
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class SelectionBarTest {
    @get:Rule
    val compose = createComposeRule()

    private val events = mutableListOf<String>()

    @Test
    fun restore_icon_has_the_restore_to_phone_label_and_calls_back() {
        compose.setContent { SelectionBar(count = 1, onShare = {}, onCancel = {}, onRestore = { events += "restore" }) }
        compose.onNodeWithContentDescription("Terugzetten naar telefoon").assertIsDisplayed().performClick()
        assertEquals(listOf("restore"), events)
    }

    @Test
    fun restore_icon_is_disabled_without_a_selection() {
        compose.setContent { SelectionBar(count = 0, onShare = {}, onCancel = {}, onRestore = {}) }
        compose.onNodeWithTag("selectionRestore").assertIsNotEnabled()
    }

    @Test
    fun restore_icon_is_disabled_while_restore_is_not_enabled() {
        compose.setContent { SelectionBar(count = 2, onShare = {}, onCancel = {}, onRestore = {}, restoreEnabled = false) }
        compose.onNodeWithTag("selectionRestore").assertIsNotEnabled()
    }

    @Test
    fun restore_icon_is_hidden_without_a_restore_callback() {
        compose.setContent { SelectionBar(count = 1, onShare = {}, onCancel = {}) }
        compose.onNodeWithTag("selectionRestore").assertDoesNotExist()
        compose.onNodeWithTag("selectionShare").assertIsDisplayed()
    }
}
