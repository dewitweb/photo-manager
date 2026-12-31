// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.os.Process
import androidx.activity.ComponentActivity
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.LockEntity
import io.github.dewitweb.nasbackup.app.data.LockScope
import io.github.dewitweb.nasbackup.app.delete.DeleteExecutor
import io.github.dewitweb.nasbackup.app.delete.DeleteOutcome
import io.github.dewitweb.nasbackup.app.delete.DeletePlan
import io.github.dewitweb.nasbackup.app.delete.DeletionController
import io.github.dewitweb.nasbackup.app.delete.AfterNasDelete
import io.github.dewitweb.nasbackup.app.delete.OriginalContent
import io.github.dewitweb.nasbackup.app.delete.PhoneTrash
import io.github.dewitweb.nasbackup.app.delete.deleteScope
import io.github.dewitweb.nasbackup.app.gallery.NasGalleryViewModel
import io.github.dewitweb.nasbackup.app.gallery.NasImageStore
import io.github.dewitweb.nasbackup.app.gallery.NasSessionProvider
import io.github.dewitweb.nasbackup.app.gallery.PhoneGalleryViewModel
import io.github.dewitweb.nasbackup.app.gallery.ThumbnailCache
import io.github.dewitweb.nasbackup.app.gallery.ViewerHost
import io.github.dewitweb.nasbackup.app.gallery.ViewerItem
import io.github.dewitweb.nasbackup.app.gallery.ViewerRequest
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.PhoneDeleteMode
import io.github.dewitweb.nasbackup.app.data.SharedCopyState
import io.github.dewitweb.nasbackup.app.share.ShareController
import io.github.dewitweb.nasbackup.app.sharedcopy.SharePhotoStatus
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareProblem
import io.github.dewitweb.nasbackup.app.sharedcopy.ShareStatus
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.NasFolder
import io.github.dewitweb.nasbackup.core.media.RecycleBin
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * The viewer hands on what its delete question showed, so "phone only" keeps relying on the backup it promised. A NAS file
 * is only scheduled for a delete after a dialog that the user confirmed.
 */
