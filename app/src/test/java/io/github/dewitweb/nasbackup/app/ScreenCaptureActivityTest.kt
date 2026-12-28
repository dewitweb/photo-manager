// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app

import android.view.WindowManager
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.testing.WorkManagerTestInitHelper
import io.github.dewitweb.nasbackup.app.settings.SecretCipher
import io.github.dewitweb.nasbackup.app.settings.SettingsRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class ScreenCaptureActivityTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<NasBackupApp>()
    private val delegate = AppContainer::class.java.getDeclaredField("riskAccepted\$delegate").apply { isAccessible = true }
    private lateinit var originalDelegate: Any
    private var originalChoice = true

    @Before
    fun setUp() = runBlocking {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        originalDelegate = delegate.get(app.container)
        delegate.set(app.container, lazyOf(MutableStateFlow<Boolean?>(true)))
        originalChoice = app.container.settings.blockScreenCapture.first()
        app.container.settings.setBlockScreenCapture(false)
    }

    @After
    fun tearDown() = runBlocking {
        app.container.settings.setBlockScreenCapture(originalChoice)
        delegate.set(app.container, originalDelegate)
    }

    private fun secure(activity: MainActivity) =
        activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    private fun waitForTag(tag: String) =
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    private fun waitForFlag(scenario: ActivityScenario<MainActivity>, expected: Boolean) {
        compose.waitUntil(5_000) {
            var actual = !expected
            scenario.onActivity { actual = secure(it) }
            actual == expected
        }
    }

    @Test
    fun `cold activity is protected before started even when stored choice is off`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            assertTrue(secure(controller.get()))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `switch changes the real activity flag and persists across recreation`() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForFlag(scenario, false)
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.onActivity { assertTrue(secure(it)) }
            scenario.moveToState(Lifecycle.State.RESUMED)
            waitForFlag(scenario, false)
            waitForTag("tab:SETTINGS")
            compose.onNodeWithTag("tab:SETTINGS").performClick()
            compose.onNodeWithTag("menu:PRIVACY").performScrollTo().performClick()
            waitForTag("blockScreenCapture")
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasTestTag("blockScreenCapture") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("blockScreenCapture").performClick()
            waitForFlag(scenario, true)
            scenario.recreate()
            waitForFlag(scenario, true)
            waitForTag("blockScreenCapture")
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasTestTag("blockScreenCapture") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("blockScreenCapture").performClick()
            waitForFlag(scenario, false)
            scenario.recreate()
            waitForFlag(scenario, false)
        }
    }

    @Test
    fun `failed switch save reports the error and keeps the stored choice and window flag`() {
        val repository = app.container.settings
        val storeField = SettingsRepository::class.java.getDeclaredField("store").apply { isAccessible = true }
        val cipherField = SettingsRepository::class.java.getDeclaredField("cipher").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val store = storeField.get(repository) as DataStore<Preferences>
        val key = booleanPreferencesKey("block_screen_capture")
        val failingStore = object : DataStore<Preferences> {
            override val data = store.data
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                store.updateData { before ->
                    val after = transform(before)
                    if (before[key] != after[key]) throw IOException("screen capture save failed")
                    after
                }
        }
        val settingsDelegate = AppContainer::class.java.getDeclaredField("settings\$delegate").apply { isAccessible = true }
        val originalSettingsDelegate = settingsDelegate.get(app.container)
        settingsDelegate.set(app.container, lazyOf(SettingsRepository(failingStore, cipherField.get(repository) as SecretCipher)))
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                waitForFlag(scenario, false)
                waitForTag("tab:SETTINGS")
                compose.onNodeWithTag("tab:SETTINGS").performClick()
                compose.onNodeWithTag("menu:PRIVACY").performScrollTo().performClick()
                compose.waitUntil(5_000) {
                    compose.onAllNodes(hasTestTag("blockScreenCapture") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("blockScreenCapture").performClick()
                val message = "De keuze voor schermopname kon niet worden opgeslagen. Probeer het opnieuw."
                compose.waitUntil(5_000) { compose.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(message).assertExists()
                compose.onNodeWithTag("blockScreenCapture").assertIsOff()
                scenario.onActivity { assertFalse(secure(it)) }
                assertFalse(runBlocking { repository.blockScreenCapture.first() })
            }
        } finally {
            settingsDelegate.set(app.container, originalSettingsDelegate)
        }
    }
}
