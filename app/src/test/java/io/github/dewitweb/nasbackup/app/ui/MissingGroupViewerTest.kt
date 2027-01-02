// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.delete.NasPin
import io.github.dewitweb.nasbackup.app.delete.DeletePlan
import io.github.dewitweb.nasbackup.app.delete.PhoneTarget
import io.github.dewitweb.nasbackup.app.gallery.NasImage
import io.github.dewitweb.nasbackup.app.gallery.NasThumbnail
import io.github.dewitweb.nasbackup.app.gallery.viewerRequest
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import io.github.dewitweb.nasbackup.app.status.MissingAction
import io.github.dewitweb.nasbackup.app.status.MissingBlock
import io.github.dewitweb.nasbackup.app.status.MissingFilesDialog
import io.github.dewitweb.nasbackup.app.status.MissingGroupState
import io.github.dewitweb.nasbackup.app.status.MissingGroupViewer
import io.github.dewitweb.nasbackup.app.status.MissingGroups
import io.github.dewitweb.nasbackup.app.status.MissingMark
import io.github.dewitweb.nasbackup.app.status.MissingPhotoGroup
import io.github.dewitweb.nasbackup.app.status.MissingPhotoGroupKind
import io.github.dewitweb.nasbackup.app.status.NasPreview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class MissingGroupViewerTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private fun row(key: String, status: BackupStatus, source: String = MediaStoreScanner.SOURCE) = BackupFileEntity(
        key = key, source = source, uri = "content://media/$key", name = "$key.jpg", relativePath = "DCIM/$key.jpg",
        size = 1, modifiedAt = 1, capturedAt = 1, status = status, remotePath = "/nas/$key.jpg",
    )

    private val nasGone = listOf(row("a", BackupStatus.NAS_GONE), row("b", BackupStatus.NAS_GONE))

    @Test
    fun banner_counts_within_the_group_and_acts_only_on_the_shown_item() {
        var state by mutableStateOf(MissingGroupState(MissingPhotoGroup.of(MissingPhotoGroupKind.NAS_GONE, nasGone)!!))
        val acts = mutableListOf<Pair<String, MissingAction>>()
        var closed = 0
        compose.setContent {
            MissingGroupViewer(
                state,
                onSelect = { state = state.copy(group = state.group.select(it)) },
                onAct = { key, action -> acts += key to action },
                onConfirmDelete = {},
                onDismissConfirm = {},
                onClose = { closed++ },
            )
        }
        compose.onNodeWithTag("missingGroupLabel").assertTextEquals("Alleen deze groep: verwijderd van de NAS")
        compose.onNodeWithTag("missingGroupPosition").assertTextEquals("1 van 2")
        compose.onNodeWithTag("viewerDelete:a").assertDoesNotExist()
        compose.onNodeWithTag("viewerLock:a").assertDoesNotExist()
        compose.onNodeWithTag("viewerShare:a").assertDoesNotExist()

        compose.onNodeWithTag("viewerPage:a").performTouchInput { swipeLeft() }
        compose.onNodeWithTag("viewer").performTouchInput { swipeUp() }
        compose.onNodeWithTag("missingGroupPosition").assertTextEquals("2 van 2")
        compose.onNodeWithTag("missingGroupBackUp:b").performClick()
        assertEquals(listOf("b" to MissingAction.BACK_UP), acts)

        state = state.copy(marks = mapOf("b" to MissingMark(MissingAction.BACK_UP)))
        compose.onNodeWithTag("missingGroupBackUp:b").assertIsNotEnabled()
        compose.onNodeWithTag("missingGroupStatus:b").assertIsDisplayed()

        state = state.copy(marks = mapOf("b" to MissingMark(MissingAction.BACK_UP, failed = true)))
        compose.onNodeWithTag("missingGroupStatus:b").assertTextEquals(
            "Back-up is niet gelukt. Het bestand ontbreekt nog op de NAS. Probeer het opnieuw via Status > Mislukte opnieuw proberen.",
        )

        compose.onNodeWithTag("missingGroupBack").performClick()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(2, closed)
    }

    @Test
    fun a_recreated_screen_stays_on_the_shown_item() {
        var state by mutableStateOf(MissingGroupState(MissingPhotoGroup.of(MissingPhotoGroupKind.NAS_GONE, nasGone)!!))
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            MissingGroupViewer(
                state, onSelect = { state = state.copy(group = state.group.select(it)) }, onAct = { _, _ -> }, onConfirmDelete = {},
                onDismissConfirm = {}, onClose = {},
            )
        }
        compose.onNodeWithTag("viewer").performTouchInput { swipeUp() }
        compose.onNodeWithTag("missingGroupPosition").assertTextEquals("2 van 2")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("viewerPage:b").assertIsDisplayed()
        compose.onNodeWithTag("missingGroupPosition").assertTextEquals("2 van 2")
    }

    @Test
    fun warning_offers_a_view_per_group_and_no_view_for_folders_or_both_gone() {
        val groups = MissingGroups.of(
            listOf(
                row("p", BackupStatus.PHONE_GONE), row("f", BackupStatus.PHONE_GONE, source = "folder"),
                row("n", BackupStatus.NAS_GONE), row("x", BackupStatus.BOTH_GONE),
            ),
            NasSettings(photoBaseDir = "/nas", folderBaseDir = "/nas"),
        )
        val views = mutableListOf<MissingPhotoGroupKind>()
        var ok = 0
        compose.setContent {
            MissingFilesDialog(groups, onRestore = {}, onBackUpAgain = {}, onView = { views += it }, onOk = { ok++ }, onDismiss = {})
        }
        compose.onNodeWithTag("missingViewNas").performClick()
        compose.onNodeWithTag("missingViewPhone").performScrollTo().performClick()
        compose.onNodeWithTag("missingNoPreviewFolder").assertExists()
        compose.onNodeWithTag("missingNoPreviewBoth").assertExists()

        assertEquals(listOf(MissingPhotoGroupKind.PHONE_GONE, MissingPhotoGroupKind.NAS_GONE), views)
        assertTrue(ok == 0)
    }

    @Test
    fun a_NAS_copy_shows_only_as_read_when_shown_and_tells_why_when_it_cannot_be_read() {
        val group = MissingPhotoGroup.of(MissingPhotoGroupKind.PHONE_GONE, listOf(row("a", BackupStatus.PHONE_GONE), row("b", BackupStatus.PHONE_GONE)))!!
        val items = group.viewerRequest(mapOf("a" to NasPin(1, 5))).items
        assertEquals(NasImage("/nas/a.jpg", 1, 5), items[0].image)
        assertFalse(items[1].image is NasImage || items[1].image is NasThumbnail)

        compose.setContent {
            MissingGroupViewer(
                MissingGroupState(group, previews = mapOf("a" to NasPreview(block = MissingBlock.SURVIVOR_GONE))),
                onSelect = {}, onAct = { _, _ -> }, onConfirmDelete = {}, onDismissConfirm = {}, onClose = {},
            )
        }
        compose.onNodeWithTag("missingGroupPreview:a").assertTextEquals("De overgebleven kopie is ook weg. Er is niets gedaan.")
    }

    @Test
    fun the_delete_confirmation_names_the_copy_that_is_deleted() {
        val phonePlan = DeletePlan(phone = listOf(PhoneTarget("a", "content://media/a")), soleRef = "a", missingNasPath = "/nas/a.jpg")
        var state by mutableStateOf(MissingGroupState(MissingPhotoGroup.of(MissingPhotoGroupKind.NAS_GONE, nasGone)!!, confirm = "a" to phonePlan))
        compose.setContent {
            MissingGroupViewer(state, onSelect = {}, onAct = { _, _ -> }, onConfirmDelete = {}, onDismissConfirm = {}, onClose = {})
        }
        compose.onNodeWithText(
            "De NAS-kopie van dit bestand is al verwijderd. Het bestand op de telefoon is mogelijk de laatste kopie. Het gaat naar de prullenbak van de telefoon.",
        ).assertExists()
        compose.onNodeWithTag("missingGroupConfirmDelete:a").assertTextEquals("Van telefoon verwijderen")

        val phoneGone = MissingPhotoGroup.of(MissingPhotoGroupKind.PHONE_GONE, listOf(row("p", BackupStatus.PHONE_GONE)))!!
        state = MissingGroupState(phoneGone, confirm = "p" to DeletePlan(nasPath = "/nas/p.jpg", soleRef = "p", nasPin = NasPin(1, 5)))
        compose.onNodeWithText(
            "Dit bestand is al van de telefoon verwijderd. De NAS-kopie is mogelijk de laatste kopie. Na verwijderen kan de app het bestand niet meer terugzetten. Het NAS-bestand wordt mogelijk definitief verwijderd.",
            substring = true,
        ).assertExists()
        compose.onNodeWithTag("missingGroupConfirmDelete:p").assertTextEquals("NAS-kopie verwijderen")
    }

    @Test
    fun an_excluded_photo_opens_from_the_phone_and_offers_only_to_acknowledge_one_or_all() {
        val group = MissingPhotoGroup.of(MissingPhotoGroupKind.EXCLUDED_NAS_GONE, nasGone)!!
        val request = group.viewerRequest()
        assertEquals(listOf("content://media/a", "content://media/b"), request.items.map { it.image })
        val seen = mutableListOf<Set<String>>()
        var state by mutableStateOf(MissingGroupState(group))
        compose.setContent {
            MissingGroupViewer(
                state, onSelect = {}, onAct = { _, _ -> }, onConfirmDelete = {}, onDismissConfirm = {}, onClose = {}, onAcknowledge = { seen += it },
            )
        }
        compose.onNodeWithTag("missingGroupLabel").assertTextEquals("Alleen deze groep: uitgesloten, NAS-kopie verdwenen")
        compose.onNodeWithTag("missingGroupExcluded:a").assertTextEquals(
            "Nog op de telefoon, maar wordt niet geback-upt. Weer opnemen via Instellingen > Uitsluitingen maakt opnieuw back-uppen mogelijk.",
        )
        compose.onNodeWithTag("missingGroupBackUp:a").assertDoesNotExist()
        compose.onNodeWithTag("missingGroupDelete:a").assertDoesNotExist()
        compose.onNodeWithTag("missingGroupAcknowledge:a").performClick()
        compose.onNodeWithTag("missingGroupAcknowledgeAll").performClick()
        assertEquals(listOf(setOf("a"), setOf("a", "b")), seen)

        state = MissingGroupState(group.confirmResolved(setOf("a"))!!)
        compose.onNodeWithTag("missingGroupAcknowledge:b").assertExists()
        compose.onNodeWithTag("missingGroupAcknowledgeAll").assertDoesNotExist()
    }
}
