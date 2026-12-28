// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.delete.DeleteDecision
import io.github.dewitweb.nasbackup.app.delete.NasKeepReason
import io.github.dewitweb.nasbackup.app.delete.PhoneChoice
import io.github.dewitweb.nasbackup.app.delete.PhoneChoiceDialog
import io.github.dewitweb.nasbackup.app.delete.PhoneCopiesDialog
import io.github.dewitweb.nasbackup.app.delete.PhoneCopyChoice
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class DeleteDialogsTest {
    @get:Rule
    val compose = createComposeRule()

    private val chosen = mutableListOf<Any>()
    private var dismissed = 0

    private fun ask(question: DeleteDecision.NeedsChoice) = compose.setContent {
        PhoneChoiceDialog(question, onChoose = { chosen += it }, onDismiss = { dismissed++ })
    }

    @Test
    fun ask_dialog_offers_both_options_with_hints() {
        ask(DeleteDecision.NeedsChoice(notOnNas = true, nasKeep = NasKeepReason.NOT_BACKED_UP))
        compose.onNodeWithText("Nog niet veilig op de NAS").assertExists()
        compose.onNodeWithText("NAS-kopie blijft: nog niet veilig op de NAS").assertExists()
        compose.onNodeWithTag("choicePhoneOnly").assertIsEnabled()
        compose.onNodeWithTag("choicePhoneAndNas").assertIsEnabled().performClick()
        assertEquals(listOf<Any>(PhoneChoice.PHONE_AND_NAS), chosen)
    }

    @Test
    fun ask_dialog_without_problems_shows_no_hints() {
        ask(DeleteDecision.NeedsChoice(notOnNas = false, nasKeep = null))
        compose.onNodeWithText("Nog niet veilig op de NAS").assertDoesNotExist()
        compose.onNodeWithText("NAS-kopie blijft", substring = true).assertDoesNotExist()
        compose.onNodeWithTag("choicePhoneOnly").performClick()
        assertEquals(listOf<Any>(PhoneChoice.PHONE_ONLY), chosen)
    }

    @Test
    fun ask_dialog_names_a_locked_NAS_copy_and_cancel_chooses_nothing() {
        ask(DeleteDecision.NeedsChoice(notOnNas = false, nasKeep = NasKeepReason.LOCKED))
        compose.onNodeWithText("NAS-kopie blijft: vergrendeld").assertExists()
        compose.onNodeWithText("Annuleren").performClick()
        assertEquals(1, dismissed)
        assertEquals(emptyList<Any>(), chosen)
    }

    @Test
    fun phone_copies_dialog_disables_deleting_from_the_phone_when_not_allowed() {
        compose.setContent { PhoneCopiesDialog(canDeleteFromPhone = false, onChoose = { chosen += it }, onDismiss = { dismissed++ }) }
        compose.onNodeWithTag("choiceDeleteFromPhone").assertIsNotEnabled()
        compose.onNodeWithTag("choiceExclude").performClick()
        assertEquals(listOf<Any>(PhoneCopyChoice.KEEP_EXCLUDED), chosen)
    }
}
