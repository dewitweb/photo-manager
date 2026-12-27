package io.github.dewitweb.nasbackup.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.gallery.MediaViewer
import io.github.dewitweb.nasbackup.app.gallery.ViewerItem
import io.github.dewitweb.nasbackup.app.gallery.ViewerRequest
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
}
