// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.gallery.MediaViewer
import io.github.dewitweb.nasbackup.app.gallery.NasPresence
import io.github.dewitweb.nasbackup.app.gallery.NasVideo
import io.github.dewitweb.nasbackup.app.gallery.PhonePresence
import io.github.dewitweb.nasbackup.app.gallery.PhoneSearchRun
import io.github.dewitweb.nasbackup.app.gallery.PresenceInfo
import io.github.dewitweb.nasbackup.app.gallery.PresenceReason
import io.github.dewitweb.nasbackup.app.gallery.SearchProgress
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.dewitweb.nasbackup.app.gallery.VideoSource
import io.github.dewitweb.nasbackup.app.gallery.ViewerItem
import io.github.dewitweb.nasbackup.app.gallery.ViewerRequest
import io.github.dewitweb.nasbackup.app.gallery.formatTakenAt
import io.github.dewitweb.nasbackup.core.media.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class MediaViewerTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private var closed = 0
    private val items = (1..3).map { ViewerItem("id$it", "IMG_$it.jpg", MediaKind.IMAGE, image = "content://$it", preview = "content://$it") }

    @Test
    fun swipe_up_shows_the_next_item_and_down_the_previous_one() {
        compose.setContent { MediaViewer(ViewerRequest(items, startIndex = 1), onClose = { closed++ }) }
        compose.onNodeWithTag("viewerPage:id2").assertIsDisplayed()

        compose.onNodeWithTag("viewer").performTouchInput { swipeUp() }
        compose.onNodeWithTag("viewerPage:id3").assertIsDisplayed()

        compose.onNodeWithTag("viewer").performTouchInput { swipeDown() }
        compose.onNodeWithTag("viewer").performTouchInput { swipeDown() }
        compose.onNodeWithTag("viewerPage:id1").assertIsDisplayed()
    }

    @Test
    fun back_closes_the_viewer() {
        compose.setContent { MediaViewer(ViewerRequest(items, startIndex = 0), onClose = { closed++ }) }
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(1, closed)
    }

    @Test
    fun header_shows_folder_name_and_date_looked_up_for_NAS_photos() {
        val item = ViewerItem("n1", "IMG_9.jpg", MediaKind.IMAGE, image = "x", preview = "x", folder = "Camera / 2026 / 12")
        compose.setContent {
            MediaViewer(ViewerRequest(listOf(item), 0), onClose = {}, lookupTakenAt = { java.time.LocalDateTime.of(2026, 12, 24, 14, 32) })
        }
        compose.onNodeWithText("Camera / 2026 / 12").assertIsDisplayed()
        compose.onNodeWithText("IMG_9.jpg").assertIsDisplayed()
        compose.onNodeWithText(formatTakenAt(java.time.LocalDateTime.of(2026, 12, 24, 14, 32))).assertIsDisplayed()
    }

    private val deleted = mutableListOf<String>()
    private val lockedNow = mutableListOf<String>()

    private fun showViewer(locked: Set<String> = emptySet(), hidden: Set<String> = emptySet()) = compose.setContent {
        MediaViewer(
            ViewerRequest(items, startIndex = 1), onClose = { closed++ }, locked = locked, hidden = hidden,
            onDelete = { deleted += it.id }, onLock = { lockedNow += it.id },
        )
    }

    @Test
    fun buttons_delete_and_lock_the_shown_item() {
        showViewer()
        compose.onNodeWithTag("viewerDelete:id2").performClick()
        compose.onNodeWithTag("viewerLock:id2").performClick()
        assertEquals(listOf("id2"), deleted)
        assertEquals(listOf("id2"), lockedNow)
    }

    @Test
    fun swipe_left_deletes_and_swipe_right_locks() {
        showViewer()
        compose.onNodeWithTag("viewerPage:id2").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(listOf("id2"), deleted)
        compose.onNodeWithTag("viewerPage:id2").performTouchInput { swipeRight() }
        compose.waitForIdle()
        assertEquals(listOf("id2"), lockedNow)
        compose.onNodeWithTag("viewerPage:id2").assertIsDisplayed()
    }

    @Test
    fun a_short_horizontal_drag_does_nothing() {
        showViewer()
        compose.onNodeWithTag("viewerPage:id2").performTouchInput { swipeLeft(startX = centerX, endX = centerX - width * 0.1f) }
        compose.waitForIdle()
        assertEquals(emptyList<String>(), deleted)
    }

    @Test
    fun a_locked_item_cannot_be_deleted_or_locked_again() {
        showViewer(locked = setOf("id2"))
        compose.onNodeWithTag("viewerDelete:id2").assertDoesNotExist()
        compose.onNodeWithTag("viewerLock:id2").assertDoesNotExist()
        compose.onNodeWithTag("viewerLocked:id2").assertIsDisplayed()

        compose.onNodeWithTag("viewerPage:id2").performTouchInput { swipeLeft() }
        compose.onNodeWithTag("viewerPage:id2").performTouchInput { swipeRight() }
        compose.onNodeWithTag("viewerDeleteLocked:id2").performClick()
        compose.waitForIdle()
        assertEquals(emptyList<String>(), deleted)
        assertEquals(emptyList<String>(), lockedNow)
        compose.waitUntil { compose.onAllNodesWithText("Vergrendeld").fetchSemanticsNodes().size == 2 }
    }

    @Test
    fun hidden_items_are_left_out() {
        showViewer(hidden = setOf("id2"))
        compose.onNodeWithTag("viewerPage:id2").assertDoesNotExist()
        compose.onNodeWithTag("viewerPage:id1").assertIsDisplayed()
    }

    @Test
    fun the_viewer_closes_when_all_items_are_hidden() {
        compose.setContent {
            MediaViewer(ViewerRequest(items, 0), onClose = { closed++ }, hidden = items.map { it.id }.toSet())
        }
        compose.waitForIdle()
        assertEquals(1, closed)
    }

    @Test
    fun tapping_play_plays_the_video_inline_and_swiping_away_stops_it() {
        val video = ViewerItem("v1", "VID_1.mp4", MediaKind.VIDEO, image = "x", preview = "x", video = NasVideo("/p/VID_1.mp4", 10))
        val played = mutableListOf<VideoSource>()
        compose.setContent {
            MediaViewer(ViewerRequest(listOf(video) + items, 0), onClose = {}, videoPlayer = { source, modifier ->
                played += source
                Text("playing", modifier.testTag("fakePlayer"))
            })
        }
        compose.onNodeWithTag("fakePlayer", useUnmergedTree = true).assertDoesNotExist()

        compose.onNodeWithTag("viewerPlay").performClick()
        compose.onNodeWithTag("fakePlayer", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(NasVideo("/p/VID_1.mp4", 10), played.first())

        compose.onNodeWithTag("viewer").performTouchInput { swipeUp() }
        compose.onNodeWithTag("viewerPage:id1").assertIsDisplayed()
        compose.onNodeWithTag("fakePlayer", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("viewer").performTouchInput { swipeDown() }
        compose.onNodeWithTag("viewerPlay").assertIsDisplayed()
    }

    @Test
    fun regression_stopping_the_app_stops_the_video() {
        val video = ViewerItem("v1", "VID_1.mp4", MediaKind.VIDEO, image = "x", preview = "x", video = NasVideo("/p/VID_1.mp4", 10))
        compose.setContent {
            MediaViewer(ViewerRequest(listOf(video), 0), onClose = {}, videoPlayer = { _, modifier -> Text("playing", modifier.testTag("fakePlayer")) })
        }
        compose.onNodeWithTag("viewerPlay").performClick()
        compose.onNodeWithTag("fakePlayer", useUnmergedTree = true).assertExists()

        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.waitForIdle()
        compose.onNodeWithTag("fakePlayer", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun swipe_left_on_a_playing_video_still_deletes_it() {
        val video = ViewerItem("v1", "VID_1.mp4", MediaKind.VIDEO, image = "x", preview = "x", video = NasVideo("/p/VID_1.mp4", 10))
        compose.setContent {
            MediaViewer(
                ViewerRequest(listOf(video), 0), onClose = {}, onDelete = { deleted += it.id },
                videoPlayer = { _, modifier -> Text("playing", modifier.testTag("fakePlayer")) },
            )
        }
        compose.onNodeWithTag("viewerPlay").performClick()
        compose.onNodeWithTag("viewerPage:v1").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(listOf("v1"), deleted)
    }

    @Test
    fun the_share_button_in_the_header_shares_the_shown_item() {
        val shared = mutableListOf<String>()
        compose.setContent { MediaViewer(ViewerRequest(items, startIndex = 1), onClose = {}, onShare = { shared += it.id }) }
        compose.onNodeWithTag("viewerShare:id2").performClick()
        assertEquals(listOf("id2"), shared)
    }

    @Test
    fun search_on_phone_is_offered_only_for_unknown_presence_and_ends_on_page_change() {
        val presence = mapOf(
            "id1" to PresenceInfo(PhonePresence.UNKNOWN, PresenceReason.SCAN),
            "id2" to PresenceInfo(PhonePresence.ABSENT, PresenceReason.NOT_FOUND),
        )
        val searched = mutableListOf<String>()
        var cancelled = 0
        var run by mutableStateOf<PhoneSearchRun?>(null)
        compose.setContent {
            MediaViewer(
                ViewerRequest(items, startIndex = 0),
                onClose = {},
                presenceOf = { presence[it.id] ?: PresenceInfo(PhonePresence.PRESENT, PresenceReason.FOUND) },
                search = run,
                onSearchOnPhone = { searched += it.id },
                onCancelSearch = { cancelled++ },
            )
        }
        compose.onNodeWithTag("viewerSearch:id1").performClick()
        assertEquals(listOf("id1"), searched)

        run = PhoneSearchRun("id1", SearchProgress(1_000, 2_000))
        // The page is one clickable that merges its texts; the progress text is its own node only in the unmerged tree.
        compose.onNodeWithTag("viewerSearchProgress:id1", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("viewerSearchCancel:id1").performClick()
        assertEquals(1, cancelled)
        run = null

        compose.onNodeWithTag("viewer").performTouchInput { swipeUp() }
        compose.onNodeWithText("Niet gevonden in de galerij van de telefoon").assertIsDisplayed()
        compose.onNodeWithTag("viewerSearch:id2").assertDoesNotExist()
        assertEquals(2, cancelled)
    }

    @Test
    fun a_viewer_without_presence_input_shows_no_presence() {
        compose.setContent { MediaViewer(ViewerRequest(items, startIndex = 0), onClose = {}) }
        compose.onNodeWithTag("viewerPresence:id1").assertDoesNotExist()
        compose.onNodeWithTag("viewerNasPresence:id1").assertDoesNotExist()
        compose.onNodeWithTag("viewerSearch:id1").assertDoesNotExist()
    }

    @Test
    fun phone_viewer_shows_live_nas_presence_for_the_current_page_without_phone_search() {
        var statuses by mutableStateOf(mapOf("id1" to NasPresence.PRESENT, "id2" to NasPresence.ABSENT))
        compose.setContent {
            MediaViewer(ViewerRequest(items, startIndex = 0), onClose = {}, nasPresenceOf = { statuses[it.id] ?: NasPresence.UNKNOWN })
        }
        compose.onNodeWithText("Staat op de NAS").assertIsDisplayed()
        compose.onNodeWithTag("viewerSearch:id1").assertDoesNotExist()

        compose.onNodeWithTag("viewer").performTouchInput { swipeUp() }
        compose.onNodeWithText("Niet op de NAS").assertIsDisplayed()
        compose.onNodeWithTag("viewerSearch:id2").assertDoesNotExist()

        compose.runOnUiThread { statuses = statuses + ("id2" to NasPresence.UNKNOWN) }
        compose.onNodeWithText("Onbekend of dit op de NAS staat").assertIsDisplayed()
        compose.onNodeWithTag("viewerSearch:id2").assertDoesNotExist()
    }

    @Test
    fun group_viewer_does_not_show_nas_presence() {
        compose.setContent {
            MediaViewer(
                ViewerRequest(items, 0), onClose = {}, nasPresenceOf = { NasPresence.PRESENT },
                groupActions = {},
            )
        }
        compose.onNodeWithTag("viewerNasPresence:id1").assertDoesNotExist()
    }
}
