// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.gallery.NasGalleryState
import io.github.dewitweb.nasbackup.app.restore.RestoreScreen
import io.github.dewitweb.nasbackup.app.restore.RestoreState
import io.github.dewitweb.nasbackup.app.restore.RestoreSummary
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.NasFolder
import io.github.dewitweb.nasbackup.core.media.NasMedia
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class RestoreScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val events = mutableListOf<String>()

    private fun entry(path: String, dir: Boolean) = RemoteEntry(path, path.substringAfterLast('/'), 1, dir, null)

    @Test
    fun selects_files_and_whole_folders_and_starts_the_restore() {
        val folder = NasFolder(
            "/p/Camera",
            folders = listOf(entry("/p/Camera/2026", true)),
            media = listOf(NasMedia(entry("/p/Camera/a.jpg", false), MediaKind.IMAGE)),
        )
        compose.setContent {
            RestoreScreen(
                browse = NasGalleryState(root = "/p", path = "/p/Camera", loading = false, folder = folder),
                state = RestoreState(selected = setOf("/p/Camera/a.jpg", "/p/Camera/2026/01/b.jpg")),
                onOpenFolder = { events += "folder:$it" },
                onUp = { events += "up" },
                onRetry = { events += "retry" },
                onOpenSettings = { events += "settings" },
                onToggle = { events += "toggle:${it.name}" },
                onSelectFolder = { events += "all:$it" },
                onClear = { events += "clear" },
                onStart = { events += "start" },
            )
        }

        compose.onNodeWithText("Terugzetten (2)").assertIsDisplayed()
        compose.onNodeWithText("2026").performClick()
        compose.onNodeWithTag("restoreTile:a.jpg").performClick()
        compose.onNodeWithTag("restoreWholeFolder").performClick()
        compose.onNodeWithTag("restoreStart").performClick()
        compose.onNodeWithTag("restoreUp").performClick()
        assertEquals(listOf("folder:/p/Camera/2026", "toggle:a.jpg", "all:/p/Camera", "start", "up"), events)
    }

    @Test
    fun shows_the_result_of_the_last_restore_and_dismisses_it() {
        compose.setContent {
            RestoreScreen(
                browse = NasGalleryState(root = "/p", path = "/p", loading = false, folder = NasFolder("/p", emptyList(), emptyList())),
                state = RestoreState(finished = RestoreSummary("Teruggezet: 0. Stond al op de telefoon: 3. Mislukt: 0.", 1)),
                onOpenFolder = {}, onUp = {}, onRetry = {}, onOpenSettings = {}, onToggle = {}, onSelectFolder = {},
                onClear = {}, onStart = {},
                onDismissFinished = { events += "dismiss" },
            )
        }

        compose.onNodeWithText("Teruggezet: 0. Stond al op de telefoon: 3. Mislukt: 0.").assertIsDisplayed()
        compose.onNodeWithText("OK").performClick()
        assertEquals(listOf("dismiss"), events)
    }
}
