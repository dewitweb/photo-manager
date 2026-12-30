// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.SemanticsMatcher
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.settings.ExclusionAppRow
import io.github.dewitweb.nasbackup.app.settings.ExclusionFolderRow
import io.github.dewitweb.nasbackup.app.settings.ExclusionPhotoRow
import io.github.dewitweb.nasbackup.app.settings.ExclusionsScreen
import io.github.dewitweb.nasbackup.app.settings.ExclusionsState
import io.github.dewitweb.nasbackup.app.settings.PhoneScanState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class ExclusionsScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val appsSwitched = mutableListOf<Pair<String, Boolean>>()
    private val foldersSwitched = mutableListOf<Pair<String, Boolean>>()
    private val photosIncluded = mutableListOf<String>()
    private var includeAll = 0
    private var removed = 0

    private fun show(state: ExclusionsState) {
        compose.setContent {
            ExclusionsScreen(
                state = state,
                onClose = {},
                onApp = { n, e -> appsSwitched += n to e },
                onFolder = { p, e -> foldersSwitched += p to e },
                onIncludePhoto = { photosIncluded += it },
                onIncludeAll = { includeAll++ },
                onRemoveDamaged = { removed++ },
            )
        }
    }

    @Test
    fun `an app switch calls the store with the new value`() {
        show(ExclusionsState(scan = PhoneScanState.READY, apps = listOf(ExclusionAppRow("Camera", 3, excluded = false))))

        compose.onNodeWithTag("app:Camera").performClick()

        assertEquals(listOf("Camera" to true), appsSwitched)
    }

    @Test
    fun `a subfolder of an excluded folder is shown excluded through it with a disabled switch`() {
        show(
            ExclusionsState(
                scan = PhoneScanState.READY,
                folders = listOf(
                    ExclusionFolderRow("DCIM/Camera", 2, excluded = true, through = null),
                    ExclusionFolderRow("DCIM/Camera/Sub", 1, excluded = true, through = "DCIM/Camera"),
                ),
            ),
        )

        compose.onNodeWithText("Via DCIM/Camera").assertIsDisplayed()
        compose.onNodeWithTag("folder:DCIM/Camera/Sub").assertIsNotEnabled()
        compose.onNodeWithTag("folder:DCIM/Camera/Sub").performClick()
        assertEquals(emptyList<Pair<String, Boolean>>(), foldersSwitched)
        compose.onNodeWithTag("folder:DCIM/Camera").performClick()
        assertEquals(listOf("DCIM/Camera" to false), foldersSwitched)
    }

    @Test
    fun `include again on one photo ends only that photo`() {
        show(
            ExclusionsState(
                scan = PhoneScanState.READY,
                photos = listOf(
                    ExclusionPhotoRow("MediaStore:1", "a.jpg", "DCIM/Camera"),
                    ExclusionPhotoRow("MediaStore:2", "b.jpg", "Pictures"),
                ),
            ),
        )

        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag("include:MediaStore:2"))
        compose.onNodeWithTag("include:MediaStore:2").performClick()

        assertEquals(listOf("MediaStore:2"), photosIncluded)
        assertEquals(0, includeAll)
    }

    @Test
    fun `include all again asks first and only the confirm ends the single exclusions`() {
        show(
            ExclusionsState(
                scan = PhoneScanState.READY,
                photos = listOf(ExclusionPhotoRow("MediaStore:1", "a.jpg", "DCIM/Camera")),
            ),
        )

        compose.onNodeWithTag("includeAll").performClick()
        compose.onNodeWithText("Alles weer opnemen?").assertIsDisplayed()
        assertEquals(0, includeAll)

        compose.onNodeWithTag("confirmIncludeAll").performClick()
        assertEquals(1, includeAll)
    }

    @Test
    fun `removing damaged exclusions asks first and says the photos are backed up again`() {
        show(ExclusionsState(scan = PhoneScanState.READY, damaged = 2))

        compose.onNodeWithText("2 beschadigde uitsluitingen").assertIsDisplayed()
        compose.onNodeWithTag("removeDamaged").performClick()
        compose.onNodeWithText("Foto's en video's die deze uitsluitingen nog tegenhielden, worden weer geback-upt bij de volgende back-up.").assertIsDisplayed()
        assertEquals(0, removed)

        compose.onNodeWithTag("confirmRemoveDamaged").performClick()
        assertEquals(1, removed)
    }

    @Test
    fun `unreadable exclusions show an error and no switches`() {
        show(ExclusionsState(unreadable = true, apps = listOf(ExclusionAppRow("Camera", 3, excluded = true))))

        compose.onNodeWithTag("exclusionsUnreadable").assertIsDisplayed()
        compose.onAllNodesWithTag("app:Camera").assertCountEquals(0)
    }

    @Test
    fun `a rule row is one switch with its name, detail and state`() {
        show(
            ExclusionsState(
                scan = PhoneScanState.READY,
                apps = listOf(ExclusionAppRow("WhatsApp", 3, excluded = true)),
                folders = listOf(ExclusionFolderRow("Pictures", 3, excluded = false, through = "Pictures")),
            ),
        )
        val isSwitch = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        compose.onNodeWithTag("app:WhatsApp").assert(isSwitch).assert(hasText("WhatsApp")).assertIsOn()
        compose.onNodeWithTag("folder:Pictures").assert(isSwitch).assert(hasText("Deels via Pictures")).assertIsOff().performClick()
        assertEquals(listOf("Pictures" to true), foldersSwitched)
    }

    @Test
    fun `include again names its photo and the rule that keeps the photo excluded is shown`() {
        show(ExclusionsState(scan = PhoneScanState.READY, photos = listOf(ExclusionPhotoRow("MediaStore:1", "a.jpg", "DCIM/Camera", through = "Camera"))))

        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag("include:MediaStore:1"))
        compose.onNodeWithTag("include:MediaStore:1").assert(hasContentDescription("a.jpg weer opnemen"))
        compose.onNodeWithText("Via Camera").assertExists()
    }
}
