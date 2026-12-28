// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.update.ReleaseInfo
import io.github.dewitweb.nasbackup.app.update.StoredUpdate
import io.github.dewitweb.nasbackup.app.update.UpdateDialog
import io.github.dewitweb.nasbackup.app.update.UpdatePhase
import io.github.dewitweb.nasbackup.app.update.UpdateProblem
import io.github.dewitweb.nasbackup.app.update.UpdateSettings
import io.github.dewitweb.nasbackup.app.update.UpdateSource
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "en")
class UpdateUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val release = ReleaseInfo(2, "0.2.0", "v0.2.0", UpdateSource.RELEASES_PAGE, UpdateSource.DOWNLOAD_PREFIX + "v0.2.0/nas-backup-0.2.0-2.apk", 5, null)
    private val events = mutableListOf<String>()

    private fun dialog(stored: StoredUpdate, phase: UpdatePhase = UpdatePhase.Idle) = compose.setContent {
        UpdateDialog(
            stored, installedCode = 1, phase = phase,
            onInstall = { events += "install" }, onLater = { events += "later:$it" }, onOpenPermission = { events += "permission" },
            onCancel = { events += "cancel" }, onAcknowledge = { events += "ok" },
        )
    }

    @Test
    fun `the popup offers a newer version and downloads nothing until Install`() {
        dialog(StoredUpdate(latest = release))
        compose.onNodeWithText("New version available").assertExists()
        compose.onNodeWithText("Version 0.2.0", substring = true).assertExists()
        assertEquals(emptyList<String>(), events)
        compose.onNodeWithTag("updateLater").performClick()
        compose.onNodeWithTag("updateInstall").performClick()
        assertEquals(listOf("later:2", "install"), events)
    }

    @Test
    fun `a dismissed version shows no popup`() {
        dialog(StoredUpdate(latest = release, dismissedCode = 2))
        compose.onNodeWithTag("updateDialog").assertDoesNotExist()
    }

    @Test
    fun `the permission step and problems are explained`() {
        dialog(StoredUpdate(latest = release), UpdatePhase.Failed(UpdateProblem.DEBUG_BUILD))
        compose.onNodeWithText("never removes anything itself", substring = true).assertExists()
        compose.onNodeWithTag("updateOk").performClick()
        assertEquals(listOf("ok"), events)
    }

    @Test
    fun `the settings disclose the GitHub contact and offer check and install`() {
        compose.setContent {
            Column {
                UpdateSettings(
                    StoredUpdate(latest = release, dismissedCode = 2, lastCheckAt = 1), "0.1.0", 1, UpdatePhase.Idle,
                    onAutoCheck = { events += "auto:$it" }, onCheckNow = { events += "check" }, onInstall = { events += "install" }, onCancel = {},
                )
            }
        }
        compose.onNodeWithText("GitHub sees your IP address", substring = true).assertExists()
        compose.onNodeWithText("Installed version: 0.1.0").assertExists()
        compose.onNodeWithTag("updateAutoCheck").performClick()
        compose.onNodeWithTag("updateCheckNow").performClick()
        compose.onNodeWithTag("updateInstallSettings").performClick()
        assertEquals(listOf("auto:false", "check", "install"), events)
    }
}
