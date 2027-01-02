// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.dewitweb.nasbackup.app.backup.VerifyResult
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.IntentNote
import io.github.dewitweb.nasbackup.app.data.IntentOrigin
import io.github.dewitweb.nasbackup.app.data.IntentState
import io.github.dewitweb.nasbackup.app.delete.PendingNasDelete
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import io.github.dewitweb.nasbackup.app.status.DiffAction
import io.github.dewitweb.nasbackup.app.status.DiffCacheProblem
import io.github.dewitweb.nasbackup.app.status.DiffEntry
import io.github.dewitweb.nasbackup.app.status.DiffReason
import io.github.dewitweb.nasbackup.app.status.DiffRefresh
import io.github.dewitweb.nasbackup.app.status.DiffSide
import io.github.dewitweb.nasbackup.app.status.DiffSnapshot
import io.github.dewitweb.nasbackup.app.status.DifferenceGroup
import io.github.dewitweb.nasbackup.app.status.DifferenceGroupState
import io.github.dewitweb.nasbackup.app.status.DifferenceGroupViewer
import io.github.dewitweb.nasbackup.app.status.DifferencesScreen
import io.github.dewitweb.nasbackup.app.status.DifferencesUiState
import io.github.dewitweb.nasbackup.app.status.DifferencesViewModel
import io.github.dewitweb.nasbackup.app.status.MissingRestore
import io.github.dewitweb.nasbackup.app.status.NasPreview
import io.github.dewitweb.nasbackup.app.delete.CancelResult
import io.github.dewitweb.nasbackup.app.delete.CloseResult
import io.github.dewitweb.nasbackup.app.delete.EnqueueResult
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "nl")
class DifferencesScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val clicks = mutableListOf<String>()

    private fun row(key: String) = BackupFileEntity(
        key = key, source = MediaStoreScanner.SOURCE, uri = "content://media/$key", name = "$key.jpg", relativePath = "DCIM/$key.jpg",
        size = 1, modifiedAt = 1, capturedAt = 1, status = BackupStatus.PHONE_GONE, remotePath = "/nas/$key.jpg",
    )

    private fun entry(id: String, side: DiffSide, reason: DiffReason? = DiffReason.PHONE_MISSING) = DiffEntry(
        id = id, side = side, reason = reason, row = row(id), nasPath = "/nas/$id.jpg", deletedInApp = side == DiffSide.NAS_ONLY, intentId = null,
    )

    private fun intent(id: String, state: IntentState, note: IntentNote? = null, sent: Boolean = false) = PendingNasDelete(
        id = id, keys = listOf("media:$id"), nasPath = "/nas/$id.jpg", name = "$id.jpg", capturedAt = 1, origin = IntentOrigin.NAS_ONLY,
        state = state, note = note, wait = null, sent = sent, createdAt = 1, updatedAt = 1,
    )

    private fun show(state: DifferencesUiState) = compose.setContent {
        DifferencesScreen(
            state, onFilter = { clicks += "filter:$it" }, onRefresh = {}, onOpen = { _, _ -> },
            onCancel = { clicks += "cancel:$it" }, onAcknowledge = { clicks += "ack:$it" }, onCheckArm = { clicks += "arm:$it" },
            onDismissNote = {}, onClose = {},
        )
    }

    @Test
    fun shows_counts_scope_progress_and_error_and_filters_by_side() {
        val snapshot = DiffSnapshot(
            checkedAt = null, scannedAt = null,
            entries = listOf(entry("a", DiffSide.NAS_ONLY), entry("u", DiffSide.UNKNOWN, DiffReason.PHONE_UNKNOWN)),
        )
        show(DifferencesUiState(snapshot = snapshot, refresh = DiffRefresh(running = true, error = VerifyResult.Unreachable)))

        compose.onNodeWithTag("diffFilter:NAS_ONLY").assertTextEquals("Alleen op NAS (1)")
        compose.onNodeWithTag("diffFilter:UNKNOWN").assertTextEquals("Onbekend (1)")
        compose.onNodeWithTag("diffScope").assertIsDisplayed()
        compose.onNodeWithTag("diffLastChecked").assertIsDisplayed()
        compose.onNodeWithTag("diffProgress").assertIsDisplayed()
        compose.onNodeWithTag("diffError").assertTextEquals("De NAS is niet bereikbaar. Probeer het later opnieuw.")
        compose.onNodeWithTag("differences").performScrollToNode(hasTestTag("diffIntentional"))
        compose.onNodeWithTag("diffIntentional").assertIsDisplayed()
        compose.onNodeWithTag("differences").performScrollToNode(hasTestTag("diffFilter:UNKNOWN"))
        compose.onNodeWithTag("diffFilter:UNKNOWN").performScrollTo().performClick()
        assertEquals(listOf("filter:UNKNOWN"), clicks)
    }

    private fun notBackedUp(id: String, reason: DiffReason? = null) = DiffEntry(
        id = id, side = DiffSide.NOT_BACKED_UP, reason = reason,
        row = row(id).copy(status = BackupStatus.PENDING, remotePath = null), nasPath = null, deletedInApp = false, intentId = null,
    )

    @Test
    fun files_not_backed_up_have_their_own_count_filter_and_label() {
        show(DifferencesUiState(filter = DiffSide.NOT_BACKED_UP, snapshot = DiffSnapshot(
            checkedAt = 1, scannedAt = 1,
            entries = listOf(notBackedUp("n"), notBackedUp("f", DiffReason.BACKUP_FAILED), entry("u", DiffSide.UNKNOWN, DiffReason.PHONE_UNKNOWN)),
        )))
        val list = compose.onNodeWithTag("differences")

        list.performScrollToNode(hasTestTag("diffFilter:NOT_BACKED_UP"))
        compose.onNodeWithTag("diffFilter:NOT_BACKED_UP").assertTextEquals("Alleen op de telefoon, nog niet geback-upt (2)")
        compose.onNodeWithTag("diffFilter:UNKNOWN").assertTextEquals("Onbekend (1)")
        compose.onNodeWithTag("diffFilter:NOT_BACKED_UP").performScrollTo().performClick()
        assertEquals(listOf("filter:null"), clicks)
        list.performScrollToNode(hasTestTag("diffEntry:n"))
        compose.onNodeWithText("Alleen op de telefoon, nog niet geback-upt").assertExists()
        list.performScrollToNode(hasTestTag("diffEntry:f"))
        compose.onNodeWithText("Alleen op de telefoon, nog niet geback-upt: Back-up mislukt: geen bekende back-up").assertExists()
        compose.onNodeWithTag("diffEntry:u").assertDoesNotExist()
    }

    @Test
    fun listed_files_not_backed_up_do_not_go_with_a_phone_that_was_not_checked() {
        var state by mutableStateOf(DifferencesUiState(snapshot = DiffSnapshot(null, null, listOf(notBackedUp("n")))))
        compose.setContent {
            DifferencesScreen(
                state, onFilter = {}, onRefresh = {}, onOpen = { _, _ -> }, onCancel = {}, onAcknowledge = {}, onCheckArm = {},
                onDismissNote = {}, onClose = {},
            )
        }
        compose.onNodeWithText("Telefoon nog niet gecontroleerd sinds de app is gestart.").assertDoesNotExist()
        compose.onNodeWithText("Telefoon laatst gecontroleerd", substring = true).assertDoesNotExist()
        compose.onNodeWithText("NAS nog niet gecontroleerd sinds de app is gestart. Tik op Vernieuwen.").assertExists()

        state = DifferencesUiState(snapshot = DiffSnapshot(null, null, listOf(entry("u", DiffSide.UNKNOWN))))
        compose.onNodeWithText("Telefoon nog niet gecontroleerd sinds de app is gestart.").assertExists()
    }

    @Test
    fun a_file_not_backed_up_only_offers_keep_and_no_nas_copy() {
        val group = DifferenceGroup.of(DiffSide.NOT_BACKED_UP, listOf(notBackedUp("n")))!!
        compose.setContent {
            DifferenceGroupViewer(
                DifferenceGroupState(group, scope = "nas-1", cached = true), intents = emptyList(), onSelect = {},
                onAct = { id, a -> clicks += "$a:$id" }, onShowSource = { _, _ -> }, onConfirmQueue = {}, onDismissConfirm = {}, onClose = {},
            )
        }

        compose.onNodeWithTag("diffGroupLabel").assertTextEquals("Alleen deze groep: Alleen op de telefoon, nog niet geback-upt")
        (DiffAction.entries - DiffAction.KEEP).forEach { compose.onNodeWithTag("diffAct:$it:n").assertDoesNotExist() }
        listOf("diffShowNas:n", "diffShowPhone:n", "diffGroupPreview:n", "diffGroupSaved", "viewerDelete:n").forEach {
            compose.onNodeWithTag(it).assertDoesNotExist()
        }
        compose.onNodeWithTag("diffAct:KEEP:n").performClick()
        assertEquals(listOf("${DiffAction.KEEP}:n"), clicks)
    }

    @Test
    fun saved_comparison_and_write_error_are_visible() {
        show(DifferencesUiState(snapshot = DiffSnapshot(
            checkedAt = 200, scannedAt = 100, entries = listOf(entry("a", DiffSide.NAS_ONLY)),
            scope = "nas", cached = true, cacheProblem = DiffCacheProblem.WRITE,
        )))
        compose.onNodeWithTag("diffSaved").assertIsDisplayed()
        compose.onNodeWithTag("diffCacheError").assertIsDisplayed()
    }

    @Test
    fun only_unsent_requests_can_be_cancelled_and_a_sent_review_only_closes() {
        val intents = listOf(
            intent("w", IntentState.WAITING),
            intent("p", IntentState.BLOCKED, IntentNote.RESTORE_QUEUED),
            intent("a", IntentState.ARMED, IntentNote.ARM_STALE),
            intent("s", IntentState.SENT, sent = true),
            intent("r", IntentState.NEEDS_REVIEW, IntentNote.SENT_UNKNOWN, sent = true),
            intent("c", IntentState.CANCELLED, IntentNote.PHONE_RESTORED),
        )
        show(DifferencesUiState(snapshot = DiffSnapshot(checkedAt = 1, scannedAt = 1, entries = emptyList()), intents = intents))
        val list = compose.onNodeWithTag("differences")

        list.performScrollToNode(hasTestTag("diffCancel:w"))
        list.performScrollToNode(hasTestTag("diffCancel:p"))
        compose.onNodeWithTag("diffCancel:p").performClick()
        list.performScrollToNode(hasTestTag("diffArmCheck:a"))
        compose.onNodeWithTag("diffArmCheck:a").performClick()
        list.performScrollToNode(hasTestTag("diffQueue:s"))
        compose.onNodeWithTag("diffCancel:s").assertDoesNotExist()
        list.performScrollToNode(hasTestTag("diffReviewAck:r"))
        compose.onNodeWithTag("diffCancel:r").assertDoesNotExist()
        compose.onNodeWithTag("diffReviewAck:r").performClick()
        list.performScrollToNode(hasTestTag("diffQueueNote:c"))
        compose.onNodeWithTag("diffQueueNote:c").assertTextEquals("Geannuleerd omdat het bestand terug is gezet op de telefoon.")
        compose.onNodeWithTag("diffCancel:c").assertDoesNotExist()
        assertEquals(listOf("cancel:p", "arm:a", "ack:r"), clicks)
    }

    @Test
    fun a_group_tells_its_side_and_position_and_unknown_files_have_no_delete() {
        val group = DifferenceGroup.of(DiffSide.UNKNOWN, listOf(entry("u", DiffSide.UNKNOWN, DiffReason.PHONE_UNKNOWN), entry("v", DiffSide.UNKNOWN)))!!
        compose.setContent {
            DifferenceGroupViewer(
                DifferenceGroupState(group, scope = null), intents = emptyList(), onSelect = {}, onAct = { id, a -> clicks += "$a:$id" },
                onShowSource = { _, _ -> }, onConfirmQueue = {}, onDismissConfirm = {}, onClose = { clicks += "close" },
            )
        }

        compose.onNodeWithTag("diffGroupLabel").assertTextEquals("Alleen deze groep: Onbekend")
        compose.onNodeWithTag("diffGroupPosition").assertTextEquals("1 van 2")
        compose.onNodeWithTag("diffAct:QUEUE_NAS_DELETE:u").assertDoesNotExist()
        compose.onNodeWithTag("diffAct:DELETE_PHONE:u").assertDoesNotExist()
        compose.onNodeWithTag("viewerDelete:u").assertDoesNotExist()
        compose.onNodeWithTag("diffAct:KEEP:u").performClick()
        compose.onNodeWithTag("diffGroupBack").performClick()
        assertEquals(listOf("${DiffAction.KEEP}:u", "close"), clicks)
    }

    @Test
    fun regression_keep_leaves_the_banner_the_page_and_its_buttons_on_the_same_file() {
        val snapshot = DiffSnapshot(1, 1, listOf(entry("a", DiffSide.PHONE_ONLY), entry("b", DiffSide.PHONE_ONLY)), scope = "nas-1")
        val vm = DifferencesViewModel(
            snapshots = flowOf(snapshot), refreshes = flowOf(DiffRefresh()), startRefresh = {}, intents = flowOf(emptyList()), waits = flowOf(null),
            enqueueNas = { EnqueueResult.Queued(emptyList()) }, cancelIntent = { CancelResult.Cancelled }, closeReview = { _, _ -> CloseResult.CLOSED },
            confirmArm = { true }, authoritative = { _, _, _, _, _ -> true }, check = { null }, restore = { MissingRestore() },
            backUpAgain = { clicks += "backup:${it.key}"; null }, previewNas = { _, _ -> NasPreview() }, deletePhone = {},
        )
        compose.setContent {
            LaunchedEffect(Unit) { vm.watch() }
            val group by vm.group.collectAsState()
            group?.let {
                DifferenceGroupViewer(
                    it, intents = emptyList(), onSelect = vm::select, onAct = vm::act, onShowSource = vm::showSource,
                    onConfirmQueue = vm::confirmQueue, onDismissConfirm = vm::dismissConfirm, onClose = vm::close,
                )
            }
        }
        compose.waitForIdle()
        compose.runOnUiThread { vm.open(DiffSide.PHONE_ONLY) }

        compose.onNodeWithTag("diffAct:KEEP:a").performClick()
        compose.onNodeWithTag("viewerPage:a").assertIsDisplayed()
        compose.onNodeWithTag("diffGroupPosition").assertTextEquals("1 van 2")
        compose.onNodeWithTag("diffGroupMark:a").assertIsDisplayed()
        compose.onNodeWithTag("diffAct:BACK_UP:a").performClick()
        compose.waitForIdle()
        assertEquals(listOf("backup:a"), clicks)

        compose.onNodeWithTag("viewer").performTouchInput { swipeUp() }
        compose.onNodeWithTag("diffGroupPosition").assertTextEquals("2 van 2")
        compose.onNodeWithTag("diffAct:KEEP:b").performClick()
        compose.onNodeWithTag("viewerPage:b").assertIsDisplayed()
        compose.onNodeWithTag("diffGroupMark:b").assertIsDisplayed()
    }

    @Test
    fun a_file_on_both_offers_the_usual_delete_and_tells_it_may_delete_the_NAS_copy() {
        val group = DifferenceGroup.of(DiffSide.BOTH, listOf(entry("b", DiffSide.BOTH, reason = null)))!!
        compose.setContent {
            DifferenceGroupViewer(
                DifferenceGroupState(group, scope = "nas-1"), intents = emptyList(), onSelect = {}, onAct = { id, a -> clicks += "$a:$id" },
                onShowSource = { _, _ -> }, onConfirmQueue = {}, onDismissConfirm = {}, onClose = {},
            )
        }

        compose.onNodeWithTag("diffAct:QUEUE_NAS_DELETE:b").assertDoesNotExist()
        compose.onNodeWithTag("diffDeleteHelp:b").assertIsDisplayed()
        compose.onNodeWithTag("diffAct:DELETE_PHONE:b").assertTextEquals("Verwijderen").performClick()
        assertEquals(listOf("${DiffAction.DELETE_PHONE}:b"), clicks)
    }

    @Test
    fun an_excluded_file_is_shown_as_excluded_and_cannot_be_backed_up_again() {
        val excluded = entry("x", DiffSide.PHONE_ONLY, DiffReason.NAS_MISSING).copy(excluded = true)
        show(DifferencesUiState(snapshot = DiffSnapshot(null, null, listOf(excluded))))
        compose.onNodeWithTag("differences").performScrollToNode(hasTestTag("diffEntry:x"))
        compose.onNodeWithTag("diffExcluded:x", useUnmergedTree = true).assertTextEquals("Uitgesloten van de back-up")

        fun actions(e: DiffEntry) = DifferenceGroupState(DifferenceGroup.of(DiffSide.PHONE_ONLY, listOf(e))!!, "nas").let { it.actions(it.group.current) }
        assertEquals(listOf(DiffAction.KEEP, DiffAction.DELETE_PHONE), actions(excluded))
        assertEquals(listOf(DiffAction.KEEP, DiffAction.BACK_UP, DiffAction.DELETE_PHONE), actions(excluded.copy(excluded = false)))
    }
}
