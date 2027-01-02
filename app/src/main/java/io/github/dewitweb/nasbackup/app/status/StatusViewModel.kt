// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import io.github.dewitweb.nasbackup.app.backup.BackupScheduler
import io.github.dewitweb.nasbackup.app.backup.BackupWorker
import io.github.dewitweb.nasbackup.app.backup.CompleteNasCheck
import io.github.dewitweb.nasbackup.app.backup.NasCheck
import io.github.dewitweb.nasbackup.app.backup.VerifyResult
import io.github.dewitweb.nasbackup.app.backup.checkScope
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.IMPORT_UNSETTLED
import io.github.dewitweb.nasbackup.app.data.StatusCount
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.backupSources
import io.github.dewitweb.nasbackup.app.settings.isInNasRoot
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class StatusUiState(
    val configured: Boolean = false,
    val done: Int = 0,
    /** Backed-up files whose NAS copy is not in the NAS folder set up now: neither safe nor waiting. */
    val inOtherFolder: Int = 0,
    /** Tracked backup records found on the NAS at the last successful verification. */
    val onNasAtVerification: Int? = null,
    val indexedNasPaths: Long? = null,
    /** Waiting files that a backup handles now ([backupSources]); null while the settings are not read. */
    val pending: Int? = 0,
    /** Like [pending], for failed files. */
    val failed: Int? = 0,
    /** Files missing from the phone, the NAS or both; see [BackupStatus.isGone]. Not those gone from both that the user saw. */
    val missing: Int = 0,
    /** Files on the phone without a backup because the user excluded them; not part of the counts above. */
    val excluded: Int = 0,
    /** Excluded files on the phone whose NAS copy is gone; not part of [missing] or [excluded]. */
    val excludedNasGone: Int = 0,
    /** Excluded files on the phone whose NAS copy is in an earlier NAS folder: not in [inOtherFolder], as no backup copies them. */
    val excludedInOtherFolder: Int = 0,
    /** Non-null while a backup is running: files done / total in this run. */
    val running: Pair<Int, Int>? = null,
    /** A backup is queued and waiting for its conditions (e.g. Wi-Fi or charging). */
    val waiting: Boolean = false,
    /** Conditions known to be missing while [waiting]; empty when none is known to be missing. */
    val waitingReasons: List<WaitingReason> = emptyList(),
    val failedFiles: List<BackupFileEntity> = emptyList(),
    val verifying: Boolean = false,
    /** Result of the last complete NAS check or of the last tap on "check NAS", until the next one. */
    val verifyResult: VerifyResult? = null,
    /** When the complete check of [verifyResult] ended; null without one, also when [verifyResult] is a failure. */
    val verifiedAt: Long? = null,
    /** What the files that [verifyResult] did not find on the NAS are now. */
    val verifyLosses: VerifyLosses = VerifyLosses(),
    /** False when a file [verifyResult] did not find was only gone from the NAS; then no result is told when none is left. */
    val verifyAllBothGone: Boolean = true,
) {
    val total: Int get() = done + (pending ?: 0) + (failed ?: 0)
}

/**
 * The files a NAS check did not find, by what they are now. [missing]: on the phone, a backup is offered. [excluded]: on the
 * phone, but excluded by the user. [bothGone]: gone from the phone too and not confirmed yet. [unnamed]: lost, but the user
 * cannot confirm them now, so they are not told; still not all files are on the NAS.
 */
data class VerifyLosses(val missing: Int = 0, val excluded: Int = 0, val bothGone: Int = 0, val unnamed: Int = 0) {
    val isEmpty: Boolean get() = this == VerifyLosses()

