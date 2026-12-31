// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.dewitweb.nasbackup.core.share.ShareLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

/** What the user must still do before the copies can be approved; the first one that applies. */
sealed interface ShareBlocker {
    data object NoPhotos : ShareBlocker

    data object Listing : ShareBlocker

    /** The user must first tell that the changed folders are seen; see [ShareProposalViewModel.acknowledge]. */
    data object FoldersChanged : ShareBlocker

    data class Undated(val count: Int) : ShareBlocker

    data object FoldersUnknown : ShareBlocker

    /** The group of [date] needs a folder. */
    data class NoFolder(val date: LocalDate) : ShareBlocker
}

/** What came of the last approval that queued nothing. */
sealed interface ShareNotice {
    data class NotListed(val problem: ShareListProblem) : ShareNotice

    data object Incomplete : ShareNotice

    /** An unexpected error. */
    data object Failed : ShareNotice

    /** The user stopped the approval before anything was stored. */
    data object Cancelled : ShareNotice
}

/** The question or page opened on top of the proposal. */
sealed interface ShareDialog {
    data class Folder(val date: LocalDate) : ShareDialog

    /** The photos of the group of [date], to give the [selected] ones another day or leave them out. */
    data class Photos(val date: LocalDate, val selected: Set<String> = emptySet()) : ShareDialog

    /** Picks a day for the photos [keys]; cancelling goes back to [from]. */
    data class Day(
        val keys: Set<String>,
        val initial: LocalDate?,
        val from: ShareDialog? = null,
        /** Shown first when there is no [initial] day; no day in it is picked. */
        val month: YearMonth? = null,
    ) : ShareDialog
}

sealed interface ShareScreenState {
    /** Of one proposal; what the screen itself remembers belongs to it. */
    val id: String

    /** [done] of [total] files are read; when all are, the NAS is asked for its folders. */
    data class Loading(override val id: String, val done: Int, val total: Int) : ShareScreenState

    /** There is no proposal: the shared folder is not set up ([notSetUp]) or an unexpected error. */
    data class Stopped(override val id: String, val notSetUp: Boolean) : ShareScreenState

    data class Editing(
        override val id: String,
        val proposal: ShareProposal,
        val listing: Boolean = false,
        /** The folders were shown just now, so a tap can be meant for what was there before; it ends by itself. */
        val settling: Boolean = false,
        /** The approval that is checked or stored now. */
        val approval: String? = null,
        /** [approval] is being stored, so it cannot be cancelled any more. */
        val storing: Boolean = false,
        val notice: ShareNotice? = null,
        /**
         * The groups whose folder is not the one of the last approval, because the folders on the NAS changed; [proposal] has
         * the folders of now. Nothing can be approved until the user tells that they are seen. Null when nothing changed.
         */
        val changed: Set<LocalDate>? = null,
        /** Whether the backup the user asked for could be started; null when not asked. */
        val backupStarted: Boolean? = null,
        val dialog: ShareDialog? = null,
    ) : ShareScreenState {
        val submitting: Boolean get() = approval != null

        val blocker: ShareBlocker?
            get() = when {
                proposal.photos.isEmpty() -> ShareBlocker.NoPhotos
                listing -> ShareBlocker.Listing
                changed != null -> ShareBlocker.FoldersChanged
                proposal.undated.isNotEmpty() -> ShareBlocker.Undated(proposal.undated.size)
                proposal.groups.any { it.folder is ShareFolder.Unknown } -> ShareBlocker.FoldersUnknown
                else -> proposal.groups.firstOrNull { it.folder.name == null }?.let { ShareBlocker.NoFolder(it.date) }
            }

        val canConfirm: Boolean get() = !submitting && !settling && blocker == null

        /** Why the folders are not known or the approval was not possible; null while the NAS is asked. */
        val listProblem: ShareListProblem?
            get() = if (listing || submitting) {
                null
            } else {
                (notice as? ShareNotice.NotListed)?.problem ?: proposal.groups.firstNotNullOfOrNull { (it.folder as? ShareFolder.Unknown)?.problem }
            }

        /** One folder for all is a choice only with a folder per day and photos of more days. */
        val offersOneFolder: Boolean
            get() = proposal.layout == ShareLayout.PER_DAY &&
                (proposal.oneFolder || proposal.photos.mapNotNullTo(HashSet()) { it.date?.day }.size > 1)
    }

    data class Done(override val id: String, val result: ShareSubmitResult) : ShareScreenState
}

