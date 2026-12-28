// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.settings.RiskConsentGate
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class RiskConsentScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private var accepted = 0
    private var declined = 0

    private fun show(state: Boolean?) = compose.setContent {
        RiskConsentGate(accepted = state, onAccept = { accepted++ }, onDecline = { declined++ }) { Text("app content") }
    }

    @Test
    fun `while the choice is loading only a progress indicator is shown`() {
        show(null)
        compose.onNodeWithTag("riskConsentLoading").assertExists()
        compose.onNodeWithText("app content").assertDoesNotExist()
        compose.onNodeWithTag("riskConsent").assertDoesNotExist()
    }

    @Test
    fun `the warning shows the exact texts and hides the app until accepted`() {
        show(false)
        compose.onNodeWithText("app content").assertDoesNotExist()
        compose.onNodeWithText(
            "De ontwikkelaar aanvaardt geen enkele aansprakelijkheid voor verlies van gegevens, foto\'s of video\'s door het gebruik van deze app. Gebruik is geheel op eigen risico.",
        ).assertIsDisplayed()
        compose.onNodeWithText("onafhankelijke, volledige backup", substring = true).assertExists()
        compose.onNodeWithText("Ik ben bekend met de risico's van gegevensverlies door gebruik van deze app en aanvaard deze")
            .performScrollTo().performClick()
        assertEquals(1 to 0, accepted to declined)
    }

    @Test
    fun `declining or going back never accepts`() {
        show(false)
        compose.onNodeWithText("Ik ga niet akkoord").performScrollTo().performClick()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(0 to 2, accepted to declined)
        compose.onNodeWithText("app content").assertDoesNotExist()
    }

    @Test
    fun `the app is shown once accepted`() {
        show(true)
        compose.onNodeWithText("app content").assertIsDisplayed()
        compose.onNodeWithTag("riskConsent").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en")
    fun `the English warning is shown in English`() {
        show(false)
        compose.onNodeWithText("The developer accepts no liability whatsoever for loss of data, photos or videos caused by using this app. Use is entirely at your own risk.", substring = false).assertIsDisplayed()
        compose.onNodeWithText("I do not agree").performScrollTo().assertIsDisplayed()
    }
}
