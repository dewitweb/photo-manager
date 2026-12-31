// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.gallery.NasError
import io.github.dewitweb.nasbackup.app.gallery.NasGalleryScreen
import io.github.dewitweb.nasbackup.app.gallery.NasGalleryState
import io.github.dewitweb.nasbackup.app.gallery.NasRestoreRequest
import io.github.dewitweb.nasbackup.app.gallery.PhonePresenceIndex
import io.github.dewitweb.nasbackup.app.gallery.RestoreConfirm
import io.github.dewitweb.nasbackup.app.gallery.RestoreOutcome
import io.github.dewitweb.nasbackup.app.gallery.Selection
import io.github.dewitweb.nasbackup.app.restore.RestoreProgress
import io.github.dewitweb.nasbackup.app.restore.RestoreState
import io.github.dewitweb.nasbackup.app.restore.RestoreSummary
import io.github.dewitweb.nasbackup.app.gallery.monthTitle
import io.github.dewitweb.nasbackup.app.indexing.NasIndexProgress
import io.github.dewitweb.nasbackup.app.indexing.NasIndexRun
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.NasFolder
import io.github.dewitweb.nasbackup.core.media.NasMedia
import io.github.dewitweb.nasbackup.core.media.NasMonth
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.YearMonth

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class NasGalleryScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val events = mutableListOf<String>()

    private fun show(state: NasGalleryState) = compose.setContent {
        NasGalleryScreen(
            state,
            onLoadMore = { events += "more" },
            onOpenFolder = { events += "folder:$it" },
            onUp = { events += "up" },
            onRetry = { events += "retry" },
            onOpenSettings = { events += "settings" },
            onOpen = { events += "open:${it.name}" },
            onToggleSort = { events += "sort" },
        )
    }

    private fun entry(path: String, dir: Boolean) = RemoteEntry(path, path.substringAfterLast('/'), 1, dir, null)

    @Test
    fun shows_folders_and_media_and_navigates() {
        val folder = NasFolder(
            "/p/Camera",
            folders = listOf(entry("/p/Camera/2026", true)),
            media = listOf(NasMedia(entry("/p/Camera/a.jpg", false), MediaKind.IMAGE)),
        )
        show(NasGalleryState(root = "/p", path = "/p/Camera", loading = false, folder = folder))

        compose.onNodeWithText("Camera").assertIsDisplayed()
        compose.onNodeWithText("2026").performClick()
        compose.onNodeWithTag("nasTile:a.jpg").performClick()
        compose.onNodeWithTag("nasUp").performClick()
        assertEquals(listOf("folder:/p/Camera/2026", "open:a.jpg", "up"), events)
    }

    @Test
    fun the_selection_can_be_copied_to_the_shared_folder_only_when_that_is_set_up() {
        var copy by mutableStateOf<(() -> Unit)?>(null)
        compose.setContent {
            NasGalleryScreen(
                NasGalleryState(root = "/p", path = "/p", loading = false, selection = Selection(true, setOf("/p/a.jpg"))),
                onOpenFolder = {}, onUp = {}, onRetry = {}, onOpenSettings = {}, onOpen = {}, onCopySelectedToShared = copy,
            )
        }
        compose.onNodeWithTag("selectionCopyToShared").assertDoesNotExist()
        copy = { events += "copy" }
        compose.onNodeWithTag("selectionCopyToShared").performClick()
        assertEquals(listOf("copy"), events)
    }

    @Test
    fun back_is_not_taken_while_a_screen_is_open_over_the_gallery() {
        var backEnabled by mutableStateOf(false)
        compose.setContent {
            BackHandler { events += "over" }
            NasGalleryScreen(
                NasGalleryState(root = "/p", path = "/p/Camera", loading = false, selection = Selection(true, setOf("/p/Camera/a.jpg"))),
                onOpenFolder = {}, onUp = { events += "up" }, onRetry = {}, onOpenSettings = {}, onOpen = {},
                onCancelSelection = { events += "cancel" }, backEnabled = backEnabled,
            )
        }
        fun back() = compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        back()
        assertEquals(listOf("over"), events)
        backEnabled = true
        compose.waitForIdle()
        back()
        assertEquals(listOf("over", "cancel"), events)
    }

    @Test
    fun folder_index_asks_before_start_and_an_interrupted_run_can_resume() {
        val folder = NasFolder("/p", listOf(entry("/p/Album", true)), emptyList())
        val run = NasIndexRun("r", "scope", "/p", "/p", 1, state = "RUNNING")
        compose.setContent {
            NasGalleryScreen(
                NasGalleryState(root = "/p", path = "/p", loading = false, folder = folder),
                onOpenFolder = {}, onUp = {}, onRetry = {}, onOpenSettings = {}, onOpen = {},
                index = NasIndexProgress(run = run, workActive = false),
                onIndex = { events += "index:$it" },
                onResumeIndex = { events += "resume" },
            )
        }
        compose.onNodeWithTag("nasFolder:Album").performTouchInput { longClick() }
        compose.onNodeWithTag("indexFolderMenuItem").performClick()
        assertEquals(emptyList<String>(), events)
        compose.onNodeWithText("Indexeren starten").performClick()
        compose.onNodeWithText("Indexeren hervatten").performClick()
        assertEquals(listOf("index:/p/Album", "resume"), events)
    }

    @Test
    fun discarding_a_paused_index_requires_confirmation() {
        val run = NasIndexRun("r", "scope", "/p", "/p", 7, state = "PAUSED")
        compose.setContent {
            NasGalleryScreen(
                NasGalleryState(root = "/p", path = "/p", loading = false),
                onOpenFolder = {}, onUp = {}, onRetry = {}, onOpenSettings = {}, onOpen = {},
                index = NasIndexProgress(run = run),
                onDiscardIndex = { id, generation -> events += "discard:$id:$generation" },
            )
        }
        compose.onNodeWithTag("nasIndexDiscard").performClick()
        assertEquals(emptyList<String>(), events)
        compose.onNodeWithTag("nasIndexDiscardConfirm").performClick()
        assertEquals(listOf("discard:r:7"), events)
    }

    @Test
    fun unreachable_nas_offers_retry() {
        show(NasGalleryState(root = "/p", path = "/p", loading = false, error = NasError.UNREACHABLE))
        compose.onNodeWithText("De NAS is niet bereikbaar.").assertIsDisplayed()
        compose.onNodeWithTag("nasRetry").performClick()
        assertEquals(listOf("retry"), events)
    }

    @Test
    fun timeline_shows_month_headers_and_asks_for_more_at_the_end() {
        val december = NasMonth(YearMonth.of(2026, 12), listOf(NasMedia(entry("/p/Camera/2026/12/a.jpg", false), MediaKind.IMAGE)))
        val other = NasMonth(null, listOf(NasMedia(entry("/p/loose.jpg", false), MediaKind.IMAGE)))
        show(NasGalleryState(root = "/p", path = "/p", loading = false, continuous = true, sections = listOf(december, other)))
        compose.onNodeWithText(monthTitle(YearMonth.of(2026, 12))).assertIsDisplayed()
        compose.onNodeWithTag("nasTile:a.jpg").assertIsDisplayed()
        compose.onNodeWithText("Overig").assertIsDisplayed()
        compose.waitForIdle()
        assertEquals(listOf("more"), events)
    }

    @Test
    fun folder_sort_button_toggles_the_folder_order() {
        show(NasGalleryState(root = "/p", path = "/p", loading = false, folder = NasFolder("/p", emptyList(), emptyList())))
        compose.onNodeWithTag("folderSort").performClick()
        assertEquals(listOf("sort"), events)
    }

    private fun showWithRestore(state: NasGalleryState, restore: RestoreState = RestoreState()) = compose.setContent {
        NasGalleryScreen(
            state,
            onOpenFolder = {},
            onUp = {},
            onRetry = {},
            onOpenSettings = {},
            onOpen = { events += "open:${it.name}" },
            onStartSelection = { events += "select:${it.name}" },
            onRestore = { events += "restore:${it.name}" },
            onRestoreSelected = { events += "restoreSelected" },
            onRestoreFolder = { events += "restoreFolder:$it" },
            onConfirmRestore = { all -> events += "confirm:$all" },
            onDismissRestore = { events += "dismiss" },
            restore = restore,
        )
    }

    private fun oneFile(
        selection: Selection = Selection(),
        request: NasRestoreRequest = NasRestoreRequest(),
        presence: PhonePresenceIndex? = null,
    ) = NasGalleryState(
        root = "/p", path = "/p", loading = false,
        folder = NasFolder("/p", emptyList(), listOf(NasMedia(entry("/p/a.jpg", false), MediaKind.IMAGE))),
        selection = selection, restore = request, presence = presence,
    )

    @Test
    fun long_press_offers_restore_for_one_file() {
        showWithRestore(oneFile())
        compose.onNodeWithTag("nasTile:a.jpg").performTouchInput { longClick() }
        compose.onNodeWithTag("restoreMenuItem").performClick()
        assertEquals(listOf("restore:a.jpg"), events)
    }

    @Test
    fun selection_bar_restores_the_selection() {
        showWithRestore(oneFile(Selection(true, setOf("/p/a.jpg"))))
        compose.onNodeWithTag("selectionRestore").performClick()
        assertEquals(listOf("restoreSelected"), events)
    }

    @Test
    fun restore_button_is_disabled_while_queuing() {
        showWithRestore(oneFile(Selection(true, setOf("/p/a.jpg")), NasRestoreRequest(queuing = true)))
        compose.onNodeWithTag("selectionRestore").assertIsNotEnabled()
        compose.onNodeWithText("Terugzetten klaarzetten…").assertIsDisplayed()
    }

    @Test
    fun shows_a_queue_failure_and_the_running_restore_without_notifications() {
        showWithRestore(oneFile(request = NasRestoreRequest(failed = true)), RestoreState(running = RestoreProgress(1, 3)))
        compose.onNodeWithText("Terugzetten kon niet worden gestart. Probeer het opnieuw.").assertIsDisplayed()
        compose.onNodeWithText("Bezig met terugzetten: 1 van 3").assertIsDisplayed()
        compose.onNodeWithText("OK").performClick()
        assertEquals(listOf("dismiss"), events)
    }

    @Test
    fun tiles_tell_whether_the_phone_has_the_file_and_hide_restore_when_it_does() {
        val media = listOf("a", "b", "c", "d").map { NasMedia(entry("/p/$it.jpg", false), MediaKind.IMAGE) }
        showWithRestore(
            NasGalleryState(
                root = "/p", path = "/p", loading = false, folder = NasFolder("/p", emptyList(), media),
                presence = PhonePresenceIndex(present = setOf("/p/a.jpg"), absent = setOf("/p/b.jpg", "/p/d.jpg")),
                restoring = setOf("/p/d.jpg"),
            ),
        )
        compose.onNodeWithTag("presence:a.jpg", useUnmergedTree = true).assertContentDescriptionEquals("Staat op de telefoon")
        compose.onNodeWithTag("presence:b.jpg", useUnmergedTree = true)
            .assertContentDescriptionEquals("Niet op de telefoon: verwijderd of in de prullenbak")
        compose.onNodeWithTag("presence:c.jpg", useUnmergedTree = true).assertContentDescriptionEquals(
            "Onbekend of dit op de telefoon staat, bijvoorbeeld zonder toegang, zonder geheugenkaart of zonder back-upgegevens",
        )
        compose.onNodeWithTag("presence:d.jpg", useUnmergedTree = true).assertContentDescriptionEquals("Wordt teruggezet naar de telefoon")

        compose.onNodeWithTag("nasTile:a.jpg").performTouchInput { longClick() }
        assertEquals(0, compose.onAllNodesWithTag("restoreMenuItem").fetchSemanticsNodes().size)
    }

    @Test
    fun long_press_on_a_folder_offers_restoring_all_of_it() {
        showWithRestore(
            NasGalleryState(root = "/p", path = "/p", loading = false, folder = NasFolder("/p", listOf(entry("/p/Camera", true)), emptyList())),
        )
        compose.onNodeWithTag("nasFolder:Camera").performTouchInput { longClick() }
        compose.onNodeWithTag("restoreFolderMenuItem").performClick()
        assertEquals(listOf("restoreFolder:/p/Camera"), events)
    }

    @Test
    fun asks_before_restoring_files_the_phone_may_have() {
        val confirm = RestoreConfirm(selected = 4, absent = listOf("/p/a.jpg"), unknown = listOf("/p/b.jpg", "/p/c.jpg"), onPhone = 1, alreadyQueued = 0, endSelection = true)
        showWithRestore(oneFile(request = NasRestoreRequest(confirm = confirm)))
        compose.onNodeWithText(
            "Van 2 van de 4 gekozen bestanden is niet bekend of ze op de telefoon staan. Terugzetten kan dan een dubbele kopie maken.",
        ).assertIsDisplayed()
        compose.onNodeWithText("Overgeslagen: 1 al op de telefoon.").assertIsDisplayed()
        compose.onNodeWithText("Toch terugzetten (3)").assertIsDisplayed()
        compose.onNodeWithTag("restoreConfirmAbsent").performClick()
        compose.onNodeWithTag("restoreConfirmAll").performClick()
        compose.onNodeWithTag("restoreConfirmCancel").performClick()
        assertEquals(listOf("confirm:false", "confirm:true", "dismiss"), events)
    }

    @Test
    fun the_result_says_how_many_of_the_chosen_files_were_queued_and_why_others_were_not() {
        showWithRestore(oneFile(request = NasRestoreRequest(outcome = RestoreOutcome(selected = 5, queued = 2, onPhone = 1, alreadyQueued = 1, leftOutUnknown = 1))))
        compose.onNodeWithText(
            "2 bestanden worden op de achtergrond teruggezet. (2 van 5 gekozen.) " +
                "Overgeslagen: 1 al op de telefoon, 1 al in de wachtrij, 1 onbekend, niet gekozen.",
        ).assertIsDisplayed()
    }

    @Test
    fun shows_the_result_of_the_last_restore_in_the_nas_tab_and_dismisses_it() {
        showWithRestore(oneFile(), RestoreState(finished = RestoreSummary("Teruggezet: 0. Stond al op de telefoon: 3. Mislukt: 0.", 1)))
        compose.onNodeWithText("Teruggezet: 0. Stond al op de telefoon: 3. Mislukt: 0.").assertIsDisplayed()
    }
}