@RunWith(AndroidJUnit4::class)
class ViewerHostTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val queries = Executors.newCachedThreadPool()

    /** Closed by a test to hold every decision until it opens it again. */
    @Volatile
    private var databaseGate = CountDownLatch(0)
    private val db = Room.inMemoryDatabaseBuilder(context, BackupDatabase::class.java).allowMainThreadQueries()
        .setQueryExecutor { query -> queries.execute { databaseGate.await(); query.run() } }
        .build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() {
        databaseGate.countDown()
        scope.cancel()
        db.close()
        queries.shutdown()
    }

    private val settings = NasSettings(listOf(NasAddress("nas.local")), "w", "p", photoBaseDir = "/photo", phoneSwipeDelete = PhoneDeleteMode.ASK)
    private val uri = "content://media/external_primary/file/1"
    private val path = "/photo/a.jpg"
    private val other = "/photo/b.jpg"
    private val plans = CopyOnWriteArrayList<DeletePlan>()
    private val deletions = DeletionController(scope, { plans += it; DeleteOutcome.Cancelled }, visible = MutableStateFlow(true), phoneState = { emptyMap() }, undoMillis = 0)
    private val content = OriginalContent(settings.deleteScope(), path, "sha", 1, 1)
    private var readable = true
    private val snackbar = SnackbarHostState()

    /** The answers of the recycle bin lookups per path, and the lookups asked for. A lookup does not stop when it is cancelled. */
    private val bins = ConcurrentHashMap<String, CompletableDeferred<RecycleBin>>()
    private val binLookups = CopyOnWriteArrayList<String>()

    private fun binOf(path: String) = bins.getOrPut(path) { CompletableDeferred() }

    private suspend fun findBin(path: String): RecycleBin {
        binLookups += path
        return withContext(NonCancellable) { binOf(path).await() }
    }

    private fun assertBinText(text: Int) = compose.onNodeWithTag("recycleBinText").assertTextEquals(compose.activity.getString(text))

    private fun phoneCopy(status: BackupStatus) = runBlocking {
        db.files().upsert(
            listOf(BackupFileEntity("media:1", "media", uri, "a.jpg", "a.jpg", 1, 1, 1, status = status, sha256 = "sha", remotePath = path)),
        )
    }

    private fun protect() = runBlocking { db.nasOriginals().protect("host", "/photo", listOf(path)) }

    private fun showViewer(id: String, lockScope: LockScope, manageMediaDeclined: Boolean = true, delete: Boolean = true, copyToShared: ((String) -> Unit)? = null) {
        val deleter = DeleteExecutor(
            db, deleteOnNas = { _, _ -> }, existsOnNas = { true }, trashPhone = { false }, settings = { settings },
            originalContent = { content.takeIf { readable } },
        )
        val session = NasSessionProvider({ settings }, scope, connector = { { FakeNas().connect() } })
        val items = listOf(id to "a.jpg", other to "b.jpg").map { (key, name) -> ViewerItem(key, name, MediaKind.IMAGE, image = uri, preview = uri) }
        val phone = PhoneGalleryViewModel(scan = { emptyList() }, statuses = flowOf(emptyList()))
        val nas = NasGalleryViewModel(rootDir = { null }, browse = { NasFolder(it, emptyList(), emptyList()) })
        compose.setContent {
            ViewerHost(
                ViewerRequest(items, 0, lockScope), phone, nas, NasImageStore(session, ThumbnailCache(tmp.root)), openNasVideo = { error("No video") },
                deletions, deleter, PhoneTrash(context), ::findBin, manageMediaDeclined, onSetManageMediaDeclined = {}, snackbar,
                ShareController({ Intent() }, { _, _ -> Intent() }, scope), onClose = {},
                onCopyToShared = copyToShared,
                sharedCopyOf = { flowOf(SharePhotoStatus("sha:$it", ShareStatus(SharedCopyState.FAILED, ShareProblem.NAS_ERROR, false))) },
                onRetrySharedCopy = { retriedCopies += it },
            )
        }
        if (delete) compose.onNodeWithTag("viewerDelete:$id").performClick()
    }

    private val retriedCopies = CopyOnWriteArrayList<String>()

    @Test
    fun a_phone_photo_can_be_copied_to_the_shared_folder_and_retried_from_the_viewer() {
        val copied = mutableListOf<String>()
        showViewer("media:1", LockScope.PHONE, delete = false, copyToShared = { copied += it })
        compose.onNodeWithTag("viewerCopyToShared:media:1").performClick()
        assertEquals(listOf("media:1"), copied)
        compose.onNodeWithTag("viewerSharedCopyRetry:media:1").performClick()
        compose.waitForIdle()
        assertEquals(listOf("sha:media:1"), retriedCopies)
    }

    @Test
    fun without_sharing_the_viewer_has_no_copy_button() {
        showViewer("media:1", LockScope.PHONE, delete = false)
        compose.onNodeWithTag("viewerCopyToShared:media:1").assertDoesNotExist()
    }

    @Test
    fun a_NAS_file_can_be_copied_to_the_shared_folder_and_shows_its_status() {
        val copied = mutableListOf<String>()
        showViewer(path, LockScope.NAS, delete = false, copyToShared = { copied += it })
        compose.onNodeWithTag("viewerCopyToShared:$path").performClick()
        assertEquals(listOf(path), copied)
        compose.onNodeWithTag("viewerSharedCopyRetry:$path").performClick()
        compose.waitForIdle()
        assertEquals(listOf("sha:$path"), retriedCopies)
    }

    @Test
    fun without_sharing_a_NAS_file_has_no_copy_button() {
        showViewer(path, LockScope.NAS, delete = false)
        compose.onNodeWithTag("viewerCopyToShared:$path").assertDoesNotExist()
    }

    /** Two taps before the dialog is gone from the screen. */
    private fun doubleTap(button: SemanticsNodeInteraction) {
        val tap = button.fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        compose.runOnUiThread { repeat(2) { tap() } }
    }

    private fun button(text: Int) = compose.onNodeWithText(compose.activity.getString(text))

    /** A second decision would end right after the first one; it gets the time to show itself. */
    private fun assertScheduledOnce(): DeletePlan {
        compose.waitUntil(5_000) { plans.isNotEmpty() }
        Thread.sleep(200)
        compose.waitForIdle()
        compose.waitUntil(5_000) { !deletions.reserved }
        return plans.single()
    }

    private fun awaitTag(tag: String) = compose.waitUntil(5_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    private fun awaitText(text: Int) = compose.waitUntil(5_000) { compose.onAllNodesWithText(compose.activity.getString(text)).fetchSemanticsNodes().isNotEmpty() }

    private fun tapText(text: Int) = compose.onNodeWithText(compose.activity.getString(text)).performClick()

    /** A scheduled plan holds back app updates until it ran, so it is always seen here. */
    private fun assertNothingScheduled() {
        compose.waitForIdle()
        assertFalse(deletions.reserved)
        assertEquals(emptyList<DeletePlan>(), plans)
    }

    private fun assertNoDialog() {
        compose.waitForIdle()
        compose.onNodeWithTag("confirmNasDelete").assertDoesNotExist()
        compose.onNodeWithTag("choiceDeleteFromPhone").assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(R.string.nas_original_delete_title)).assertDoesNotExist()
    }

    private fun choosePhoneOnly(status: BackupStatus): DeletePlan {
        phoneCopy(status)
        showViewer("media:1", LockScope.PHONE)
        awaitTag("choicePhoneOnly")
        compose.onNodeWithTag("choicePhoneOnly").performClick()
        compose.waitUntil(5_000) { plans.isNotEmpty() }
        return plans.single()
    }

    @Test
    fun phone_only_for_a_photo_shown_on_the_NAS_needs_its_backup() = assertEquals(true, choosePhoneOnly(BackupStatus.DONE).requireBackup)

    @Test
    fun phone_only_for_a_photo_shown_as_not_on_the_NAS_does_not() = assertEquals(false, choosePhoneOnly(BackupStatus.PENDING).requireBackup)

    @Test
    fun a_NAS_delete_is_scheduled_only_after_the_user_confirmed_it() {
        showViewer(path, LockScope.NAS)
        awaitTag("confirmNasDelete")
        assertNothingScheduled()
        compose.onNodeWithTag("confirmNasCancel").performClick()
        assertNoDialog()
        assertNothingScheduled()

        compose.onNodeWithTag("viewerDelete:$path").performClick()
        awaitTag("confirmNasDelete")
        compose.onNodeWithTag("confirmNasDelete").performClick()
        compose.waitUntil(5_000) { plans.isNotEmpty() }
        assertEquals(listOf(DeletePlan(nasPath = path)), plans)
    }

    @Test
    fun a_protected_original_gets_only_its_own_dialog() {
        protect()
        showViewer(path, LockScope.NAS)
        awaitText(R.string.nas_original_delete_title)
        compose.onNodeWithTag("confirmNasDelete").assertDoesNotExist()
        assertNothingScheduled()
        tapText(R.string.cancel)
        assertNoDialog()
        assertNothingScheduled()

        compose.onNodeWithTag("viewerDelete:$path").performClick()
        awaitText(R.string.nas_original_delete_title)
        tapText(R.string.nas_original_delete_confirm)
        compose.waitUntil(5_000) { plans.isNotEmpty() }
        assertNoDialog()
        assertEquals(content, plans.single().original?.content)
    }

    @Test
    fun a_file_that_became_an_original_before_the_confirmation_needs_the_original_dialog() {
        showViewer(path, LockScope.NAS)
        awaitTag("confirmNasDelete")
        protect()
        compose.onNodeWithTag("confirmNasDelete").performClick()
        awaitText(R.string.nas_original_delete_title)
        assertNothingScheduled()
        tapText(R.string.nas_original_delete_confirm)
        compose.waitUntil(5_000) { plans.isNotEmpty() }
        assertEquals(content, plans.single().original?.content)
    }

    @Test
    fun a_file_that_is_no_original_any_more_is_deleted_after_the_one_dialog_the_user_confirmed() {
        protect()
        showViewer(path, LockScope.NAS)
        awaitText(R.string.nas_original_delete_title)
        db.openHelper.writableDatabase.execSQL("DELETE FROM nas_originals")
        tapText(R.string.nas_original_delete_confirm)
        compose.waitUntil(5_000) { plans.isNotEmpty() }
        assertNoDialog()
        assertEquals(path, plans.single().nasPath)
        assertNull(plans.single().original)
    }

    @Test
    fun a_file_locked_before_the_confirmation_is_not_deleted() {
        showViewer(path, LockScope.NAS)
        awaitTag("confirmNasDelete")
        runBlocking { db.locks().lock(LockEntity(LockScope.NAS, path)) }
        compose.onNodeWithTag("confirmNasDelete").performClick()
        compose.waitUntil(5_000) { snackbar.currentSnackbarData != null }
        assertEquals(compose.activity.getString(R.string.gallery_locked), snackbar.currentSnackbarData!!.visuals.message)
        assertNoDialog()
        assertNothingScheduled()
    }

    @Test
    fun a_phone_copy_found_before_the_confirmation_is_asked_about_first() {
        showViewer(path, LockScope.NAS)
        awaitTag("confirmNasDelete")
        phoneCopy(BackupStatus.DONE)
        compose.onNodeWithTag("confirmNasDelete").performClick()
        awaitTag("choiceDeleteFromPhone")
        assertNothingScheduled()
    }

    @Test
    fun regression_a_phone_copy_found_before_the_original_is_confirmed_is_asked_about_first() {
        protect()
        showViewer(path, LockScope.NAS)
        awaitText(R.string.nas_original_delete_title)
        phoneCopy(BackupStatus.DONE)
        tapText(R.string.nas_original_delete_confirm)
        awaitTag("choiceDeleteFromPhone")
        assertNothingScheduled()
    }

    @Test
    fun deleting_from_the_phone_too_asks_again_when_the_phone_copies_are_gone() {
        phoneCopy(BackupStatus.DONE)
        showViewer(path, LockScope.NAS)
        awaitTag("choiceDeleteFromPhone")
        phoneCopy(BackupStatus.PHONE_GONE)
        compose.onNodeWithTag("choiceDeleteFromPhone").performClick()
        awaitTag("confirmNasDelete")
        assertNothingScheduled()
    }

    @Test
    fun a_dialog_names_the_file_it_deletes_when_the_user_paged_on_before_it_came() {
        showViewer(path, LockScope.NAS, delete = false)
        databaseGate = CountDownLatch(1)
        compose.onNodeWithTag("viewerDelete:$path").performClick()
        compose.onNodeWithTag("viewer").performTouchInput { swipeUp() }
        compose.onNodeWithTag("viewerDelete:$other").assertExists()
        databaseGate.countDown()
        awaitTag("confirmNasDelete")
        compose.onNodeWithTag("nasFileName").assertTextEquals("a.jpg")
        compose.onNodeWithTag("confirmNasDelete").performClick()
        assertEquals(path, assertScheduledOnce().nasPath)
    }

    @Test
    fun an_original_with_a_phone_copy_keeps_the_answer_about_the_phone_copy() {
        protect()
        phoneCopy(BackupStatus.DONE)
        showViewer(path, LockScope.NAS)
        awaitTag("choiceExclude")
        compose.onNodeWithTag("nasFileName").assertTextEquals("a.jpg")
        compose.onNodeWithTag("choiceExclude").performClick()
        awaitText(R.string.nas_original_delete_title)
        compose.onNodeWithTag("nasFileName").assertTextEquals("a.jpg")
        assertNothingScheduled()
        tapText(R.string.nas_original_delete_confirm)
        val plan = assertScheduledOnce()
        assertEquals(AfterNasDelete.EXCLUDE to setOf("media:1"), plan.afterNas to plan.keptOnPhone)
        assertEquals(content, plan.original?.content)
    }

    @Test
    fun an_original_that_cannot_be_checked_is_kept_and_the_user_is_told() {
        protect()
        readable = false
        showViewer(path, LockScope.NAS)
        awaitText(R.string.nas_original_delete_title)
        tapText(R.string.nas_original_delete_confirm)
        compose.waitUntil(5_000) { snackbar.currentSnackbarData != null }
        assertEquals(compose.activity.getString(R.string.nas_original_changed), snackbar.currentSnackbarData!!.visuals.message)
        assertNoDialog()
        assertNothingScheduled()
    }

    @Test
    fun each_NAS_delete_dialog_shows_the_recycle_bin_result_when_it_comes() {
        protect()
        phoneCopy(BackupStatus.DONE)
        showViewer(path, LockScope.NAS)
        awaitTag("choiceExclude")
        assertBinText(R.string.delete_recycle_bin_unknown)
        binOf(path).complete(RecycleBin.FOUND)
        awaitText(R.string.delete_recycle_bin_found)
        compose.onNodeWithTag("choiceExclude").performClick()
        awaitText(R.string.nas_original_delete_title)
        awaitText(R.string.delete_recycle_bin_found)
        assertEquals(listOf(path, path), binLookups)
    }

    @Test
    fun the_NAS_confirmation_shows_that_no_recycle_bin_was_found() {
        showViewer(path, LockScope.NAS)
        awaitTag("confirmNasDelete")
        assertBinText(R.string.delete_recycle_bin_unknown)
        binOf(path).complete(RecycleBin.NOT_FOUND)
        awaitText(R.string.delete_recycle_bin_not_found)
        assertEquals(listOf(path), binLookups)
    }

    @Test
    fun a_recycle_bin_lookup_that_hangs_does_not_delay_a_confirmed_delete() {
        showViewer(path, LockScope.NAS)
        awaitTag("confirmNasDelete")
        compose.waitUntil(5_000) { binLookups.isNotEmpty() }
        compose.onNodeWithTag("confirmNasDelete").performClick()
        assertEquals(path, assertScheduledOnce().nasPath)
        assertFalse(binOf(path).isCompleted)
    }

    @Test
    fun a_late_recycle_bin_result_for_another_file_is_ignored() {
        showViewer(path, LockScope.NAS)
        awaitTag("confirmNasDelete")
        compose.waitUntil(5_000) { binLookups.isNotEmpty() }
        compose.onNodeWithTag("confirmNasCancel").performClick()
        assertNoDialog()
        compose.onNodeWithTag("viewer").performTouchInput { swipeUp() }
        compose.onNodeWithTag("viewerDelete:$other").performClick()
        awaitTag("confirmNasDelete")
        compose.waitUntil(5_000) { other in binLookups }
        binOf(path).complete(RecycleBin.FOUND)
        compose.waitForIdle()
        assertBinText(R.string.delete_recycle_bin_unknown)
        binOf(other).complete(RecycleBin.NOT_FOUND)
        awaitText(R.string.delete_recycle_bin_not_found)
    }

    @Test
    fun a_double_tap_on_the_NAS_confirmation_schedules_once() {
        showViewer(path, LockScope.NAS)
        awaitTag("confirmNasDelete")
        doubleTap(compose.onNodeWithTag("confirmNasDelete"))
        assertScheduledOnce()
    }

    @Test
    fun a_double_tap_on_the_original_confirmation_schedules_once() {
        protect()
        showViewer(path, LockScope.NAS)
        awaitText(R.string.nas_original_delete_title)
        doubleTap(button(R.string.nas_original_delete_confirm))
        assertScheduledOnce()
    }

    @Test
    fun a_double_tap_on_the_phone_question_schedules_once() {
        phoneCopy(BackupStatus.DONE)
        showViewer("media:1", LockScope.PHONE)
        awaitTag("choicePhoneOnly")
        doubleTap(compose.onNodeWithTag("choicePhoneOnly"))
        assertScheduledOnce()
    }

    @Test
    fun a_double_tap_on_continue_without_media_access_schedules_once() {
        shadowOf(context.getSystemService(AppOpsManager::class.java))
            .setMode("android:manage_media", Process.myUid(), context.packageName, AppOpsManager.MODE_ERRORED)
        phoneCopy(BackupStatus.DONE)
        showViewer("media:1", LockScope.PHONE, manageMediaDeclined = false)
        awaitTag("choicePhoneOnly")
        compose.onNodeWithTag("choicePhoneOnly").performClick()
        awaitText(R.string.manage_media_continue)
        assertNothingScheduled()
        doubleTap(button(R.string.manage_media_continue))
        assertScheduledOnce()
    }
}
