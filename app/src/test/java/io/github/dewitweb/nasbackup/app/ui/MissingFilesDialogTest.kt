// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import io.github.dewitweb.nasbackup.app.status.MissingBlock
import io.github.dewitweb.nasbackup.app.status.MissingFilesDialog
import io.github.dewitweb.nasbackup.app.status.MissingGroups
import io.github.dewitweb.nasbackup.app.status.MissingPhotoGroupKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class MissingFilesDialogTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val settings = NasSettings(photoBaseDir = "/nas", folderBaseDir = "/nas")

    private fun row(
        key: String,
        status: BackupStatus,
        source: String = MediaStoreScanner.SOURCE,
        remotePath: String? = "/nas/$key.jpg",
    ) = BackupFileEntity(
        key = key, source = source, uri = "content://media/$key", name = "$key.jpg", relativePath = "DCIM/$key.jpg",
        size = 1, modifiedAt = 1, capturedAt = 1, status = status, remotePath = remotePath,
    )

    private fun show(groups: MissingGroups, onRestore: (List<BackupFileEntity>) -> Unit = {}) {
        compose.setContent {
            MissingFilesDialog(groups, onRestore = onRestore, onBackUpAgain = {}, onView = {}, onOk = {}, onDismiss = {})
        }
    }

    @Test
    fun a_phone_copy_in_an_earlier_nas_folder_is_not_listed_as_still_on_the_nas() {
        val groups = MissingGroups.of(listOf(row("o", BackupStatus.PHONE_GONE, remotePath = "/old/o.jpg")), settings)
        assertTrue(groups.restorable.isEmpty())
        assertTrue(groups.phoneOnly.isEmpty())
        assertEquals(1, groups.phoneOutside.size)

        show(groups)
        compose.onNodeWithText("Verwijderd van de telefoon; de kopie staat in een eerdere NAS-map en is niet gecontroleerd:").assertIsDisplayed()
        compose.onNodeWithTag("missingPhone").assertDoesNotExist()
    }

    @Test
    fun a_phone_copy_in_the_nas_folder_is_still_listed_as_still_on_the_nas() {
        val groups = MissingGroups.of(listOf(row("r", BackupStatus.PHONE_GONE)), settings)
        assertEquals(1, groups.restorable.size)
        assertTrue(groups.phoneOutside.isEmpty())

        show(groups)
        compose.onNodeWithTag("missingPhone").assertExists()
        compose.onNodeWithTag("missingPhoneOutside").assertDoesNotExist()
    }

    @Test
    fun a_photo_outside_the_nas_folder_can_be_restored_from_its_own_group() {
        val outside = row("o", BackupStatus.PHONE_GONE, remotePath = "/old/o.jpg")
        val restored = mutableListOf<List<BackupFileEntity>>()

        show(MissingGroups.of(listOf(outside), settings)) { restored += it }
        compose.onNodeWithTag("missingPhoneOutsideRestore").performClick()

        assertEquals(listOf(listOf(outside)), restored)
    }

    @Test
    fun a_folder_file_outside_the_nas_folder_has_no_restore_button() {
        val groups = MissingGroups.of(listOf(row("f", BackupStatus.PHONE_GONE, source = "folder", remotePath = "/old/f.jpg")), settings)
        assertEquals(1, groups.phoneOutside.size)

        show(groups)
        compose.onNodeWithTag("missingPhoneOutside").assertExists()
        compose.onNodeWithTag("missingPhoneOutsideRestore").assertDoesNotExist()
    }

    @Test
    fun back_up_again_that_was_blocked_by_unreadable_exclusions_says_so() {
        val groups = MissingGroups.of(listOf(row("n", BackupStatus.NAS_GONE)), settings)
        var blocked by mutableStateOf(false)
        compose.setContent {
            MissingFilesDialog(
                groups, onRestore = {}, onBackUpAgain = { blocked = true }, onView = {}, onOk = {}, onDismiss = {}, backUpBlocked = blocked,
            )
        }
        compose.onNodeWithTag("missingBackUpBlocked").assertDoesNotExist()
        compose.onNodeWithTag("missingBackUpAgain").performClick()
        compose.onNodeWithTag("missingBackUpBlocked").assertExists()
    }

    @Test
    fun back_up_again_tells_why_some_files_were_not_queued() {
        val groups = MissingGroups.of(listOf(row("n", BackupStatus.NAS_GONE)), settings)
        var skipped by mutableStateOf(emptySet<MissingBlock>())
        compose.setContent {
            MissingFilesDialog(
                groups, onRestore = {}, onBackUpAgain = { skipped = setOf(MissingBlock.VIDEOS_OFF, MissingBlock.FOLDER_REMOVED) },
                onView = {}, onOk = {}, onDismiss = {}, backUpSkipped = skipped,
            )
        }
        compose.onNodeWithTag("missingBackUpSkipped").assertDoesNotExist()
        compose.onNodeWithTag("missingBackUpAgain").performClick()
        compose.onNodeWithText("Niet opnieuw geback-upt: bestanden uit een map die niet meer in de instellingen staat.").assertExists()
        compose.onNodeWithText("Niet opnieuw geback-upt: video's. Video's meenemen staat uit in de instellingen.").assertExists()
    }

    @Test
    fun an_excluded_photo_gone_from_the_nas_has_its_own_group_with_a_view_and_no_backup() {
        val groups = MissingGroups.of(listOf(row("e", BackupStatus.NAS_GONE)), settings, excluded = setOf("e"))
        val views = mutableListOf<MissingPhotoGroupKind>()
        compose.setContent { MissingFilesDialog(groups, onRestore = {}, onBackUpAgain = {}, onView = { views += it }, onOk = {}, onDismiss = {}) }

        compose.onNodeWithText("Uitgesloten, NAS-kopie verdwenen:").assertIsDisplayed()
        compose.onNodeWithTag("missingNas").assertDoesNotExist()
        compose.onNodeWithTag("missingBackUpAgain").assertDoesNotExist()
        compose.onNodeWithTag("missingViewExcluded").performClick()
        assertEquals(listOf(MissingPhotoGroupKind.EXCLUDED_NAS_GONE), views)
    }
}
