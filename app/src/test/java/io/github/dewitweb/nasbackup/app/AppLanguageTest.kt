// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app

import android.app.Notification
import android.os.LocaleList
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.testing.WorkManagerTestInitHelper
import io.github.dewitweb.nasbackup.app.backup.BackupNotifications
import io.github.dewitweb.nasbackup.app.settings.AppLanguage
import io.github.dewitweb.nasbackup.app.settings.LanguageStore
import io.github.dewitweb.nasbackup.app.settings.SettingsRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The app language through the real app: phone set to English, the app chooses Dutch until the user picks English. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "en")
class AppLanguageTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<NasBackupApp>()
    private val originalLocales = LocaleList.getDefault()

    // The settings DataStore is shared by the whole test process (see RiskGateTest); start without acceptance, restore after.
    @Suppress("UNCHECKED_CAST")
    private val store = SettingsRepository::class.java.getDeclaredField("store")
        .apply { isAccessible = true }.get(app.container.settings) as DataStore<Preferences>
    private var acceptedBefore = false

    @Before
    fun setUp() = runBlocking {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        acceptedBefore = app.container.settings.riskAccepted.first()
        store.edit { it.remove(RISK_ACCEPTED_VERSION) }
        Unit
    }

    @After
    fun tearDown() = runBlocking {
        if (acceptedBefore) app.container.settings.acceptRisk() else store.edit { it.remove(RISK_ACCEPTED_VERSION) }
        LocaleList.setDefault(originalLocales)
    }

    private fun notificationTitle() =
        BackupNotifications.attention(app, "x").extras.getCharSequence(Notification.EXTRA_TITLE).toString()

    private fun waitForTag(tag: String) = compose.waitUntil(5_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun `Dutch by default, choosing English switches screens and notifications at once and is kept`() {
        assertEquals("Backup vraagt aandacht", notificationTitle())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForTag("riskConsent")
            compose.onNodeWithText("Waarschuwing: gebruik op eigen risico").assertExists()
            compose.onNodeWithTag("riskAccept").performScrollTo().performClick()
            waitForTag("tab:SETTINGS")
            compose.onNodeWithTag("tab:SETTINGS").performClick()
            compose.onNodeWithText("Taal").assertExists()
            compose.onNodeWithTag("language:NL").assertIsSelected()

            compose.onNodeWithTag("language:EN").performScrollTo().performClick()
            waitForTag("language:EN")
            compose.onNodeWithText("Language").assertExists()
            compose.onNodeWithTag("language:EN").assertIsSelected()
            compose.onNodeWithText("Settings").assertExists()
            assertEquals("Backup needs attention", notificationTitle())

            scenario.recreate()
            waitForTag("language:EN")
            compose.onNodeWithText("Language").assertExists()
            compose.onNodeWithTag("language:EN").assertIsSelected()
        }
        assertEquals(AppLanguage.EN, LanguageStore.load(app))
    }

    @Test
    fun `on a later start the risk warning is shown in the saved language`() {
        LanguageStore.save(app, AppLanguage.EN)
        ActivityScenario.launch(MainActivity::class.java).use {
            waitForTag("riskConsent")
            compose.onNodeWithText("Warning: use at your own risk").assertExists()
            compose.onNodeWithText("I do not agree").performScrollTo().assertExists()
        }
        assertEquals("Backup needs attention", notificationTitle())
    }

    private companion object {
        val RISK_ACCEPTED_VERSION = intPreferencesKey("risk_accepted_version")
    }
}
