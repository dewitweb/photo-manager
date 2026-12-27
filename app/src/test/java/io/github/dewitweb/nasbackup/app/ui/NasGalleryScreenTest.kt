// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.gallery.NasError
import io.github.dewitweb.nasbackup.app.gallery.NasGalleryScreen
import io.github.dewitweb.nasbackup.app.gallery.NasGalleryState
import io.github.dewitweb.nasbackup.app.gallery.monthTitle
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.NasFolder
import io.github.dewitweb.nasbackup.core.media.NasMedia
import io.github.dewitweb.nasbackup.core.media.NasMonth
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.YearMonth

@RunWith(AndroidJUnit4::class)
class NasGalleryScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val events = mutableListOf<String>()

    private fun show(state: NasGalleryState) = compose.setContent {
        NasGalleryScreen(
            state,
            onLoadMore = { events += "more" },
            onOpenFolder = { events += "folder:$it" },
            onUp = { events += "up" },
            onRetry = { events += "retry" },
            onOpenSettings = { events += "settings" },
            onOpen = { events += "open:${it.name}" },
            onToggleSort = { events += "sort" },
        )
    }

    private fun entry(path: String, dir: Boolean) = RemoteEntry(path, path.substringAfterLast('/'), 1, dir, null)

    @Test
    fun shows_folders_and_media_and_navigates() {
        val folder = NasFolder(
            "/p/Camera",
            folders = listOf(entry("/p/Camera/2026", true)),
            media = listOf(NasMedia(entry("/p/Camera/a.jpg", false), MediaKind.IMAGE)),
        )
        show(NasGalleryState(root = "/p", path = "/p/Camera", loading = false, folder = folder))

        compose.onNodeWithText("Camera").assertIsDisplayed()
        compose.onNodeWithText("2026").performClick()
        compose.onNodeWithTag("nasTile:a.jpg").performClick()
        compose.onNodeWithTag("nasUp").performClick()
        assertEquals(listOf("folder:/p/Camera/2026", "open:a.jpg", "up"), events)
    }

    @Test
    fun unreachable_nas_offers_retry() {
        show(NasGalleryState(root = "/p", path = "/p", loading = false, error = NasError.UNREACHABLE))
        compose.onNodeWithText("De NAS is niet bereikbaar.").assertIsDisplayed()
        compose.onNodeWithTag("nasRetry").performClick()
        assertEquals(listOf("retry"), events)
    }

    @Test
    fun timeline_shows_month_headers_and_asks_for_more_at_the_end() {
        val december = NasMonth(YearMonth.of(2026, 12), listOf(NasMedia(entry("/p/Camera/2026/12/a.jpg", false), MediaKind.IMAGE)))
        val other = NasMonth(null, listOf(NasMedia(entry("/p/loose.jpg", false), MediaKind.IMAGE)))
        show(NasGalleryState(root = "/p", path = "/p", loading = false, continuous = true, sections = listOf(december, other)))
        compose.onNodeWithText(monthTitle(YearMonth.of(2026, 12))).assertIsDisplayed()
        compose.onNodeWithTag("nasTile:a.jpg").assertIsDisplayed()
        compose.onNodeWithText("Overig").assertIsDisplayed()
        compose.waitForIdle()
        assertEquals(listOf("more"), events)
    }

    @Test
    fun folder_sort_button_toggles_the_folder_order() {
        show(NasGalleryState(root = "/p", path = "/p", loading = false, folder = NasFolder("/p", emptyList(), emptyList())))
        compose.onNodeWithTag("folderSort").performClick()
        assertEquals(listOf("sort"), events)
    }
}
