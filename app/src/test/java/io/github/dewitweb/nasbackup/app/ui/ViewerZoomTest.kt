// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.gallery.MediaViewer
import io.github.dewitweb.nasbackup.app.gallery.ViewerItem
import io.github.dewitweb.nasbackup.app.gallery.ViewerRequest
import io.github.dewitweb.nasbackup.core.media.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class ViewerZoomTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val events = mutableListOf<String>()
    private var hidden by mutableStateOf(emptySet<String>())
    private val items = (1..3).map {
        val photo = Bitmap.createBitmap(300, 400, Bitmap.Config.ARGB_8888)
        ViewerItem("id$it", "IMG_$it.jpg", MediaKind.IMAGE, image = photo, preview = photo)
    }

    private fun show(items: List<ViewerItem> = this.items, group: Boolean = false) {
        compose.setContent {
            MediaViewer(
                ViewerRequest(items, startIndex = 1), onClose = {}, hidden = hidden,
                onDelete = { events += "delete ${it.id}" }, onLock = { events += "lock ${it.id}" }, onShare = { events += "share ${it.id}" },
                groupActions = if (group) ({}) else null,
            )
        }
        waitForPhoto("id2")
    }

    /** Zooming is offered once the photo is loaded. */
    private fun waitForPhoto(id: String) = compose.waitUntil(5_000) { actions(id).isNotEmpty() }

    private fun photo(id: String) = compose.onNodeWithContentDescription("IMG_${id.last()}.jpg", useUnmergedTree = true)

    private fun actions(id: String) =
        photo(id).fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label }

    /** Width of the drawn photo against its box. */
    private fun scale(id: String = "id2"): Float {
        compose.waitForIdle()
        val node = photo(id).fetchSemanticsNode()
        val left = node.layoutInfo.coordinates.localToRoot(Offset.Zero).x
        return (node.layoutInfo.coordinates.localToRoot(Offset(node.size.width.toFloat(), 0f)).x - left) / node.size.width
    }

    private fun touch(id: String = "id2", block: TouchInjectionScope.() -> Unit) {
        compose.onNodeWithTag("viewerPage:$id").performTouchInput(block)
        compose.waitForIdle()
    }

    private fun TouchInjectionScope.pinch(from: Float, to: Float, lift: Boolean = true) {
        down(0, center - Offset(from, 0f))
        down(1, center + Offset(from, 0f))
        for (i in 1..10) {
            val x = from + (to - from) * i / 10
            updatePointerTo(0, center - Offset(x, 0f))
            updatePointerTo(1, center + Offset(x, 0f))
            move()
        }
        if (lift) {
            up(1)
            up(0)
        }
    }

    private fun assertStillOn(id: String) {
        assertEquals(emptyList<String>(), events)
        compose.onNodeWithTag("viewerPage:$id").assertIsDisplayed()
    }

    @Test
    fun a_pinch_zooms_up_to_five_times_and_springs_back_below_one() {
        show()
        touch { pinch(20f, 40f) }
        assertEquals(2f, scale(), 0.1f)
        touch { pinch(10f, 100f) }
        assertEquals(5f, scale(), 0.01f)
        touch { pinch(140f, 10f) }
        assertEquals(1f, scale(), 0f)
        assertStillOn("id2")
    }

    @Test
    fun a_double_tap_zooms_in_and_out() {
        show()
        touch { doubleClick() }
        assertEquals(2.5f, scale(), 0.01f)
        touch { doubleClick() }
        assertEquals(1f, scale(), 0f)
        assertStillOn("id2")
    }

    @Test
    fun regression_while_zoomed_no_swipe_deletes_locks_or_changes_the_page() {
        show()
        touch { doubleClick() }
        touch { swipeLeft() }
        touch { swipeLeft() }
        assertStillOn("id2")
        touch { swipeRight() }
        touch { swipeRight() }
        assertStillOn("id2")
        touch { swipeUp() }
        touch { swipeUp() }
        assertStillOn("id2")
        touch { swipeDown() }
        touch { swipeDown() }
        assertStillOn("id2")
        assertEquals(2.5f, scale(), 0.01f)
    }

    @Test
    fun a_long_press_opens_the_lock_menu_only_when_not_zoomed() {
        show()
        touch { doubleClick() }
        touch { longClick() }
        compose.onNodeWithTag("lockMenuItem").assertDoesNotExist()
        touch { doubleClick() }
        touch {
            pinch(20f, 20f, lift = false)
            advanceEventTime(2_000)
            up(1)
            up(0)
        }
        compose.onNodeWithTag("lockMenuItem").assertDoesNotExist()
        touch { longClick() }
        compose.onNodeWithTag("lockMenuItem").assertIsDisplayed()
    }

    @Test
    fun the_buttons_keep_working_while_zoomed() {
        show()
        touch { doubleClick() }
        compose.onNodeWithTag("viewerShare:id2").performClick()
        compose.onNodeWithTag("viewerLock:id2").performClick()
        compose.onNodeWithTag("viewerDelete:id2").performClick()
        assertEquals(listOf("share id2", "lock id2", "delete id2"), events)
    }

    @Test
    fun a_gesture_that_had_two_fingers_never_acts_also_when_it_ends_as_a_swipe() {
        show()
        for (by in listOf(Offset(-1f, 0f), Offset(1f, 0f), Offset(0f, -1f), Offset(0f, 1f))) {
            touch {
                pinch(20f, 20f, lift = false)
                up(1)
                repeat(10) { moveBy(0, Offset(by.x * width * 0.07f, by.y * height * 0.07f)) }
                up(0)
            }
            assertEquals(1f, scale(), 0f)
            assertStillOn("id2")
        }
    }

    @Test
    fun a_second_finger_undoes_a_swipe_that_was_already_under_way() {
        show()
        for (by in listOf(Offset(-1f, 0f), Offset(1f, 0f), Offset(0f, -1f), Offset(0f, 1f))) {
            for (move in listOf(false, true)) {
                // Past half of the page, where the pager would settle on the next one. In steps, so the page follows.
                touch {
                    down(0, center - Offset(by.x * width * 0.4f, by.y * height * 0.4f))
                    repeat(9) { moveBy(0, Offset(by.x * width * 0.08f, by.y * height * 0.08f)) }
                }
                touch { down(1, center) }
                touch {
                    if (move) moveBy(0, by * 5f)
                    up(0)
                    up(1)
                }
                assertStillOn("id2")
            }
        }
    }

    @Test
    fun a_swipe_with_a_finger_on_the_action_bar_does_not_act() {
        show()
        val bar = compose.onNodeWithTag("viewerDelete:id2").fetchSemanticsNode().boundsInRoot.center
        compose.onNodeWithTag("viewer").performTouchInput {
            down(1, bar)
            down(0, centerRight - Offset(5f, 0f))
            repeat(9) { moveBy(0, Offset(width * -0.08f, 0f)) }
            up(0)
            up(1)
        }
        compose.waitForIdle()
        assertStillOn("id2")
    }

    @Test
    fun regression_fingers_on_two_pages_do_not_act_on_either() {
        show()
        fun viewer(block: TouchInjectionScope.() -> Unit) {
            compose.onNodeWithTag("viewer").performTouchInput(block)
            compose.waitForIdle()
        }
        // One finger holds the pages halfway; the other swipes on the page below.
        viewer {
            down(0, center)
            repeat(8) { moveBy(0, Offset(0f, height * -0.05f)) }
        }
        compose.onNodeWithTag("viewerPage:id3").assertIsDisplayed()
        viewer { down(1, Offset(width * 0.9f, height * 0.8f)) }
        viewer { repeat(9) { moveBy(1, Offset(width * -0.08f, 0f)) } }
        viewer {
            up(1)
            up(0)
        }
        assertStillOn("id2")
    }

    @Test
    fun regression_a_pinch_stays_on_a_photo_that_got_another_page_number() {
        show()
        compose.runOnUiThread { hidden = setOf("id2") }
        waitForPhoto("id3")
        touch("id3") { click() }
        compose.runOnUiThread { hidden = emptySet() }
        compose.waitForIdle()
        touch("id3") { pinch(20f, 20f) }
        assertStillOn("id3")
        touch("id3") { swipeLeft() }
        assertEquals(listOf("delete id3"), events)
    }

    @Test
    fun a_cancelled_gesture_does_not_keep_the_swipes_blocked() {
        show()
        touch {
            pinch(20f, 20f, lift = false)
            cancel()
        }
        touch { swipeLeft() }
        assertEquals(listOf("delete id2"), events)
        touch { longClick() }
        compose.onNodeWithTag("lockMenuItem").assertIsDisplayed()
    }

    @Test
    fun regression_a_swipe_that_Android_cancels_does_not_delete_or_lock() {
        show()
        listOf(-0.06f, 0.06f).forEach { step ->
            touch {
                down(center)
                repeat(8) { moveBy(Offset(width * step, 0f)) }
                cancel()
            }
            compose.waitForIdle()
        }
        assertEquals(emptyList<String>(), events)
        touch { swipeLeft() }
        assertEquals(listOf("delete id2"), events)
    }

    @Test
    fun a_rotated_screen_starts_unzoomed_on_the_same_photo() {
        val restoration = StateRestorationTester(compose)
        var width by mutableStateOf(300.dp)
        // Kept outside the screen, as the app does.
        var request = ViewerRequest(items, startIndex = 0)
        restoration.setContent {
            MediaViewer(request, onClose = {}, modifier = Modifier.width(width), onShown = { request = request.copy(startIndex = items.indexOf(it)) })
        }
        compose.onNodeWithTag("viewer").performTouchInput { swipeUp() }
        waitForPhoto("id2")
        touch { doubleClick() }
        assertEquals(2.5f, scale(), 0.01f)
        restoration.emulateSavedInstanceStateRestore()
        waitForPhoto("id2")
        assertEquals(1f, scale(), 0f)
        // A new size without a restart of the screen.
        touch { doubleClick() }
        assertEquals(2.5f, scale(), 0.01f)
        width = 200.dp
        assertEquals(1f, scale(), 0f)
        assertStillOn("id2")
    }

    @Test
    fun swipes_work_again_after_zooming_out() {
        show()
        touch { doubleClick() }
        touch { doubleClick() }
        touch { swipeLeft() }
        touch { swipeRight() }
        assertEquals(listOf("delete id2", "lock id2"), events)
        touch { swipeUp() }
        compose.onNodeWithTag("viewerPage:id3").assertIsDisplayed()
    }

    @Test
    fun another_page_and_a_hidden_photo_start_unzoomed() {
        show()
        touch { doubleClick() }
        assertEquals(2.5f, scale(), 0.01f)
        compose.runOnUiThread { hidden = setOf("id2") }
        compose.waitForIdle()
        val next = if (compose.onNodeWithTag("viewerPage:id3").isShown()) "id3" else "id1"
        waitForPhoto(next)
        assertEquals(1f, scale(next), 0f)
        compose.runOnUiThread { hidden = emptySet() }
        compose.waitForIdle()
        touch(next) { if (next == "id3") swipeDown() else swipeUp() }
        waitForPhoto("id2")
        assertEquals(1f, scale(), 0f)
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteraction.isShown() = runCatching { assertIsDisplayed() }.isSuccess

    @Test
    fun talkback_can_zoom_in_and_out() {
        show()
        fun run(label: String) {
            // On the merged page, the node that TalkBack focuses.
            val actions = compose.onNodeWithTag("viewerPage:id2").fetchSemanticsNode().config[SemanticsActions.CustomActions]
            compose.runOnUiThread { actions.first { it.label == label }.action() }
        }
        assertEquals(listOf("Inzoomen"), actions("id2"))
        run("Inzoomen")
        assertEquals(2f, scale(), 0.01f)
        assertEquals(listOf("Inzoomen", "Uitzoomen"), actions("id2"))
        run("Uitzoomen")
        assertEquals(1f, scale(), 0f)
    }

    @Test
    fun the_viewer_of_a_group_zooms_without_changing_the_page() {
        show(group = true)
        touch { doubleClick() }
        assertEquals(2.5f, scale(), 0.01f)
        touch { swipeUp() }
        touch { swipeUp() }
        assertStillOn("id2")
    }

    @Test
    fun a_video_does_not_zoom() {
        val videos = items.map { it.copy(kind = MediaKind.VIDEO) }
        compose.setContent { MediaViewer(ViewerRequest(videos, startIndex = 1), onClose = {}, onDelete = { events += "delete ${it.id}" }) }
        touch { pinch(20f, 100f) }
        assertEquals(1f, scale(), 0f)
        assertTrue(actions("id2").isEmpty())
        touch { swipeLeft() }
        assertEquals(listOf("delete id2"), events)
    }
}
