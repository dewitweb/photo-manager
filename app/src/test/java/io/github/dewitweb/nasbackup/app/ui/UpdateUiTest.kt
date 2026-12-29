// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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

    private fun dialog(stored: StoredUpdate, phase: UpdatePhase = UpdatePhase.Idle, debugBuild: Boolean = false) = compose.setContent {
        UpdateDialog(
            stored, installedCode = 1, phase = phase, debugBuild = debugBuild,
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
    fun `a test build shows no update popup`() {
        dialog(StoredUpdate(latest = release), debugBuild = true)
        compose.onNodeWithTag("updateDialog").assertDoesNotExist()
    }

    @Test
    fun `a dismissed version shows no popup`() {
        dialog(StoredUpdate(latest = release, dismissedCode = 2))
        compose.onNodeWithTag("updateDialog").assertDoesNotExist()
    }

    @Test
    fun `the permission step and problems are explained`() {
        dialog(StoredUpdate(latest = release), UpdatePhase.Failed(UpdateProblem.DEBUG_BUILD))
        compose.onNodeWithText("does not get official updates", substring = true).assertExists()
        compose.onNodeWithTag("updateOk").performClick()
        assertEquals(listOf("ok"), events)
    }

    @Test
    fun `the settings disclose the GitHub contact and offer check and install`() {
        compose.setContent {
            Column {
                UpdateSettings(
                    StoredUpdate(latest = release, dismissedCode = 2, lastCheckAt = 1), "0.1.0", 1, UpdatePhase.Idle, debugBuild = false,
                    onAutoCheck = { events += "auto:$it" }, onCheckNow = { events += "check" }, onInstall = { events += "install" }, onCancel = {},
                )
            }
        }
        compose.onNodeWithText("GitHub sees your IP address", substring = true).assertExists()
        compose.onNodeWithTag("updateAutoCheck").assertExists()
        compose.onNodeWithText("Installed version: 0.1.0").assertExists()
        compose.onNodeWithTag("updateAutoCheck").performClick()
        compose.onNodeWithTag("updateCheckNow").performClick()
        compose.onNodeWithTag("updateInstallSettings").performClick()
        assertEquals(listOf("auto:false", "check", "install"), events)
    }

    @Test
    fun `a test build says so in the settings and offers no install`() {
        compose.setContent {
            Column {
                UpdateSettings(
                    StoredUpdate(latest = release, lastCheckAt = 1), "0.1.0", 1, UpdatePhase.Idle, debugBuild = true,
                    onAutoCheck = {}, onCheckNow = {}, onInstall = { events += "install" }, onCancel = {},
                )
            }
        }
        compose.onNodeWithText("does not get official updates", substring = true).assertExists()
        compose.onNodeWithTag("updateAutoCheck").assertDoesNotExist()
        compose.onNodeWithText("GitHub sees your IP address", substring = true).assertDoesNotExist()
        compose.onNodeWithTag("updateInstallSettings").assertDoesNotExist()
        compose.onNodeWithTag("updateLinkHowTo").assertExists()
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun `a test build does not say it has the newest version`() {
        compose.setContent {
            Column {
                UpdateSettings(
                    StoredUpdate(lastCheckAt = 1), "0.1.0", 1, UpdatePhase.Idle, debugBuild = true,
                    onAutoCheck = {}, onCheckNow = {}, onInstall = {}, onCancel = {},
                )
            }
        }
        compose.onNodeWithText("does not get official updates", substring = true).assertExists()
        compose.onNodeWithText("You have the newest version.").assertDoesNotExist()
    }

    private val opened = mutableListOf<String>()

    private fun settingsWithLinks(open: (String) -> Unit) = compose.setContent {
        val handler = object : UriHandler {
            override fun openUri(uri: String) = open(uri)
        }
        CompositionLocalProvider(LocalUriHandler provides handler) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                UpdateSettings(
                    StoredUpdate(latest = release, lastCheckAt = 1), "0.1.0", 1, UpdatePhase.Idle, debugBuild = false,
                    onAutoCheck = { events += "auto:$it" }, onCheckNow = { events += "check" },
                    onInstall = { events += "install" }, onCancel = { events += "cancel" },
                )
            }
        }
    }

    private fun failThenRecover(failure: RuntimeException) {
        var browser = false
        settingsWithLinks { url ->
            if (!browser) throw failure
            opened += url
        }
        compose.onNodeWithTag("updateLinkReleases").performScrollTo().performClick()
        compose.onNodeWithTag("updateLinkError").performScrollTo()
        compose.onNodeWithText("Could not open the page", substring = true).assertExists()
        browser = true
        compose.onNodeWithTag("updateLinkHowTo").performScrollTo().performClick()
        compose.onNodeWithTag("updateLinkError").assertDoesNotExist()
        assertEquals(listOf("https://github.com/dewitweb/photo-manager/blob/main/docs/how-to.md"), opened)
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun `the help links open only the three fixed pages and start no check or install`() {
        settingsWithLinks { opened += it }
        assertEquals(emptyList<String>(), opened)
        compose.onNodeWithTag("updateLinkHowTo").performScrollTo().performClick()
        compose.onNodeWithTag("updateLinkFeatures").performScrollTo().performClick()
        compose.onNodeWithTag("updateLinkReleases").performScrollTo().performClick()
        assertEquals(
            listOf(
                "https://github.com/dewitweb/photo-manager/blob/main/docs/how-to.md",
                "https://github.com/dewitweb/photo-manager/blob/main/docs/features.md",
                "https://github.com/dewitweb/photo-manager/releases",
            ),
            opened,
        )
        assertEquals(emptyList<String>(), events)
        compose.onNodeWithTag("updateLinkError").assertDoesNotExist()
    }

    @Test
    fun `a link without a browser shows a message that a later link clears`() {
        failThenRecover(IllegalArgumentException("Can't open the page."))
    }

    @Test
    fun `a link blocked by Android shows a message that a later link clears`() {
        failThenRecover(SecurityException("Blocked"))
    }
}
