// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app

import android.Manifest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.testing.WorkManagerTestInitHelper
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.delete.DeleteOutcome
import io.github.dewitweb.nasbackup.app.delete.DeletePlan
import io.github.dewitweb.nasbackup.app.delete.DeletionController
import io.github.dewitweb.nasbackup.app.delete.PhoneTarget
import io.github.dewitweb.nasbackup.app.gallery.NasGalleryViewModel
import io.github.dewitweb.nasbackup.app.gallery.PhoneGalleryViewModel
import io.github.dewitweb.nasbackup.app.settings.BackupTargetState
import io.github.dewitweb.nasbackup.app.status.MissingGroupViewModel
import io.github.dewitweb.nasbackup.app.status.MissingPhotoGroupKind
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.NasFolder
import io.github.dewitweb.nasbackup.core.media.NasMedia
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** The real screen, recreated as by a rotation: the full-screen viewer stays on the item that was shown. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class ViewerRecreationTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<NasBackupApp>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val accepted = MutableStateFlow<Boolean?>(null)
    private val executed = CopyOnWriteArrayList<DeletePlan>()
    private val deletions = DeletionController(
        scope, { executed += it; DeleteOutcome.Cancelled }, visible = MutableStateFlow(true), phoneState = { emptyMap() }, undoMillis = 3_600_000,
    )
    private val byFolder = MutableStateFlow(false)
    private val locks = CopyOnWriteArrayList<String>()
    private val originals = HashMap<String, Any>()

    private fun lazyField(name: String) = AppContainer::class.java.getDeclaredField("$name\$delegate").apply { isAccessible = true }

    private fun replace(name: String, value: Any) {
        val field = lazyField(name)
        originals[name] = field.get(app.container)!!
        field.set(app.container, lazyOf(value))
    }

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        replace("riskAccepted", accepted)
        replace("backupTarget", MutableStateFlow<BackupTargetState?>(BackupTargetState.INCOMPLETE))
        replace("deletions", deletions)
    }

    @After
    fun tearDown() {
        originals.forEach { (name, value) -> lazyField(name).set(app.container, value) }
        scope.cancel()
    }

    private fun phoneModel() = PhoneGalleryViewModel(
        scan = {
            (1..4).map {
                ScannedFile("media:$it", "media", "content://media/$it", "$it.jpg", "DCIM/$it.jpg", 1, 1, Instant.parse("2026-12-0${9 - it}T12:00:00Z").toEpochMilli())
            }
        },
        statuses = flowOf(emptyList()),
        setLocked = { key, _ -> locks += key },
        byFolder = byFolder,
        hidden = deletions.hidden,
        // On the main thread, so waitForIdle also waits for the list: a check that something is not shown cannot come too early.
        computeDispatcher = Dispatchers.Main,
    )

    private fun nasModel() = NasGalleryViewModel(
        rootDir = { "/photo" },
        browse = { dir ->
            val folders = if (dir == "/photo") listOf(RemoteEntry("/photo/sub", "sub", 0, true, null)) else emptyList()
            NasFolder(dir, folders, (1..3).map { NasMedia(RemoteEntry("$dir/$it.mp4", "$it.mp4", 1, false, Instant.EPOCH), MediaKind.VIDEO) })
        },
        setLocked = { path, _ -> locks += path },
        hidden = deletions.hidden,
    )

    /** The view models get fake photos before the accepted risk warning shows the app. */
    private fun onScreen(test: (ActivityScenario<MainActivity>) -> Unit) = ActivityScenario.launch(MainActivity::class.java).use { scenario ->
        scenario.onActivity { activity ->
            val models = ViewModelProvider(
                activity,
                viewModelFactory {
                    initializer { phoneModel() }
                    initializer { nasModel() }
                },
            )
            models[PhoneGalleryViewModel::class.java]
            models[NasGalleryViewModel::class.java]
        }
        accepted.value = true
        test(scenario)
    }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun waitForTag(tag: String) = compose.waitUntil(5_000) { exists(tag) }

    private fun tap(tag: String) {
        waitForTag(tag)
        compose.onNodeWithTag(tag).performClick()
    }

    private fun assertShown(id: String) {
        waitForTag("viewerPage:$id")
        compose.waitForIdle()
        compose.onNodeWithTag("viewerPage:$id").assertIsDisplayed()
    }

    private fun next() = compose.onNodeWithTag("viewer").performTouchInput { swipeUp() }

    private fun previous() = compose.onNodeWithTag("viewer").performTouchInput { swipeDown() }

    private fun back(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    private fun openPhone() {
        tap("tab:PHONE")
        tap("tile:media:1")
        assertShown("media:1")
    }

    @Test
    fun `regression - the photo on screen after paging stays open, also after a second rotation`() = onScreen { scenario ->
        openPhone()
        next()
        assertShown("media:2")
        scenario.recreate()
        assertShown("media:2")
        next()
        assertShown("media:3")
        scenario.recreate()
        assertShown("media:3")
    }

    @Test
    fun `regression - a video of the NAS tab stays open`() = onScreen { scenario ->
        tap("tab:NAS")
        tap("nasTile:1.mp4")
        assertShown("/photo/1.mp4")
        next()
        assertShown("/photo/2.mp4")
        scenario.recreate()
        assertShown("/photo/2.mp4")
        compose.onNodeWithTag("viewerPlay").assertExists()
    }

    @Test
    fun `a closed viewer stays closed, and another photo opens as chosen`() = onScreen { scenario ->
        openPhone()
        next()
        assertShown("media:2")
        scenario.recreate()
        assertShown("media:2")
        back(scenario)
        compose.waitUntil(5_000) { !exists("viewer") }
        scenario.recreate()
        waitForTag("tile:media:1")
        compose.waitForIdle()
        assertFalse(exists("viewer"))
        openPhone()
    }

    @Test
    fun `regression - Back after a recreation closes the viewer first and then the open phone folder`() {
        byFolder.value = true
        onScreen { scenario ->
            tap("tab:PHONE")
            tap("phoneFolder:DCIM")
            tap("tile:media:1")
            assertShown("media:1")
            scenario.recreate()
            assertShown("media:1")
            back(scenario)
            assertFalse(exists("viewer"))
            assertTrue(exists("tile:media:1"))
            assertFalse(exists("phoneFolder:DCIM"))
            back(scenario)
            waitForTag("phoneFolder:DCIM")
        }
    }

    @Test
    fun `regression - Back after a recreation closes the viewer first and then goes up on the NAS`() = onScreen { scenario ->
        tap("tab:NAS")
        tap("nasFolder:sub")
        waitForTag("nasUp")
        tap("nasTile:1.mp4")
        assertShown("/photo/sub/1.mp4")
        scenario.recreate()
        assertShown("/photo/sub/1.mp4")
        back(scenario)
        assertFalse(exists("viewer"))
        assertTrue(exists("nasUp"))
        assertFalse(exists("nasFolder:sub"))
        back(scenario)
        waitForTag("nasFolder:sub")
    }

    @Test
    fun `regression - Back after a recreation closes the missing-file viewer first and then the settings page`() = onScreen { scenario ->
        tap("tab:SETTINGS")
        waitForTag("menu:PRIVACY")
        compose.onNodeWithTag("menu:PRIVACY").performScrollTo().performClick()
        waitForTag("blockScreenCapture")
        val row = BackupFileEntity("media:1", "media", "content://media/1", "1.jpg", "DCIM/1.jpg", 1, 1, 1, status = BackupStatus.NAS_GONE, remotePath = "/nas/1.jpg")
        scenario.onActivity { ViewModelProvider(it)[MissingGroupViewModel::class.java].open(MissingPhotoGroupKind.NAS_GONE, listOf(row)) }
        assertShown("media:1")
        scenario.recreate()
        assertShown("media:1")
        back(scenario)
        assertFalse(exists("viewer"))
        assertTrue(exists("blockScreenCapture"))
        back(scenario)
        waitForTag("menu:PRIVACY")
    }

    @Test
    fun `Back after a recreation closes the exclusions and stays in the settings menu`() = onScreen { scenario ->
        tap("tab:SETTINGS")
        waitForTag("menu:EXCLUSIONS")
        compose.onNodeWithTag("menu:EXCLUSIONS").performScrollTo().performClick()
        waitForTag("exclusionsBack")
        scenario.recreate()
        waitForTag("exclusionsBack")
        back(scenario)
        assertFalse(exists("exclusionsBack"))
        waitForTag("menu:EXCLUSIONS")
    }

    @Test
    fun `a photo whose delete can still be undone stays hidden and the next photo stays shown`() = onScreen { scenario ->
        openPhone()
        next()
        assertShown("media:2")
        val ticket = deletions.schedule(DeletePlan(phone = listOf(PhoneTarget("media:2", "content://media/2"))))
        assertShown("media:3")
        scenario.recreate()
        assertShown("media:3")
        previous()
        assertShown("media:1")
        assertFalse(exists("viewerPage:media:2"))
        next()
        assertShown("media:3")
        // Undone while the screen is stopped and then recreated: page numbers change, the photo does not.
        scenario.moveToState(Lifecycle.State.CREATED)
        assertTrue(deletions.undo(ticket))
        scenario.recreate()
        scenario.moveToState(Lifecycle.State.RESUMED)
        assertShown("media:3")
        previous()
        assertShown("media:2")
        assertEquals(emptyList<DeletePlan>(), executed)
    }

    @Test
    fun `regression - a delete scheduled before a recreation can still be undone in the viewer`() = onScreen { scenario ->
        openPhone()
        deletions.schedule(DeletePlan(phone = listOf(PhoneTarget("media:1", "content://media/1"))))
        assertShown("media:2")
        scenario.recreate()
        assertShown("media:2")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Ongedaan maken").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("Ongedaan maken").onLast().performClick()
        compose.waitUntil(5_000) { deletions.hidden.value.isEmpty() }
        assertShown("media:2")
        assertEquals(emptyList<DeletePlan>(), executed)
    }

    @Test
    fun `an open delete question closes and nothing is deleted or locked`() = onScreen { scenario ->
        tap("tab:NAS")
        tap("nasTile:1.mp4")
        assertShown("/photo/1.mp4")
        next()
        assertShown("/photo/2.mp4")
        tap("viewerDelete:/photo/2.mp4")
        waitForTag("confirmNasDelete")
        scenario.recreate()
        assertShown("/photo/2.mp4")
        assertFalse(exists("confirmNasDelete"))
        assertFalse(deletions.reserved)
        assertEquals(emptyList<String>(), locks)
        // Asked again, the question is about the photo on screen.
        tap("viewerDelete:/photo/2.mp4")
        waitForTag("confirmNasDelete")
        compose.onNodeWithTag("confirmNasDelete").performClick()
        compose.waitUntil(5_000) { deletions.reserved }
        assertEquals(setOf("/photo/2.mp4"), deletions.hidden.value)
    }
}