    companion object {
        /**
         * Of the files [check] did not find, those still in [gone], also under a new key with the same NAS path (a moved phone
         * file). A file no longer there is confirmed, deleted in the app, queued again or back, and does not count.
         */
        fun of(check: NasCheck, gone: GoneFiles): VerifyLosses {
            val absent = check.facts.filterNot { it.present }
            val keys = absent.mapTo(HashSet()) { it.key }
            val paths = absent.mapTo(HashSet()) { it.remotePath }
            val rows = gone.rows.filter { it.key in keys || it.remotePath in paths }
            val (excluded, missing) = rows.filter { it.status == BackupStatus.NAS_GONE }.partition { it.key in gone.excluded }
            val (unsettled, both) = rows.filter { it.status == BackupStatus.BOTH_GONE }.partition { it.lastError == IMPORT_UNSETTLED }
            // A file that changed during the check has no fact, so what it is now is not known.
            val unknown = ((check.result as? VerifyResult.Checked)?.missing ?: 0) - absent.size
            return VerifyLosses(missing.size, excluded.size, both.size, unsettled.size + unknown.coerceAtLeast(0))
        }
    }
}

class StatusViewModel(
    settings: Flow<NasSettings>,
    counts: Flow<List<StatusCount>>,
    failedFiles: Flow<List<BackupFileEntity>>,
    workInfos: Flow<List<WorkInfo>>,
    private val startBackup: (NasSettings) -> Unit,
    private val retryFailed: suspend () -> Unit,
    private val verifyNas: suspend (NasSettings) -> NasCheck,
    inventory: Flow<Pair<String, Long>?> = flowOf(null),
    /** The excluded phone files that are on the phone, with or without a backup; backed-up ones only matter in an earlier NAS folder. */
    excluded: Flow<List<BackupFileEntity>> = flowOf(emptyList()),
    conditions: Flow<DeviceConditions> = flowOf(DeviceConditions()),
    /** What to ask before a backup the user starts; null when there is nothing to ask. */
    private val askFirst: suspend (NasSettings) -> BackupQuestion? = { null },
    /** Queues files whose NAS copy is missing for the next backup; null when nothing was queued as the exclusions cannot be read. */
    private val backUpAgain: suspend (List<String>) -> Int? = { 0 },
    /** Waiting and failed files no backup takes with the settings now, other than the [excluded] ones: videos while they are off. */
    notTaken: Flow<List<BackupFileEntity>> = flowOf(emptyList()),
    /** The listed missing files, also those not compared with the phone yet ([IMPORT_UNSETTLED]). Each collection starts with the rows at that time. */
    gone: Flow<GoneFiles> = flowOf(GoneFiles()),
    /** Maps the missing files of a check to [VerifyLosses]; off the main thread. */
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    /** The newest complete NAS check, whatever started it; one that [verifyNas] runs is in it before that returns. */
    private val checks: StateFlow<CompleteNasCheck?> = MutableStateFlow(null),
) : ViewModel() {
    private val _question = MutableStateFlow<BackupQuestion?>(null)
    val question: StateFlow<BackupQuestion?> = _question.asStateFlow()

    /** A tap is being handled; the next one is ignored. Main thread only. */
    private var starting = false

    private val verification = MutableStateFlow(Verification())

    /** The last one of [checks] that was shown, or that ended before a result of the button. Main thread only. */
    private var taken: CompleteNasCheck? = null
    private val currentSettings = MutableStateFlow<SettingsSnapshot?>(null)

    init {
        viewModelScope.launch {
            settings.collect { settings ->
                val scope = settings.checkScope()
                val previous = currentSettings.value
                val changed = previous != null && previous.scope != scope
                if (changed) verification.value = verification.value.copy(onNasAtVerification = null, check = null)
                currentSettings.value = SettingsSnapshot(settings, scope, (previous?.generation ?: 0L) + if (changed) 1L else 0L)
            }
        }
        viewModelScope.launch { combine(checks, currentSettings) { _, _ -> }.collect { takeNewest() } }
    }

    /** The queued on-demand backup, if any; its constraints decide which conditions it waits for. */
    private val queuedNow: Flow<WorkInfo?> = workInfos.map { works ->
        works.firstOrNull { it.state == WorkInfo.State.ENQUEUED && BackupScheduler.TAG_NOW in it.tags }
    }

    /** The check with what its missing files are now. The rows are read after the check, so its result never shows with older ones. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val verified: Flow<Pair<Verification, VerifyLosses>> = verification.flatMapLatest { v ->
        val result = v.check?.result
        if (result is VerifyResult.Checked && result.missing > 0) {
            gone.map { v to VerifyLosses.of(v.check, it) }.flowOn(computeDispatcher)
        } else {
            flowOf(v to VerifyLosses())
        }
    }

    private val base = combine(currentSettings, counts, failedFiles, workInfos, verified) { snapshot, c, failed, works, (v, losses) ->
        val s = snapshot?.settings
        val byStatus = c.groupBy { it.status }.mapValues { (_, counts) -> counts.sumOf { it.count } }
        val sources = s?.backupSources
        fun handled(status: BackupStatus) = sources?.let { c.filter { it.status == status && it.source in sources }.sumOf { it.count } }
        // While the settings are not read yet, a file counts as neither.
        val doneInRoot = c.filter { it.status == BackupStatus.DONE }.groupBy { s?.isInNasRoot(it.source, it.remotePath) }
            .mapValues { (_, counts) -> counts.sumOf { it.count } }
        val running = works.firstOrNull { it.state == WorkInfo.State.RUNNING }
        StatusUiState(
            configured = s?.problems()?.isEmpty() == true,
            done = doneInRoot[true] ?: 0,
            inOtherFolder = doneInRoot[false] ?: 0,
            onNasAtVerification = if (snapshot?.scope != null && snapshot.generation == v.generation) v.onNasAtVerification else null,
            pending = handled(BackupStatus.PENDING),
            failed = handled(BackupStatus.FAILED),
            missing = byStatus.filterKeys { it.isGone }.values.sum(),
            running = running?.let { it.progress.getInt(BackupWorker.KEY_DONE, 0) to it.progress.getInt(BackupWorker.KEY_TOTAL, 0) },
            waiting = running == null && works.any { it.state == WorkInfo.State.ENQUEUED && BackupScheduler.TAG_NOW in it.tags },
            failedFiles = failed.filter { sources != null && it.source in sources },
            verifying = v.running,
            verifyResult = v.check?.result,
            verifiedAt = v.endedAt.takeIf { v.check?.result is VerifyResult.Checked },
            verifyLosses = losses,
            verifyAllBothGone = v.check?.facts.orEmpty().filterNot { it.present }.all { it.status == BackupStatus.BOTH_GONE },
        )
    }

    val state: StateFlow<StatusUiState> = combine(base, inventory, currentSettings, conditions, queuedNow) { state, count, settings, device, queued ->
        val reasons = if (state.waiting && queued != null) missingConditions(queued.constraints, device) else emptyList()
        state.copy(indexedNasPaths = count?.takeIf { it.first == settings?.scope }?.second, waitingReasons = reasons) to settings?.settings
    }.combine(excluded) { (state, settings), rows -> state.without(rows, settings) }
        .combine(notTaken) { state, rows -> state.withoutNotTaken(rows) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS, replayExpirationMillis = 0), StatusUiState(pending = null, failed = null))

    /** Takes the excluded [rows] out of the counts and the list; the counts can be a moment older than the rows. */
    private fun StatusUiState.without(rows: List<BackupFileEntity>, settings: NasSettings?): StatusUiState {
        if (rows.isEmpty()) return this
        val (backedUp, noBackup) = rows.partition { it.status == BackupStatus.DONE }
        val byStatus = noBackup.groupingBy { it.status }.eachCount()
        val keys = noBackup.mapTo(HashSet()) { it.key }
        // The next backup does not copy these to the folder set now, so they are not among the files that says that of.
        val elsewhere = if (settings == null) 0 else backedUp.count { !it.isInNasRoot(settings) }
        fun left(count: Int, status: BackupStatus) = (count - (byStatus[status] ?: 0)).coerceAtLeast(0)
        return copy(
            inOtherFolder = (inOtherFolder - elsewhere).coerceAtLeast(0),
            pending = pending?.let { left(it, BackupStatus.PENDING) },
            failed = failed?.let { left(it, BackupStatus.FAILED) },
            missing = left(missing, BackupStatus.NAS_GONE),
            excluded = left(noBackup.size, BackupStatus.NAS_GONE),
            excludedNasGone = byStatus[BackupStatus.NAS_GONE] ?: 0,
            excludedInOtherFolder = elsewhere,
            failedFiles = failedFiles.filterNot { it.key in keys },
        )
    }

    private fun StatusUiState.withoutNotTaken(rows: List<BackupFileEntity>): StatusUiState {
        if (rows.isEmpty()) return this
        val keys = rows.mapTo(HashSet()) { it.key }
        fun left(count: Int?, status: BackupStatus) = count?.let { (it - rows.count { row -> row.status == status }).coerceAtLeast(0) }
        return copy(
            pending = left(pending, BackupStatus.PENDING),
            failed = left(failed, BackupStatus.FAILED),
            failedFiles = failedFiles.filterNot { it.key in keys },
        )
    }

    /** Starts a backup, or first asks about files whose NAS copy is missing ([question]); then nothing starts before [answer]. */
    fun backupNow() {
        val settings = usableSettings() ?: return
        if (starting || _question.value != null) return
        starting = true
        viewModelScope.launch {
            try {
                val question = askFirst(settings)
                if (question == null) start() else _question.value = question
            } finally {
                starting = false
            }
        }
    }

    /** Queues and starts at most once per question. The files are queued first: a start during a backup is ignored. */
    fun answer(answer: BackupAnswer) {
        val asked = _question.value ?: return
        if (starting) return
        if (answer != BackupAnswer.EVERYTHING || usableSettings() == null) {
            _question.value = null
            if (answer != BackupAnswer.CANCEL) start()
            return
        }
        starting = true
        viewModelScope.launch {
            try {
                if (backUpAgain(asked.keys) == null) {
                    _question.value = asked.copy(blocked = true)
                } else {
                    _question.value = null
                    start()
                }
            } finally {
                starting = false
            }
        }
    }

    private fun usableSettings(): NasSettings? = currentSettings.value?.settings?.takeIf { it.problems().isEmpty() }

    private fun start() {
        usableSettings()?.let(startBackup)
    }

    fun retryFailedFiles() {
        viewModelScope.launch {
            retryFailed()
            start()
        }
    }

    /** Checks that backed-up files are still on the NAS; missing ones are only backed up again when the user agrees. */
    fun verifyNas() {
        val snapshot = currentSettings.value?.takeIf { it.scope != null } ?: return
        if (verification.value.running) return
        verification.value = verification.value.copy(running = true, check = null)
        viewModelScope.launch {
            val check = verifyNas(snapshot.settings)
            val result = check.result
            val current = currentSettings.value
            // A check that ends after the NAS scope changed stores no result; running still ends.
            if (current == null || current.scope != snapshot.scope || current.generation != snapshot.generation) {
                verification.value = Verification()
                takeNewest()
                return@launch
            }
            val newest = checks.value?.takeIf { it.scope == snapshot.scope }
            taken = newest
            // A failure is told; a newer check than this one may be complete by now.
            if (result is VerifyResult.Checked && newest != null) show(newest.check, snapshot.generation, newest.endedAt) else show(check, snapshot.generation)
        }
    }

    /** Shows the newest complete check of the NAS set up now, once; while the button's check runs, that one comes first. */
    private fun takeNewest() {
        val newest = checks.value ?: return
        val current = currentSettings.value ?: return
        if (newest === taken || newest.scope != current.scope || verification.value.running) return
        taken = newest
        show(newest.check, current.generation, newest.endedAt)
    }

    private fun show(check: NasCheck, generation: Long, endedAt: Long? = null) {
        val result = check.result
        val count = if (result is VerifyResult.Checked) result.checked - result.missing else null
        verification.value = Verification(check = check, onNasAtVerification = count, generation = generation, endedAt = endedAt)
    }

    private data class SettingsSnapshot(val settings: NasSettings, val scope: String?, val generation: Long)

    private data class Verification(
        val running: Boolean = false,
        val check: NasCheck? = null,
        val onNasAtVerification: Int? = null,
        val generation: Long? = null,
        val endedAt: Long? = null,
    )

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
