// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
import io.github.dewitweb.nasbackup.app.share.ShareController
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.NasFolder
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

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
    private val db = Room.inMemoryDatabaseBuilder(context, BackupDatabase::class.java).allowMainThreadQueries().build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
    }

    private val settings = NasSettings(listOf(NasAddress("nas.local")), "w", "p", photoBaseDir = "/photo", phoneSwipeDelete = PhoneDeleteMode.ASK)
    private val uri = "content://media/external_primary/file/1"
    private val path = "/photo/a.jpg"
    private val plans = CopyOnWriteArrayList<DeletePlan>()
    private val deletions = DeletionController(scope, { plans += it; DeleteOutcome.Cancelled }, undoMillis = 0)
    private val content = OriginalContent(settings.deleteScope(), path, "sha", 1, 1)
    private val snackbar = SnackbarHostState()

    private fun phoneCopy(status: BackupStatus) = runBlocking {
        db.files().upsert(
            listOf(BackupFileEntity("media:1", "media", uri, "a.jpg", "a.jpg", 1, 1, 1, status = status, sha256 = "sha", remotePath = path)),
        )
    }

    private fun protect() = runBlocking { db.nasOriginals().protect("host", "/photo", listOf(path)) }

    private fun showViewer(id: String, lockScope: LockScope) {
        val deleter = DeleteExecutor(
            db, deleteOnNas = {}, existsOnNas = { true }, trashPhone = { false }, settings = { settings }, originalContent = { content },
        )
        val session = NasSessionProvider({ settings }, scope, connector = { { FakeNas().connect() } })
        val item = ViewerItem(id, "a.jpg", MediaKind.IMAGE, image = uri, preview = uri)
        val phone = PhoneGalleryViewModel(scan = { emptyList() }, statuses = flowOf(emptyList()))
        val nas = NasGalleryViewModel(rootDir = { null }, browse = { NasFolder(it, emptyList(), emptyList()) })
        compose.setContent {
            ViewerHost(
                ViewerRequest(listOf(item), 0, lockScope), phone, nas, NasImageStore(session, ThumbnailCache(tmp.root)), openNasVideo = { error("No video") },
                deletions, deleter, PhoneTrash(context), manageMediaDeclined = true, onSetManageMediaDeclined = {}, snackbar,
                ShareController({ Intent() }, { _, _ -> Intent() }, scope), onClose = {},
            )
        }
        compose.onNodeWithTag("viewerDelete:$id").performClick()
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
}
