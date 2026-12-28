// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupDatabase
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.delete.DeleteExecutor
import io.github.dewitweb.nasbackup.app.delete.DeleteOutcome
import io.github.dewitweb.nasbackup.app.delete.DeletePlan
import io.github.dewitweb.nasbackup.app.delete.DeletionController
import io.github.dewitweb.nasbackup.app.delete.PhoneTrash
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/** The viewer hands on what its delete question showed, so "phone only" keeps relying on the backup it promised. */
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

    private fun choosePhoneOnly(status: BackupStatus): DeletePlan {
        val settings = NasSettings(listOf(NasAddress("nas.local")), "w", "p", photoBaseDir = "/photo", phoneSwipeDelete = PhoneDeleteMode.ASK)
        val uri = "content://media/external_primary/file/1"
        runBlocking {
            db.files().upsert(
                listOf(BackupFileEntity("media:1", "media", uri, "a.jpg", "a.jpg", 1, 1, 1, status = status, sha256 = "sha", remotePath = "/photo/a.jpg")),
            )
        }
        val plans = CopyOnWriteArrayList<DeletePlan>()
        val deletions = DeletionController(scope, { plans += it; DeleteOutcome.Cancelled }, undoMillis = 0)
        val deleter = DeleteExecutor(db, deleteOnNas = {}, existsOnNas = { true }, trashPhone = { false }, settings = { settings })
        val session = NasSessionProvider({ settings }, scope, connector = { { FakeNas().connect() } })
        val item = ViewerItem("media:1", "a.jpg", MediaKind.IMAGE, image = uri, preview = uri)
        val phone = PhoneGalleryViewModel(scan = { emptyList() }, statuses = flowOf(emptyList()))
        val nas = NasGalleryViewModel(rootDir = { null }, browse = { NasFolder(it, emptyList(), emptyList()) })
        compose.setContent {
            ViewerHost(
                ViewerRequest(listOf(item), 0), phone, nas, NasImageStore(session, ThumbnailCache(tmp.root)), openNasVideo = { error("No video") },
                deletions, deleter, PhoneTrash(context), manageMediaDeclined = true, onSetManageMediaDeclined = {}, SnackbarHostState(),
                ShareController({ Intent() }, { _, _ -> Intent() }, scope), onClose = {},
            )
        }
        compose.onNodeWithTag("viewerDelete:media:1").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("choicePhoneOnly").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("choicePhoneOnly").performClick()
        compose.waitUntil(5_000) { plans.isNotEmpty() }
        return plans.single()
    }

    @Test
    fun phone_only_for_a_photo_shown_on_the_NAS_needs_its_backup() = assertEquals(true, choosePhoneOnly(BackupStatus.DONE).requireBackup)

    @Test
    fun phone_only_for_a_photo_shown_as_not_on_the_NAS_does_not() = assertEquals(false, choosePhoneOnly(BackupStatus.PENDING).requireBackup)
}