/**
 * The proposal for copies to the shared folder, from the selection until the user approved it. It is kept while the screen
 * is made again; after the process died nothing is left and the user starts again. The NAS is asked again by itself only for
 * a year that is new and while every earlier answer was good: after a problem it is asked only when the user taps, as a NAS
 * can block the phone after a few failed logins.
 */
class ShareProposalViewModel(
    /** [ShareProposer.prepare] with the settings of now. */
    private val prepare: suspend (keys: List<String>, progress: (Int) -> Unit) -> ShareProposal?,
    private val listFolders: suspend (ShareProposal) -> ShareProposal,
    /** [ShareProposer.submit]; it calls the second argument just before it stores the copies, and stores nothing when that throws. */
    private val submit: suspend (ShareProposal, beforeStore: () -> Unit) -> ShareSubmission,
    /** Starts the usual backup; false when its settings are not complete. */
    private val startBackup: suspend () -> Boolean,
    /** [ShareProposer.prepareFromNas] with the settings of now. */
    private val prepareFromNas: suspend (paths: List<String>, progress: (Int) -> Unit) -> ShareProposal? = { _, _ -> null },
    /** Time that passes, in milliseconds. */
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    /** How long new folders are shown before they can be approved. */
    private val settleMillis: Long = 1_000,
) : ViewModel() {
    private val _state = MutableStateFlow<ShareScreenState?>(null)

    /** Null while no proposal is open. */
    val state: StateFlow<ShareScreenState?> = _state.asStateFlow()

    private var keys: List<String> = emptyList()
    private var fromNas = false
    private var work: Job? = null

    /** The last answer of the NAS was good, so a new year may be asked for without a tap. */
    private var nasAnswers = true

    /** The moment by [clock] from which the folders of the last listing can be approved. */
    private var settledAt = Long.MIN_VALUE

    /** Opens the proposal for the phone files [selected]; a second tap while one is open does nothing. */
    fun start(selected: List<String>) = open(selected, nas = false)

    /** Like [start], for the files [paths] on the NAS. */
    fun startFromNas(paths: List<String>) = open(paths, nas = true)

    private fun open(selected: List<String>, nas: Boolean) {
        if (selected.isEmpty() || _state.value != null) return
        keys = selected.distinct()
        fromNas = nas
        load()
    }

    /** Starts again with the same photos, without the edits. */
    fun restart() {
        val now = _state.value
        if (now == null || now is ShareScreenState.Loading || now is ShareScreenState.Done || (now as? ShareScreenState.Editing)?.submitting == true) return
        load()
    }

    private fun load() {
        work?.cancel()
        val id = UUID.randomUUID().toString()
        _state.value = ShareScreenState.Loading(id, 0, keys.size)
        val read = if (fromNas) prepareFromNas else prepare
        work = viewModelScope.launch {
            val proposal = try {
                read(keys) { done -> _state.update { if (it is ShareScreenState.Loading && it.id == id) it.copy(done = done) else it } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                warn("No proposal made", e)
                return@launch loaded(id, ShareScreenState.Stopped(id, notSetUp = false))
            }
            loaded(id, if (proposal == null) ShareScreenState.Stopped(id, notSetUp = true) else ShareScreenState.Editing(id, proposal))
        }
    }

    /** Ends the loading of [id]; when that was closed meanwhile the result is dropped, also when a newer one is open. */
    private fun loaded(id: String, result: ShareScreenState) {
        if ((_state.value as? ShareScreenState.Loading)?.id != id) return
        nasAnswers = (result as? ShareScreenState.Editing)?.proposal?.yearsToList?.isEmpty() == true
        _state.value = result
    }

    /**
     * Closes the proposal; nothing is queued. While an approval is checked it only stops that approval, and the proposal stays
     * with its edits. Not while the approval is being stored: its result would be unknown.
     */
    fun close() {
        // Compare-and-set, as [beginStoring] is called on another thread: only one of the two wins.
        while (true) {
            val now = _state.value ?: return
            if (now is ShareScreenState.Editing && now.storing) return
            val checking = (now as? ShareScreenState.Editing)?.takeIf { it.submitting }
            if (!_state.compareAndSet(now, checking?.copy(approval = null, notice = ShareNotice.Cancelled))) continue
            work?.cancel()
            // The check may just have failed to log in.
            if (checking != null) nasAnswers = false
            return
        }
    }

    /** The approval [id] is stored from now on; throws when the user cancelled it. Can be called on any thread. */
    private fun beginStoring(id: String) {
        while (true) {
            val now = editing()?.takeIf { it.approval == id } ?: throw CancellationException("The approval was cancelled")
            if (_state.compareAndSet(now, now.copy(storing = true))) return
        }
    }

    /** The user has seen the changed folders; only after this the proposal can be approved again. */
    fun acknowledge() {
        val now = editing()?.takeIf { !it.submitting } ?: return
        _state.value = now.copy(changed = null)
    }

    /** Changes the proposal and closes the open dialog. */
    fun edit(change: (ShareProposal) -> ShareProposal) {
        val now = editing()?.takeIf { !it.submitting } ?: return
        _state.value = now.copy(proposal = change(now.proposal), dialog = null)
        if (nasAnswers) list()
    }

    fun show(dialog: ShareDialog?) {
        val now = editing()?.takeIf { !it.submitting } ?: return
        _state.value = now.copy(dialog = dialog)
    }

    /** The user asks to try again what the NAS did not answer: the approval, else the folders. */
    fun retry() {
        val now = editing() ?: return
        if (now.notice is ShareNotice.NotListed && now.canConfirm) confirm() else list()
    }

    private fun list() {
        val now = editing() ?: return
        if (now.listing || now.submitting || now.proposal.yearsToList.isEmpty()) return
        _state.value = now.copy(listing = true, notice = null)
        work = viewModelScope.launch {
            val listed = try {
                listFolders(now.proposal)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                warn("Shared folders not listed", e)
                null
            }
            val edited = editing()?.takeIf { it.id == now.id } ?: return@launch
            nasAnswers = listed?.yearsToList?.isEmpty() == true
            _state.value = if (listed == null) {
                edited.copy(listing = false, notice = ShareNotice.Failed)
            } else {
                edited.copy(listing = false, proposal = edited.proposal.withYears(listed.years), settling = settle(now.id))
            }
            // An edit meanwhile can have brought another year.
            if (nasAnswers) list()
        }
    }

    /** Holds approvals for [settleMillis]; returns whether it does. */
    private fun settle(id: String): Boolean {
        if (settleMillis <= 0) return false
        settledAt = clock() + settleMillis
        viewModelScope.launch {
            // A later listing can move the moment.
            while (clock() < settledAt) delay(settledAt - clock())
            _state.update { if (it is ShareScreenState.Editing && it.id == id && clock() >= settledAt) it.copy(settling = false) else it }
        }
        return true
    }

    /** The user approves the proposal as shown. A second tap does nothing, nor does one just after new folders were shown. */
    fun confirm() {
        val now = editing()?.takeIf { it.canConfirm && clock() >= settledAt } ?: return
        val approval = UUID.randomUUID().toString()
        _state.value = now.copy(approval = approval, notice = null, dialog = null)
        work = viewModelScope.launch {
            val answer = try {
                submit(now.proposal) { beginStoring(approval) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                warn("Shared copies not queued", e)
                null
            }
            val edited = editing()?.takeIf { it.approval == approval }?.copy(approval = null, storing = false) ?: return@launch
            if (answer is ShareSubmission.NotListed) nasAnswers = false
            if (answer is ShareSubmission.FoldersChanged) nasAnswers = true
            _state.value = when (answer) {
                is ShareSubmission.Done -> ShareScreenState.Done(now.id, answer.result)
                is ShareSubmission.FoldersChanged -> edited.copy(proposal = answer.proposal, changed = now.proposal.changedFolders(answer.proposal))
                is ShareSubmission.NotListed -> edited.copy(notice = ShareNotice.NotListed(answer.problem))
                ShareSubmission.Incomplete -> edited.copy(notice = ShareNotice.Incomplete)
                null -> edited.copy(notice = ShareNotice.Failed)
            }
        }
    }

    /** Starts the usual backup for the photos without one; the user selects them again after it. */
    fun backUp() {
        val now = editing()?.takeIf { it.backupStarted != true } ?: return
        viewModelScope.launch {
            val started = try {
                startBackup()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                warn("Backup not started", e)
                false
            }
            _state.update { if (it is ShareScreenState.Editing && it.id == now.id) it.copy(backupStarted = started) else it }
        }
    }

    private fun editing() = _state.value as? ShareScreenState.Editing

    private fun warn(message: String, e: Exception) {
        Log.w(ShareRunner.TAG, "$message: ${e.javaClass.simpleName}")
    }
}
