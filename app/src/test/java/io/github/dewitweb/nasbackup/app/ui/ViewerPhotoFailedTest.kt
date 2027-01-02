// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.gallery.MediaViewer
import io.github.dewitweb.nasbackup.app.gallery.ViewerItem
import io.github.dewitweb.nasbackup.app.gallery.ViewerRequest
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import io.github.dewitweb.nasbackup.app.status.MissingBlock
import io.github.dewitweb.nasbackup.app.status.MissingGroupState
import io.github.dewitweb.nasbackup.app.status.MissingGroupViewer
import io.github.dewitweb.nasbackup.app.status.MissingPhotoGroup
import io.github.dewitweb.nasbackup.app.status.MissingPhotoGroupKind
import io.github.dewitweb.nasbackup.app.status.NasPreview
import io.github.dewitweb.nasbackup.core.media.MediaKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@OptIn(DelicateCoilApi::class)
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class ViewerPhotoFailedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    /** Loads when [answers] has a bitmap for that load, else fails; waits for the answer. */
    private class Photo(vararg val answers: CompletableDeferred<Bitmap?>) {
        @Volatile
        var loads = 0
    }

    private val bitmap = Bitmap.createBitmap(300, 400, Bitmap.Config.ARGB_8888)
    private val good get() = CompletableDeferred<Bitmap?>(bitmap)
    private val bad get() = CompletableDeferred<Bitmap?>(null as Bitmap?)
    private val deleted = mutableListOf<String>()

    /**
     * Loads on the main thread: under the compose rule Coil calls back on the thread of the fetcher, where the app always
     * gets the main thread. A callback on a worker thread can change the zoom state while the semantics are read, and that
     * change is then never seen.
     */
    @Before
    fun setLoader() = SingletonImageLoader.setUnsafe(
        ImageLoader.Builder(ApplicationProvider.getApplicationContext()).coroutineContext(Dispatchers.Main).components {
            add(
                Fetcher.Factory<Photo> { photo, _, _ ->
                    Fetcher { ImageFetchResult((photo.answers[photo.loads++].await() ?: error("No photo")).asImage(), false, DataSource.DISK) }
                },
            )
        }.build(),
    )

    @After
    fun resetLoader() = SingletonImageLoader.reset()

    private fun item(id: String, image: Any, kind: MediaKind = MediaKind.IMAGE) = ViewerItem(id, "$id.jpg", kind, image = image, preview = image)

    private fun show(items: () -> List<ViewerItem>) = compose.setContent {
        MediaViewer(ViewerRequest(items(), 0), onClose = {}, onDelete = { deleted += it.id })
    }

    private fun failed(id: String) = compose.onNodeWithTag("viewerFailed:$id", useUnmergedTree = true)
    private fun isFailed(id: String) = runCatching { failed(id).assertIsDisplayed() }.isSuccess

    /** Goes idle each time, as only that runs the loads on the main thread. */
    private fun waitForLoads(photo: Photo, count: Int) = compose.waitUntil(5_000) {
        compose.waitForIdle()
        photo.loads == count
    }

    private fun canZoom(id: String) = compose.onNodeWithContentDescription("$id.jpg", useUnmergedTree = true).fetchSemanticsNode()
        .config.getOrElse(SemanticsActions.CustomActions) { emptyList() }.isNotEmpty()

    @Test
    fun regression_a_photo_that_cannot_be_loaded_says_so_and_the_page_keeps_working() {
        val answer = CompletableDeferred<Bitmap?>()
        val items = listOf(item("a", Photo(answer)), item("b", Photo(good)))
        show { items }
        compose.waitForIdle()
        failed("a").assertDoesNotExist()

        answer.complete(null)
        compose.waitUntil(5_000) { isFailed("a") }
        failed("a").assertTextEquals("Deze foto kan nu niet worden geopend.")
        compose.onNodeWithTag("viewerPage:a").performTouchInput { doubleClick() }
        compose.waitForIdle()
        assertFalse(canZoom("a"))
        compose.onNodeWithTag("viewerPage:a").performTouchInput { swipeLeft() }
        compose.onNodeWithTag("viewerDelete:a").performClick()
        assertEquals(listOf("a", "a"), deleted)

        compose.onNodeWithTag("viewer").performTouchInput { swipeUp() }
        compose.waitUntil(5_000) { canZoom("b") }
        failed("b").assertDoesNotExist()
    }

    @Test
    fun the_text_goes_away_when_a_later_load_succeeds() {
        var items by mutableStateOf(listOf(item("a", Photo(bad))))
        show { items }
        compose.waitUntil(5_000) { isFailed("a") }
        items = listOf(item("a", Photo(good)))
        compose.waitUntil(5_000) { canZoom("a") }
        failed("a").assertDoesNotExist()
    }

    @Test
    fun a_sharp_version_that_fails_leaves_the_photo_without_a_text() {
        val photo = Photo(good, bad)
        val items = listOf(item("a", photo))
        show { items }
        compose.waitUntil(5_000) { canZoom("a") }
        compose.onNodeWithTag("viewerPage:a").performTouchInput { doubleClick() }
        waitForLoads(photo, 2)
        compose.waitForIdle()
        failed("a").assertDoesNotExist()
        assertEquals(true, canZoom("a"))
    }

    @Test
    fun a_video_preview_that_fails_shows_only_the_play_button() {
        val photo = Photo(bad)
        val items = listOf(item("v", photo, MediaKind.VIDEO))
        show { items }
        waitForLoads(photo, 1)
        compose.waitForIdle()
        failed("v").assertDoesNotExist()
        compose.onNodeWithTag("viewerPlay", useUnmergedTree = true).assertIsDisplayed()
    }

    private fun showGroup(kind: MissingPhotoGroupKind, status: BackupStatus, previews: Map<String, NasPreview>) {
        val row = BackupFileEntity(
            key = "a", source = MediaStoreScanner.SOURCE, uri = "content://media/a", name = "a.jpg", relativePath = "DCIM/a.jpg",
            size = 1, modifiedAt = 1, capturedAt = 1, status = status, remotePath = "/nas/a.jpg",
        )
        compose.setContent {
            MissingGroupViewer(
                MissingGroupState(MissingPhotoGroup.of(kind, listOf(row))!!, previews = previews),
                onSelect = {}, onAct = { _, _ -> }, onConfirmDelete = {}, onDismissConfirm = {}, onClose = {},
            )
        }
    }

    @Test
    fun regression_the_missing_group_viewer_says_it_for_a_phone_file() {
        showGroup(MissingPhotoGroupKind.NAS_GONE, BackupStatus.NAS_GONE, emptyMap())
        compose.waitUntil(5_000) { isFailed("a") }
    }

    @Test
    fun a_NAS_copy_that_was_not_read_has_only_the_reason_in_the_banner() {
        showGroup(MissingPhotoGroupKind.PHONE_GONE, BackupStatus.PHONE_GONE, mapOf("a" to NasPreview(block = MissingBlock.SURVIVOR_GONE)))
        runCatching { compose.waitUntil(1_000) { isFailed("a") } }
        failed("a").assertDoesNotExist()
        compose.onNodeWithTag("missingGroupPreview:a").assertIsDisplayed()
    }
}
