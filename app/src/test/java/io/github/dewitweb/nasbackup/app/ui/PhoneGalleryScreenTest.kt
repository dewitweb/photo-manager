// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.gallery.MonthGroup
import io.github.dewitweb.nasbackup.app.gallery.PhoneGalleryScreen
import io.github.dewitweb.nasbackup.app.gallery.PhoneGalleryState
import io.github.dewitweb.nasbackup.app.gallery.PhoneItem
import io.github.dewitweb.nasbackup.app.gallery.Selection
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.dewitweb.nasbackup.app.gallery.monthTitle
import io.github.dewitweb.nasbackup.core.media.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.YearMonth
import java.util.Locale

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class PhoneGalleryScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val opened = mutableListOf<String>()
    private val december = YearMonth.of(2026, 12)

    private fun show(state: PhoneGalleryState, permission: Boolean = true, showStatus: Boolean = true) = compose.setContent {
        PhoneGalleryScreen(
            state, permission,
            onRequestPermission = { opened += "permission" },
            onOpen = { opened += it.key },
            onToggleLock = { opened += "lock:${it.key}" },
            onViewChange = { opened += "byFolder:$it" },
            onToggleSort = { opened += "sort" },
            onOpenFolder = { opened += "folder:$it" },
            showStatus = showStatus,
        )
    }

    @Test
    fun shows_month_headers_and_status_per_item_and_opens_items() {
        val items = listOf(
            PhoneItem("media:1", "content://1", "a.jpg", MediaKind.IMAGE, BackupStatus.DONE),
            PhoneItem("media:2", "content://2", "b.mp4", MediaKind.VIDEO, BackupStatus.FAILED),
        )
        show(PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, items))))

        compose.onNodeWithText(monthTitle(december)).assertIsDisplayed()
        compose.onNodeWithContentDescription("Veilig op de NAS").assertIsDisplayed()
        compose.onNodeWithContentDescription("Mislukt").assertIsDisplayed()
        compose.onNodeWithTag("tile:media:2").performClick()
        assertEquals(listOf("media:2"), opened)
    }

    @Test
    fun shows_no_backup_status_without_a_NAS() {
        val items = listOf(
            PhoneItem("media:1", "content://1", "a.jpg", MediaKind.IMAGE, BackupStatus.DONE),
            PhoneItem("media:2", "content://2", "b.jpg", MediaKind.IMAGE, null),
        )
        show(PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, items))), showStatus = false)

        compose.onNodeWithTag("tile:media:1").assertIsDisplayed()
        compose.onNodeWithContentDescription("Veilig op de NAS").assertDoesNotExist()
        compose.onNodeWithContentDescription("Nog te back-uppen").assertDoesNotExist()
    }

    @Test
    fun asks_for_media_access_when_missing() {
        show(PhoneGalleryState(loading = false), permission = false)
        compose.onNodeWithText("Toegang geven").performClick()
        assertEquals(listOf("permission"), opened)
    }

    @Test
    fun month_title_is_in_the_given_language() {
        assertEquals("december 2026", monthTitle(december, Locale.forLanguageTag("nl")))
    }

    @Test
    fun long_press_offers_lock_and_locked_items_show_a_lock() {
        val items = listOf(
            PhoneItem("media:1", "content://1", "a.jpg", MediaKind.IMAGE, BackupStatus.DONE),
            PhoneItem("media:2", "content://2", "b.jpg", MediaKind.IMAGE, BackupStatus.DONE, locked = true),
        )
        show(PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, items))))
        compose.onNodeWithContentDescription("Vergrendeld").assertIsDisplayed()

        compose.onNodeWithTag("tile:media:1").performTouchInput { longClick() }
        compose.onNodeWithText("Vergrendelen").performClick()
        assertEquals(listOf("lock:media:1"), opened)
    }

    @Test
    fun folder_view_lists_app_folders_and_the_toggle_switches_views() {
        val items = listOf(
            PhoneItem("media:1", "content://1", "a.jpg", MediaKind.IMAGE, BackupStatus.DONE, folder = "DCIM/Camera"),
            PhoneItem("media:2", "content://2", "b.jpg", MediaKind.IMAGE, BackupStatus.DONE, folder = "Pictures/Screenshots"),
        )
        show(PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, items)), byFolder = true))
        compose.onNodeWithText("Screenshots").assertIsDisplayed()
        compose.onNodeWithTag("phoneFolder:Camera").assertTextContains("Camera").assertTextContains("1")
        compose.onNodeWithTag("phoneFolder:Camera").performClick()
        compose.onNodeWithTag("viewTimeline").performClick()
        assertEquals(listOf("folder:Camera", "byFolder:false"), opened)
    }

    @Test
    fun folder_sort_button_toggles_the_folder_order() {
        val items = listOf(PhoneItem("media:1", "content://1", "a.jpg", MediaKind.IMAGE, BackupStatus.DONE, folder = "DCIM/Camera"))
        show(PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, items)), byFolder = true))
        compose.onNodeWithContentDescription("Mappen sorteren: 0-9, a-z").assertIsDisplayed()
        compose.onNodeWithTag("folderSort").performClick()
        assertEquals(listOf("sort"), opened)
    }

    @Test
    fun select_from_the_long_press_menu_then_taps_toggle_and_the_bar_shares_or_cancels() {
        val items = listOf(
            PhoneItem("media:1", "content://1", "a.jpg", MediaKind.IMAGE, BackupStatus.DONE),
            PhoneItem("media:2", "content://2", "b.jpg", MediaKind.IMAGE, BackupStatus.DONE),
        )
        var state by mutableStateOf(PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, items))))
        compose.setContent {
            PhoneGalleryScreen(
                state, true, onRequestPermission = {}, onOpen = { opened += it.key },
                onStartSelection = { state = state.copy(selection = state.selection.start(it.key)) },
                onToggleSelected = { state = state.copy(selection = state.selection.toggle(it.key)) },
                onShareSelected = { opened += "share:" + state.selectedItems.joinToString { it.key } },
                onCancelSelection = { state = state.copy(selection = Selection()) },
            )
        }

        compose.onNodeWithTag("tile:media:1").performTouchInput { longClick() }
        compose.onNodeWithTag("restoreMenuItem").assertDoesNotExist()
        compose.onNodeWithText("Selecteren").performClick()
        compose.onNodeWithText("1 geselecteerd").assertIsDisplayed()
        compose.onNodeWithTag("selectionRestore").assertDoesNotExist()
        compose.onNodeWithTag("tile:media:2").performClick()
        compose.onNodeWithText("2 geselecteerd").assertIsDisplayed()
        compose.onNodeWithTag("selectionShare").performClick()
        assertEquals(listOf("share:media:1, media:2"), opened)

        compose.onNodeWithTag("selectionCancel").performClick()
        compose.onNodeWithTag("selectionBar").assertDoesNotExist()
        compose.onNodeWithTag("tile:media:2").performClick()
        assertEquals(listOf("share:media:1, media:2", "media:2"), opened)
    }

    @Test
    fun the_selection_bar_trash_button_deletes_the_selection() {
        val items = listOf(PhoneItem("media:1", "content://1", "a.jpg", MediaKind.IMAGE, BackupStatus.DONE))
        val state = PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, items)), selection = Selection().start("media:1"))
        compose.setContent {
            PhoneGalleryScreen(
                state, true, onRequestPermission = {}, onOpen = {},
                onStartSelection = {}, onToggleSelected = {}, onShareSelected = {}, onCancelSelection = {},
                onDeleteSelected = { opened += "delete" },
            )
        }
        compose.onNodeWithTag("selectionDelete").performClick()
        assertEquals(listOf("delete"), opened)
    }

    @Test
    fun an_excluded_photo_shows_that_unless_it_is_safe_on_the_NAS() {
        val items = listOf(
            PhoneItem("media:1", "content://1", "a.jpg", MediaKind.IMAGE, BackupStatus.DONE, excluded = true),
            PhoneItem("media:2", "content://2", "b.jpg", MediaKind.IMAGE, BackupStatus.FAILED, excluded = true),
        )
        show(PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, items))))
        compose.onNodeWithContentDescription("Veilig op de NAS").assertIsDisplayed()
        compose.onNodeWithContentDescription("Uitgesloten van de back-up").assertIsDisplayed()
        compose.onNodeWithContentDescription("Mislukt").assertDoesNotExist()
    }
}
