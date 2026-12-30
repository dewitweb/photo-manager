// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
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
            onRefresh = { opened += "refresh" },
            showStatus = showStatus,
        )
    }

    private val someItems = listOf(
        PhoneItem("media:1", "content://1", "a.jpg", MediaKind.IMAGE, BackupStatus.DONE, folder = "DCIM/Camera"),
        PhoneItem("media:2", "content://2", "b.jpg", MediaKind.IMAGE, BackupStatus.DONE, folder = "DCIM/Camera"),
    )

    @Test
    fun refresh_button_calls_back_in_the_timeline_folder_list_and_open_folder() {
        var state by mutableStateOf(PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, someItems))))
        compose.setContent {
            PhoneGalleryScreen(state, true, onRequestPermission = {}, onOpen = {}, onRefresh = { opened += "refresh" })
        }
        compose.onNodeWithTag("phoneRefresh").performClick()
        state = state.copy(byFolder = true)
        compose.onNodeWithTag("phoneRefresh").performClick()
        state = state.copy(openFolder = "Camera")
        compose.onNodeWithTag("phoneRefresh").performClick()
        assertEquals(listOf("refresh", "refresh", "refresh"), opened)
    }

    @Test
    fun refresh_button_is_hidden_in_select_mode() {
        show(PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, someItems)), selection = Selection().start("media:1")))
        compose.onNodeWithTag("phoneRefresh").assertDoesNotExist()
    }

    @Test
    fun refresh_button_is_hidden_without_media_access() {
        show(PhoneGalleryState(loading = false), permission = false)
        compose.onNodeWithTag("phoneRefresh").assertDoesNotExist()
    }

    @Test
    fun a_running_refresh_shows_a_progress_indicator_instead_of_the_button() {
        show(PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, someItems)), refreshing = true))
        compose.onNodeWithTag("phoneRefresh").assertDoesNotExist()
        compose.onNodeWithTag("phoneRefreshing").assertExists()
        compose.onNodeWithTag("tile:media:1").assertIsDisplayed()
    }

    @Test
    fun after_a_tap_the_grid_goes_to_the_top_and_shows_a_new_first_item() {
        val old = (1..60).map { PhoneItem("media:$it", "content://$it", "$it.jpg", MediaKind.IMAGE, BackupStatus.DONE) }
        val newest = PhoneItem("media:99", "content://99", "new.jpg", MediaKind.IMAGE, BackupStatus.DONE)
        var state by mutableStateOf(PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, old))))
        compose.setContent {
            PhoneGalleryScreen(state, true, onRequestPermission = {}, onOpen = {}, onRefresh = {
                opened += "refresh"
                state = state.copy(refreshing = true)
            })
        }
        compose.onNodeWithTag("phoneGrid").performScrollToIndex(41)
        compose.onNodeWithTag("tile:media:1").assertDoesNotExist()
        compose.onNodeWithTag("phoneRefresh").performClick()
        compose.runOnIdle {
            state = state.copy(refreshing = false, months = listOf(MonthGroup(december, listOf(newest) + old)))
        }
        compose.onNodeWithTag("tile:media:99").assertIsDisplayed()
        assertEquals(listOf("refresh"), opened)
    }

    private val oldItems = (1..60).map { PhoneItem("media:$it", "content://$it", "$it.jpg", MediaKind.IMAGE, BackupStatus.DONE, folder = "DCIM/Camera") }

    @Test
    fun a_folder_opened_after_scrolling_the_timeline_starts_at_its_first_item() {
        var state by mutableStateOf(PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, oldItems))))
        compose.setContent { PhoneGalleryScreen(state, true, onRequestPermission = {}, onOpen = {}) }
        compose.onNodeWithTag("phoneGrid").performScrollToIndex(41)
        compose.onNodeWithTag("tile:media:1").assertDoesNotExist()

        compose.runOnIdle { state = state.copy(byFolder = true, openFolder = "Camera") }
        compose.onNodeWithTag("tile:media:1").assertIsDisplayed()
    }

    @Test
    fun the_timeline_keeps_its_scroll_position_when_the_state_changes_within_the_view() {
        var state by mutableStateOf(PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, oldItems))))
        compose.setContent { PhoneGalleryScreen(state, true, onRequestPermission = {}, onOpen = {}) }
        compose.onNodeWithTag("phoneGrid").performScrollToIndex(41)

        compose.runOnIdle { state = state.copy(refreshing = true) }
        compose.onNodeWithTag("tile:media:1").assertDoesNotExist()
    }

    @Test
    fun after_a_tap_made_after_scrolling_down_a_new_item_in_a_new_month_is_shown_at_the_top() {
        val newest = PhoneItem("media:99", "content://99", "new.jpg", MediaKind.IMAGE, BackupStatus.DONE)
        var state by mutableStateOf(PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, oldItems))))
        compose.setContent {
            PhoneGalleryScreen(state, true, onRequestPermission = {}, onOpen = {}, onRefresh = {
                opened += "refresh"
                state = state.copy(refreshing = true)
            })
        }
        compose.onNodeWithTag("phoneGrid").performScrollToIndex(41)
        compose.onNodeWithTag("phoneRefresh").performClick()
        compose.runOnIdle {
            state = state.copy(
                refreshing = false,
                refreshCount = state.refreshCount + 1,
                months = listOf(MonthGroup(YearMonth.of(2026, 11), listOf(newest)), MonthGroup(december, oldItems)),
            )
        }
        compose.onNodeWithTag("tile:media:99").assertIsDisplayed()
    }

    @Test
    fun a_later_automatic_update_does_not_scroll_after_the_user_scrolled_away() {
        val newest = PhoneItem("media:99", "content://99", "new.jpg", MediaKind.IMAGE, BackupStatus.DONE)
        var state by mutableStateOf(PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, oldItems))))
        compose.setContent { PhoneGalleryScreen(state, true, onRequestPermission = {}, onOpen = {}, onRefresh = { opened += "refresh" }) }
        compose.onNodeWithTag("phoneGrid").performScrollToIndex(41)
        compose.onNodeWithTag("phoneRefresh").performClick()
        compose.runOnIdle { state = state.copy(refreshCount = 1) }
        compose.onNodeWithTag("tile:media:1").assertIsDisplayed()

        compose.onNodeWithTag("phoneGrid").performScrollToIndex(41)
        compose.onNodeWithTag("tile:media:1").assertDoesNotExist()
        compose.runOnIdle { state = state.copy(months = listOf(MonthGroup(december, listOf(newest) + oldItems))) }
        compose.onNodeWithTag("tile:media:1").assertDoesNotExist()
    }

    @Test
    fun dragging_the_list_before_the_scan_ends_cancels_the_scroll_to_the_top() {
        var state by mutableStateOf(PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, oldItems))))
        compose.setContent { PhoneGalleryScreen(state, true, onRequestPermission = {}, onOpen = {}, onRefresh = { opened += "refresh" }) }
        compose.onNodeWithTag("phoneGrid").performScrollToIndex(41)
        compose.onNodeWithTag("phoneRefresh").performClick()
        compose.onNodeWithTag("phoneGrid").performTouchInput { swipeUp() }

        compose.runOnIdle { state = state.copy(refreshCount = 1) }
        compose.onNodeWithTag("tile:media:1").assertDoesNotExist()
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
    fun a_copy_in_an_earlier_nas_folder_is_not_shown_as_safe() {
        val items = listOf(PhoneItem("media:1", "content://1", "a.jpg", MediaKind.IMAGE, BackupStatus.DONE, inOtherFolder = true))
        show(PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, items))))

        compose.onNodeWithContentDescription("In een eerdere NAS-map").assertIsDisplayed()
        compose.onNodeWithContentDescription("Veilig op de NAS").assertDoesNotExist()
    }

    @Test
    fun a_phone_gone_copy_in_an_earlier_nas_folder_gets_the_same_grey_badge() {
        val items = listOf(PhoneItem("media:1", "content://1", "a.jpg", MediaKind.IMAGE, BackupStatus.PHONE_GONE, inOtherFolder = true))
        show(PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, items))))

        compose.onNodeWithContentDescription("In een eerdere NAS-map").assertIsDisplayed()
        compose.onNodeWithContentDescription("Verwijderd van de telefoon").assertDoesNotExist()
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
    fun the_count_line_tells_how_many_excluded_items_are_hidden() {
        val items = listOf(PhoneItem("media:1", "content://1", "a.jpg", MediaKind.IMAGE, BackupStatus.DONE))
        show(PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, items)), hiddenCount = 2))
        compose.onNodeWithTag("phoneExcludedHidden").assertTextEquals("2 uitgesloten items verborgen")
    }

    @Test
    fun the_count_line_is_gone_when_nothing_is_hidden() {
        val items = listOf(PhoneItem("media:1", "content://1", "a.jpg", MediaKind.IMAGE, BackupStatus.DONE))
        show(PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, items))))
        compose.onNodeWithTag("phoneExcludedHidden").assertDoesNotExist()
    }

    @Test
    fun when_every_photo_is_excluded_the_phone_tab_says_so_instead_of_nothing_found() {
        show(PhoneGalleryState(loading = false, hiddenCount = 3))
        compose.onNodeWithText("Alle foto's en video's op de telefoon zijn uitgesloten van de app.").assertIsDisplayed()
        compose.onNodeWithText("Geen foto's of video's gevonden op de telefoon.").assertDoesNotExist()
    }

    @Test
    fun the_selection_bar_exclude_button_asks_first_and_then_excludes_the_selection() {
        val items = listOf(PhoneItem("media:1", "content://1", "a.jpg", MediaKind.IMAGE, BackupStatus.DONE))
        val state = PhoneGalleryState(loading = false, months = listOf(MonthGroup(december, items)), selection = Selection().start("media:1"))
        compose.setContent {
            PhoneGalleryScreen(
                state, true, onRequestPermission = {}, onOpen = {},
                onStartSelection = {}, onToggleSelected = {}, onShareSelected = {}, onCancelSelection = {},
                onExcludeSelected = { opened += "exclude" },
            )
        }
        compose.onNodeWithTag("selectionExclude").performClick()
        compose.onNodeWithText("Uitsluiten van de app?").assertIsDisplayed()
        assertEquals(emptyList<String>(), opened)

        compose.onNodeWithTag("excludeConfirm").performClick()
        assertEquals(listOf("exclude"), opened)
    }
}
