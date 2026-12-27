package io.github.dewitweb.nasbackup.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.gallery.MediaViewer
import io.github.dewitweb.nasbackup.app.gallery.NasVideo
import io.github.dewitweb.nasbackup.app.gallery.VideoSource
import io.github.dewitweb.nasbackup.app.gallery.ViewerItem
import io.github.dewitweb.nasbackup.app.gallery.ViewerRequest
import io.github.dewitweb.nasbackup.app.gallery.formatTakenAt
import io.github.dewitweb.nasbackup.core.media.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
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
}
