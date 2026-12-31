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
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.MainActivity
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.UnmatchedExclusion
import io.github.dewitweb.nasbackup.app.dbbackup.DbBackupNow
import io.github.dewitweb.nasbackup.app.dbbackup.DbBackupUiState
import io.github.dewitweb.nasbackup.app.dbbackup.DbConfigStatus
import io.github.dewitweb.nasbackup.app.dbbackup.DbDatabaseStatus
import io.github.dewitweb.nasbackup.app.source.BackupFolder
import io.github.dewitweb.nasbackup.app.settings.ConnectionTestResult
import io.github.dewitweb.nasbackup.app.settings.DbBackupStatus
import io.github.dewitweb.nasbackup.app.settings.NasAddress
import io.github.dewitweb.nasbackup.app.settings.PhoneDeleteMode
import io.github.dewitweb.nasbackup.app.settings.SettingsForm
import io.github.dewitweb.nasbackup.app.settings.SettingsPage
import io.github.dewitweb.nasbackup.app.settings.SettingsScreen
import io.github.dewitweb.nasbackup.app.settings.SettingsUiState
import io.github.dewitweb.nasbackup.app.settings.SharedDirCheck
import io.github.dewitweb.nasbackup.app.settings.SharedDirState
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
    fun a_restored_shared_folder_that_overlaps_is_explained() {
        show(SettingsUiState(loaded = true, form = complete.copy(sharedDir = "/photo")), page = SettingsPage.BACKUP)
        compose.onNodeWithText("De gedeelde map en een back-upmap zijn gelijk", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun the_layout_of_the_shared_folder_is_only_asked_when_there_is_one() {
        show(SettingsUiState(loaded = true, form = complete), page = SettingsPage.BACKUP)
        compose.onNodeWithText("Gedeelde map (optioneel)").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Laat leeg om kopiëren naar een gedeelde map uit te zetten.", substring = true).assertExists()
        compose.onNodeWithTag("shareLayout:PER_DAY").assertDoesNotExist()

        compose.onNodeWithTag("sharedDir").performScrollTo().performTextInput("/photos")
        compose.onNodeWithTag("sharedDir").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Error))
        compose.onNodeWithTag("shareLayout:PER_DAY").performScrollTo().assertIsSelected()
        compose.onNodeWithText("Per maand, bijvoorbeeld 2026/12").performScrollTo().performClick()
        compose.onNodeWithTag("shareLayout:PER_MONTH").assertIsSelected()
        compose.onNodeWithTag("shareLayout:PER_DAY").assertIsNotSelected()
        compose.onNodeWithTag("save").performScrollTo().assertIsEnabled()
    }

    @Test
    fun a_wrong_shared_folder_marks_the_field_and_cannot_be_saved() {
        show(SettingsUiState(loaded = true, form = complete), page = SettingsPage.BACKUP)
        mapOf(
            "photos" to "De gedeelde map is geen geldige map op de NAS",
            "/photo/Phone/x" to "De gedeelde map en een back-upmap zijn gelijk of liggen in elkaar",
        ).forEach { (dir, text) ->
            compose.onNodeWithTag("sharedDir").performScrollTo().performTextReplacement(dir)
            compose.onNodeWithTag("sharedDir").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))
            compose.onAllNodesWithText(text, substring = true).assertCountEquals(1)
            compose.onNodeWithTag("save").performScrollTo().assertIsNotEnabled()
        }
    }

    @Test
    fun a_wrong_shared_folder_without_a_NAS_is_marked_in_the_menu_and_explained_on_the_other_pages() {
        show(SettingsUiState(loaded = true, form = SettingsForm(sharedDir = "photos"), dirty = true), page = SettingsPage.MAIN)
        compose.onAllNodesWithContentDescription("Moet nog ingevuld worden").assertCountEquals(1)
        compose.onNodeWithTag("menu:CONDITIONS").performScrollTo().performClick()
        compose.onNodeWithTag("sharedDirProblem").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("save").performScrollTo().assertIsNotEnabled()
    }

    @Test
    fun the_connection_test_tells_about_the_shared_folder_below_a_good_login() {
        var state by mutableStateOf(SettingsUiState(loaded = true, form = complete))
        compose.setContent {
            SettingsScreen(
                state = state,
                onEdit = {}, onAddFolder = {}, onRemoveFolder = {}, onSave = {}, onTest = {}, onConfirmHostKey = {}, onDismissTestResult = {},
                initialPage = SettingsPage.CONNECTION,
            )
        }
        mapOf(
            SharedDirState.FOUND to "Gedeelde map /photos gevonden. Schrijven",
            SharedDirState.EMPTY to "de schijf niet is gekoppeld",
            SharedDirState.MISSING to "De gedeelde map /photos bestaat niet.",
            SharedDirState.NOT_A_FOLDER to "is geen gewone map",
            SharedDirState.LINK to "wordt via een koppeling",
            SharedDirState.UNREADABLE to "kan niet worden gelezen",
        ).forEach { (found, text) ->
            state = state.copy(testResult = ConnectionTestResult.Ok(NasAddress("192.168.1.10"), emptyList(), SharedDirCheck("/photos", found)))
            compose.onNodeWithText("Verbonden via 192.168.1.10.").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(text, substring = true).performScrollTo().assertIsDisplayed()
        }
        state = state.copy(testResult = ConnectionTestResult.Ok(NasAddress("192.168.1.10"), emptyList()))
        compose.onNodeWithText("/photos", substring = true).assertDoesNotExist()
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

    @Test
    fun main_menu_opens_the_conditions_and_app_data_pages_and_back_returns_to_the_menu() {
        show(SettingsUiState(loaded = true, form = complete), page = SettingsPage.MAIN)
        compose.onNodeWithTag("menu:CONDITIONS").performScrollTo().performClick()
        compose.onNodeWithText("Back-upvoorwaarden").assertIsDisplayed()
        compose.onNodeWithTag("settingsBack").performClick()
        compose.onNodeWithTag("menu:APP_DATA").performScrollTo().performClick()
        compose.onNodeWithText("App-gegevens").assertIsDisplayed()
        compose.onNodeWithTag("settingsBack").performClick()
        compose.onNodeWithTag("menu:CONDITIONS").assertIsDisplayed()
    }

    @Test
    fun conditions_switches_edit_the_form_and_save_works_there() {
        show(SettingsUiState(loaded = true, form = complete), page = SettingsPage.CONDITIONS)
        compose.onNodeWithTag("wifiOnly").assertIsOn().performClick().assertIsOff()
        compose.onNodeWithTag("chargingOnly").assertIsOff().performClick().assertIsOn()
        compose.onNodeWithTag("save").performScrollTo().assertIsEnabled().performClick()
        assertEquals(1, saved)
    }

    @Test
    fun conditions_summary_follows_the_switches() {
        show(SettingsUiState(loaded = true, form = complete), page = SettingsPage.MAIN)
        compose.onNodeWithText("Alleen wifi · ook zonder opladen").assertIsDisplayed()
        compose.onNodeWithTag("menu:CONDITIONS").performScrollTo().performClick()
        compose.onNodeWithTag("wifiOnly").performClick()
        compose.onNodeWithTag("chargingOnly").performClick()
        compose.onNodeWithTag("settingsBack").performClick()
        compose.onNodeWithText("Elk netwerk · alleen tijdens opladen").assertIsDisplayed()
    }

    @Test
    fun app_data_summary_follows_the_switches_and_save_works_there() {
        show(SettingsUiState(loaded = true, form = complete), page = SettingsPage.MAIN)
        compose.onNodeWithText("Database en instellingen op de NAS").assertIsDisplayed()
        compose.onNodeWithTag("menu:APP_DATA").performScrollTo().performClick()
        compose.onNodeWithTag("dbBackupEnabled").performScrollTo().performClick()
        compose.onNodeWithTag("save").performScrollTo().assertIsEnabled()
        compose.onNodeWithTag("settingsBack").performClick()
        compose.onNodeWithText("Alleen de instellingen op de NAS").assertIsDisplayed()
        compose.onNodeWithTag("menu:APP_DATA").performScrollTo().performClick()
        compose.onNodeWithTag("configBackupEnabled").performScrollTo().performClick()
        compose.onNodeWithTag("settingsBack").performClick()
        compose.onNodeWithText("Staat uit").assertIsDisplayed()
    }

    @Test
    fun app_data_page_shows_both_parts_and_each_button_calls_its_own_callback() {
        var restoredDatabase = 0
        var restoredSettings = 0
        var backedUp = 0
        val ready = DbBackupUiState(configured = true)
        compose.setContent {
            SettingsScreen(
                state = SettingsUiState(loaded = true, form = complete),
                onEdit = {}, onAddFolder = {}, onRemoveFolder = {}, onSave = {}, onTest = {},
                onConfirmHostKey = {}, onDismissTestResult = {},
                initialPage = SettingsPage.APP_DATA,
                appDataDatabase = { DbDatabaseStatus(ready, onRestore = { restoredDatabase++ }, onCompareAnyStorage = {}) },
                appDataSettings = { DbConfigStatus(ready, onRestoreConfig = { restoredSettings++ }) },
                appDataBackupNow = { DbBackupNow(ready, onBackupNow = { backedUp++ }) },
            )
        }
        compose.onNodeWithTag("dbBackupEnabled").assertIsDisplayed()
        compose.onNodeWithTag("configBackupEnabled").assertIsDisplayed()
        compose.onNodeWithText("Nog geen database-back-up gemaakt.").assertIsDisplayed()
        compose.onNodeWithText("Nog geen instellingen bewaard.").assertIsDisplayed()
        compose.onNodeWithTag("dbRestore").performScrollTo().performClick()
        compose.onNodeWithTag("configRestore").performScrollTo().performClick()
        compose.onNodeWithTag("dbBackupNow").performScrollTo().performClick()
        assertEquals(1, restoredDatabase)
        assertEquals(1, restoredSettings)
        assertEquals(1, backedUp)
    }

    @Test
    fun with_both_switches_off_the_save_button_is_disabled_and_says_so() {
        compose.setContent {
            DbBackupNow(DbBackupUiState(configured = true, snapshotsEnabled = false), onBackupNow = {})
        }
        compose.onNodeWithTag("dbBackupDisabled").assertIsDisplayed()
        compose.onNodeWithTag("dbBackupNow").assertIsNotEnabled()
    }

    @Test
    fun backup_page_keeps_the_videos_switch_and_no_longer_shows_conditions_or_app_data() {
        show(SettingsUiState(loaded = true, form = complete), page = SettingsPage.BACKUP)
        compose.onNodeWithTag("includeVideos").performScrollTo().assertIsOn()
        compose.onNodeWithTag("wifiOnly").assertDoesNotExist()
        compose.onNodeWithTag("chargingOnly").assertDoesNotExist()
        compose.onNodeWithTag("dbBackupEnabled").assertDoesNotExist()
        compose.onNodeWithTag("configBackupEnabled").assertDoesNotExist()
    }

    @Test
    fun an_invalid_address_is_explained_on_the_other_pages_with_save() {
        show(SettingsUiState(loaded = true, form = complete.copy(addresses = "192.168.1.10\nnot valid")), page = SettingsPage.CONDITIONS)
        compose.onNodeWithTag("wifiOnly").performClick()
        compose.onNodeWithTag("save").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Ongeldig adres: not valid").assertIsDisplayed()
    }

    @Test
    fun the_main_menu_marks_connection_when_an_address_is_invalid() {
        show(SettingsUiState(loaded = true, form = complete.copy(addresses = "192.168.1.10\nnot valid")), page = SettingsPage.MAIN)
        compose.onAllNodesWithContentDescription("Moet nog ingevuld worden").assertCountEquals(1)
    }

    @Test
    fun the_summaries_stay_empty_until_the_settings_are_loaded() {
        show(SettingsUiState(loaded = false, form = SettingsForm(dbBackupEnabled = true, configBackupEnabled = false)), page = SettingsPage.MAIN)
        compose.onNodeWithTag("menu:APP_DATA").assertIsDisplayed()
        compose.onNodeWithText("Alleen de database op de NAS").assertDoesNotExist()
        compose.onNodeWithText("Alleen wifi · ook zonder opladen").assertDoesNotExist()
    }

    @Test
    fun app_data_says_not_set_without_a_NAS_even_when_a_switch_is_on() {
        show(SettingsUiState(loaded = true, form = SettingsForm(dbBackupEnabled = true, configBackupEnabled = false)), page = SettingsPage.MAIN)
        compose.onNodeWithText("Alleen de database op de NAS").assertDoesNotExist()
        compose.onAllNodesWithText("Nog niet ingesteld").assertCountEquals(3)
    }

    @Test
    fun database_status_shows_the_warnings_and_the_compare_button_calls_its_callback() {
        var compared = 0
        val state = DbBackupUiState(
            configured = true,
            undecided = true,
            unmatched = listOf(UnmatchedExclusion(BackupFileEntity("k1", "s", "u", "IMG.jpg", "p", 1L, 0L, 0L), importedKey = "x")),
            unsettled = 2,
            status = DbBackupStatus(lastFailureAt = 0L, lastError = "boom"),
        )
        compose.setContent { DbDatabaseStatus(state, onRestore = {}, onCompareAnyStorage = { compared++ }) }
        compose.onNodeWithText("Kies eerst of je een database-back-up van deze NAS wilt terugzetten.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("1 bestand wacht op je keuze", substring = true).assertIsDisplayed()
        compose.onNodeWithText("2 bestanden uit de teruggezette database", substring = true).assertIsDisplayed()
        compose.onNodeWithText("boom", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("dbCompareAnyStorage").performClick()
        assertEquals(1, compared)
    }

    @Test
    fun settings_status_shows_its_failure_and_the_restore_button_calls_its_callback() {
        var restored = 0
        val state = DbBackupUiState(configured = true, configStatus = DbBackupStatus(lastFailureAt = 0L, lastError = "nope"))
        compose.setContent { DbConfigStatus(state, onRestoreConfig = { restored++ }) }
        compose.onNodeWithText("nope", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("configRestore").performClick()
        assertEquals(1, restored)
    }

    @Test
    fun a_conflict_is_shown_with_reload_on_the_app_data_page() {
        show(SettingsUiState(loaded = true, form = complete, conflict = true), page = SettingsPage.APP_DATA)
        compose.onNodeWithTag("settingsConflict").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("reloadSettings").assertIsDisplayed()
    }
}
