// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app

import android.content.pm.PackageInstaller
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.testing.WorkManagerTestInitHelper
import io.github.dewitweb.nasbackup.app.update.UpdatePhase
import io.github.dewitweb.nasbackup.app.update.UpdateProblem
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** The screen shows an install still open at Android once the risk warning is known to be accepted, also on a cold start. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "en")
class UpdateRecoveryActivityTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<NasBackupApp>()
    private val installer get() = app.packageManager.packageInstaller

    // The acceptance as read from the settings: null until loaded. Set through the container's lazy field, restored after.
    private val accepted = MutableStateFlow<Boolean?>(null)
    private val delegate = AppContainer::class.java.getDeclaredField("riskAccepted\$delegate").apply { isAccessible = true }
    private lateinit var originalDelegate: Any

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        originalDelegate = delegate.get(app.container)
        delegate.set(app.container, lazyOf(accepted))
        // An install of this app left open at Android, for example by a process that stopped while Android asked the user.
        installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
    }

    @After
    fun tearDown() {
        installer.mySessions.forEach { installer.abandonSession(it.sessionId) }
        File(app.noBackupFilesDir, "update-hold").delete()
        delegate.set(app.container, originalDelegate)
    }

    private val phase get() = app.container.updates.phase.value

    private fun idle() {
        shadowOf(android.os.Looper.getMainLooper()).idle()
        compose.waitForIdle()
    }

    @Test
    fun `regression - a cold start shows the open install once the acceptance is read, without a second resume`() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            idle()
            assertEquals("not loaded: nothing is checked", UpdatePhase.Idle, phase)
            accepted.value = false
            idle()
            assertEquals("not accepted: nothing is checked", UpdatePhase.Idle, phase)
            assertEquals(0, compose.onAllNodesWithTag("updateDialog").fetchSemanticsNodes().size)

            accepted.value = true
            idle()
            assertEquals(UpdatePhase.Failed(UpdateProblem.INSTALL_PENDING), phase)
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("updateCancel").fetchSemanticsNodes().isNotEmpty() }

            // Closed with OK: a later return to the screen shows it again while Android keeps the install.
            compose.onNodeWithTag("updateOk").performClick()
            idle()
            assertEquals(UpdatePhase.Idle, phase)
            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            idle()
            assertEquals(UpdatePhase.Failed(UpdateProblem.INSTALL_PENDING), phase)

            // Stop: Android ends the session, so work may start again.
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("updateCancel").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("updateCancel").performClick()
            idle()
            assertEquals(UpdatePhase.Idle, phase)
            assertEquals(0, installer.mySessions.size)
            app.container.operations.tryEnter()!!.close()
            assertNull(app.container.operations.current())
        }
    }
}
