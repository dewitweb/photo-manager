// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.MainActivity
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import io.github.dewitweb.nasbackup.app.settings.ConnectionTestResult
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.PhoneDeleteMode
import io.github.dewitweb.nasbackup.app.settings.SettingsForm
import io.github.dewitweb.nasbackup.app.settings.SettingsPage
import io.github.dewitweb.nasbackup.app.settings.SettingsScreen
import io.github.dewitweb.nasbackup.app.settings.SettingsUiState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class SettingsScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val confirmed = mutableListOf<String>()
    private var dismissed = 0
    private var saved = 0
    private var tested = 0

    private val complete = SettingsForm(addresses = "192.168.1.10", username = "w", password = "p", photoBaseDir = "/photo/Phone")

    private fun show(initial: SettingsUiState, page: SettingsPage = SettingsPage.CONNECTION) {
        var state by mutableStateOf(initial)
        compose.setContent {
            SettingsScreen(
                state = state,
                onEdit = { t -> state = state.copy(form = t(state.form), dirty = true) },
                onAddFolder = {},
                onRemoveFolder = {},
                onSave = { saved++ },
                onTest = { tested++ },
                onConfirmHostKey = { confirmed += it },
                onDismissTestResult = { dismissed++ },
                initialPage = page,
            )
        }
    }

    @Test
    fun typing_updates_the_form_and_enables_save() {
        show(SettingsUiState(loaded = true, form = complete))
        compose.onNodeWithTag("save").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("username").performScrollTo().performTextInput("x")
        compose.onNodeWithTag("save").performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithTag("test").performScrollTo().performClick()
        assertEquals(1, saved)
        assertEquals(1, tested)
    }

    @Test
    fun invalid_address_is_shown_and_blocks_testing() {
        show(SettingsUiState(loaded = true, form = complete.copy(addresses = "192.168.1.10\nnot valid")))
        compose.onNodeWithText("Ongeldig adres: not valid").assertIsDisplayed()
        compose.onNodeWithTag("test").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun typing_a_password_updates_the_form() {
        var latest: SettingsForm? = null
        var state by mutableStateOf(SettingsUiState(loaded = true, form = complete.copy(password = "")))
        compose.setContent {
            SettingsScreen(
                state = state,
                onEdit = { t -> state = state.copy(form = t(state.form), dirty = true); latest = state.form },
                onAddFolder = {}, onRemoveFolder = {}, onSave = {}, onTest = {}, onConfirmHostKey = {}, onDismissTestResult = {},
                initialPage = SettingsPage.CONNECTION,
            )
        }
        compose.onNodeWithTag("password").performScrollTo().performTextInput("geheim")
        compose.waitForIdle()
        assertEquals("geheim", latest?.password)
    }

    @Test
    fun fields_are_disabled_until_settings_are_loaded() {
        show(SettingsUiState(loaded = false))
        compose.onNodeWithTag("username").assertIsNotEnabled()
    }

    @Test
    fun missing_fields_are_explained_once_a_NAS_is_being_set_up() {
        show(SettingsUiState(loaded = true, form = SettingsForm(username = "user")))
        compose.onNodeWithText("Vul minstens één NAS-adres in.").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun an_empty_form_without_a_NAS_shows_no_problems() {
        show(SettingsUiState(loaded = true))
        compose.onNodeWithText("Vul minstens één NAS-adres in.").assertDoesNotExist()
    }

    @Test
    fun extra_folders_without_a_NAS_folder_mark_that_field_and_name_it() {
        val form = complete.copy(folders = listOf(BackupFolder("primary:Download", "Download")), folderBaseDir = "")
        show(SettingsUiState(loaded = true, form = form), page = SettingsPage.BACKUP)
        compose.onNodeWithTag("folderDir").performScrollTo().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))
        compose.onNodeWithText("Vul bij \"Map voor gekozen mappen\" een map op de NAS in", substring = true).assertIsDisplayed()
    }

    @Test
    fun extra_folders_with_a_NAS_folder_do_not_mark_the_field() {
        val form = complete.copy(folders = listOf(BackupFolder("primary:Download", "Download")), folderBaseDir = "/homes/w/Phone")
        show(SettingsUiState(loaded = true, form = form), page = SettingsPage.BACKUP)
        compose.onNodeWithTag("folderDir").performScrollTo().assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Error))
        compose.onNodeWithText("Vul bij \"Map voor gekozen mappen\" een map op de NAS in", substring = true).assertDoesNotExist()
    }

    @Test
    fun an_invalid_photo_folder_marks_that_field_and_names_it() {
        show(SettingsUiState(loaded = true, form = complete.copy(photoBaseDir = "photo")), page = SettingsPage.BACKUP)
        compose.onNodeWithTag("photoDir").performScrollTo().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))
        compose.onNodeWithText("Vul bij \"Map voor foto's en video's\" een map op de NAS in", substring = true).assertIsDisplayed()
    }

    @Test
    fun unknown_host_key_shows_fingerprint_and_can_be_confirmed() {
        val result = ConnectionTestResult.UnknownHostKey(NasAddress("192.168.1.10"), "SHA256:abcdef")
        show(SettingsUiState(loaded = true, form = complete, testResult = result))
        compose.onNodeWithText("SHA256:abcdef", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Dit is mijn NAS").performClick()
        assertEquals(listOf("SHA256:abcdef"), confirmed)
    }

    @Test
    fun changed_host_key_defaults_to_cancelling() {
        val result = ConnectionTestResult.HostKeyChanged(NasAddress("192.168.1.10"), "SHA256:old", "SHA256:new")
        show(SettingsUiState(loaded = true, form = complete, testResult = result))
        compose.onNodeWithText("Let op: andere NAS-sleutel").assertIsDisplayed()
        compose.onNodeWithText("Annuleren").performClick()
        assertEquals(1, dismissed)
        assertEquals(emptyList<String>(), confirmed)
    }

    @Test
    fun ok_result_lists_unwritable_folders() {
        val result = ConnectionTestResult.Ok(NasAddress("192.168.1.10"), listOf("/photo/Phone"))
        show(SettingsUiState(loaded = true, form = complete, testResult = result))
        compose.onNodeWithText("Verbonden via 192.168.1.10.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Kan niet schrijven in: /photo/Phone", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun folder_name_is_derived_from_the_tree_id() {
        assertEquals("Download", MainActivity.folderName("primary:Download"))
        assertEquals("WhatsApp", MainActivity.folderName("primary:Android/media/com.whatsapp/WhatsApp/"))
        assertEquals("Telefoon", MainActivity.folderName("primary:"))
    }

    @Test
    fun main_menu_summarises_each_page_and_opens_it() {
        show(
            SettingsUiState(loaded = true, form = SettingsForm(addresses = "192.168.1.10", username = "user", photoBaseDir = "")),
            page = SettingsPage.MAIN,
        )
        compose.onNodeWithText("192.168.1.10 · user").assertIsDisplayed()
        compose.onNodeWithText("Alleen van de telefoon, en alleen als hij volgens de laatste back-up en NAS-controle veilig op de NAS staat (werkt ook offline)").assertIsDisplayed()
        compose.onAllNodesWithContentDescription("Moet nog ingevuld worden").assertCountEquals(2)

        compose.onNodeWithTag("menu:BACKUP").performClick()
        compose.onNodeWithTag("photoDir").assertIsDisplayed()
        compose.onNodeWithTag("settingsBack").performClick()
        compose.onNodeWithTag("menu:GALLERY").performClick()
        compose.onAllNodesWithText("Tijdlijn of per map kies je bovenaan in de Telefoon- en NAS-tab.").assertCountEquals(1)
    }

    @Test
    fun the_settings_section_is_named_synchronisatie_and_still_opens_the_gallery_page() {
        show(SettingsUiState(loaded = true, form = complete), page = SettingsPage.MAIN)
        compose.onAllNodesWithText("Galerij").assertCountEquals(0)
        compose.onNodeWithText("Synchronisatie").assertIsDisplayed()

        compose.onNodeWithTag("menu:GALLERY").performClick()
        compose.onNodeWithText("Synchronisatie").assertIsDisplayed()
        compose.onAllNodesWithText("Tijdlijn of per map kies je bovenaan in de Telefoon- en NAS-tab.").assertCountEquals(1)
    }

    @Test
    fun choosing_a_swipe_delete_mode_updates_the_form() {
        var state by mutableStateOf(SettingsUiState(loaded = true, form = complete))
        compose.setContent {
            SettingsScreen(
                state = state,
                onEdit = { t -> state = state.copy(form = t(state.form), dirty = true) },
                onAddFolder = {}, onRemoveFolder = {}, onSave = {}, onTest = {}, onConfirmHostKey = {}, onDismissTestResult = {},
                initialPage = SettingsPage.GALLERY,
            )
        }
        PhoneDeleteMode.entries.forEach { compose.onNodeWithTag("deleteMode:${it.name}").performScrollTo().assertIsDisplayed() }
        compose.onNodeWithText("Altijd vragen").assertIsDisplayed()
        compose.onNodeWithTag("deleteMode:PHONE_ONLY").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(PhoneDeleteMode.PHONE_ONLY, state.form.phoneSwipeDelete)
        compose.onNodeWithTag("save").performScrollTo().assertIsEnabled()
        compose.onNodeWithTag("deleteMode:ASK").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(PhoneDeleteMode.ASK, state.form.phoneSwipeDelete)
    }

    @Test
    fun without_a_NAS_the_gallery_page_shows_a_hint_instead_of_delete_modes() {
        compose.setContent {
            SettingsScreen(
                state = SettingsUiState(loaded = true, form = SettingsForm(phoneSwipeDelete = PhoneDeleteMode.ASK)),
                onEdit = {}, onAddFolder = {}, onRemoveFolder = {}, onSave = {}, onTest = {}, onConfirmHostKey = {}, onDismissTestResult = {},
                initialPage = SettingsPage.GALLERY,
                localOnly = true,
            )
        }
        compose.onNodeWithTag("swipeDeleteLocalOnly").assertIsDisplayed()
        PhoneDeleteMode.entries.forEach { compose.onNodeWithTag("deleteMode:${it.name}").assertDoesNotExist() }
    }

    @Test
    fun main_menu_shows_the_ask_mode() {
        show(SettingsUiState(loaded = true, form = complete.copy(phoneSwipeDelete = PhoneDeleteMode.ASK)), page = SettingsPage.MAIN)
        compose.onNodeWithText("Altijd vragen").assertIsDisplayed()
    }

    @Test
    fun privacy_page_opens_and_switch_calls_its_immediate_callback() {
        var block by mutableStateOf<Boolean?>(true)
        compose.setContent {
            SettingsScreen(
                state = SettingsUiState(loaded = true),
                onEdit = {}, onAddFolder = {}, onRemoveFolder = {}, onSave = {}, onTest = {},
                onConfirmHostKey = {}, onDismissTestResult = {},
                blockScreenCapture = block,
                onBlockScreenCaptureChange = { block = it },
            )
        }
        compose.onNodeWithTag("menu:PRIVACY").performScrollTo().performClick()
        compose.onNodeWithText("Privacy en beveiliging").assertIsDisplayed()
        compose.onNodeWithTag("blockScreenCapture").assertIsOn().performClick().assertIsOff()
        assertEquals(false, block)
        compose.onNodeWithTag("save").assertDoesNotExist()
    }
}
