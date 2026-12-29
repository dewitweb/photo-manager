// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.settings.ExclusionsEntry
import io.github.dewitweb.nasbackup.app.settings.ExclusionsSummary
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class ExclusionsEntryTest {
    @get:Rule
    val compose = createComposeRule()

    private var opened = 0

    private fun show(summary: ExclusionsSummary?) {
        compose.setContent { ExclusionsEntry(summary, onOpen = { opened++ }) }
    }

    @Test
    fun `while loading the row shows no summary, not an error`() {
        show(null)

        compose.onNodeWithTag("menu:EXCLUSIONS").assertIsDisplayed()
        compose.onAllNodesWithText("Niet te lezen").assertCountEquals(0)
        compose.onAllNodesWithText("Niets uitgesloten").assertCountEquals(0)
    }

    @Test
    fun `unreadable exclusions say they cannot be read`() {
        show(ExclusionsSummary.Unreadable)

        compose.onNodeWithText("Niet te lezen").assertIsDisplayed()
    }

    @Test
    fun `no rules and no damaged entries say nothing is excluded`() {
        show(ExclusionsSummary.Counts(rules = 0, damaged = 0))

        compose.onNodeWithText("Niets uitgesloten").assertIsDisplayed()
    }

    @Test
    fun `rules are counted`() {
        show(ExclusionsSummary.Counts(rules = 2, damaged = 0))

        compose.onNodeWithText("2 regels").assertIsDisplayed()
    }

    @Test
    fun `only damaged entries are said to be damaged, not as nothing excluded`() {
        show(ExclusionsSummary.Counts(rules = 0, damaged = 1))

        compose.onNodeWithText("1 beschadigde uitsluiting").assertIsDisplayed()
        compose.onAllNodesWithText("Niets uitgesloten").assertCountEquals(0)
    }

    @Test
    fun `rules and damaged entries are both shown`() {
        show(ExclusionsSummary.Counts(rules = 2, damaged = 1))

        compose.onNodeWithText("2 regels, 1 beschadigde uitsluiting").assertIsDisplayed()
    }

    @Test
    fun `the row opens the exclusions screen`() {
        show(ExclusionsSummary.Counts(rules = 1, damaged = 0))

        compose.onNodeWithTag("menu:EXCLUSIONS").performClick()

        assertEquals(1, opened)
    }
}
