// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.KeyStatus
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.delete.BatchDecision
import io.github.dewitweb.nasbackup.app.delete.BatchPlan
import io.github.dewitweb.nasbackup.app.delete.BatchSummary
import io.github.dewitweb.nasbackup.app.delete.DeletePlan
import io.github.dewitweb.nasbackup.app.delete.PhoneChoice
import io.github.dewitweb.nasbackup.app.delete.PhoneTarget
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.isInNasRoot
import io.github.dewitweb.nasbackup.app.source.MediaCategory
import io.github.dewitweb.nasbackup.app.source.MediaExclusions
import io.github.dewitweb.nasbackup.core.media.FolderOrder
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.MediaTypes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.io.IOException

data class PhoneItem(
    val key: String,
    val uri: String,
    val name: String,
    val kind: MediaKind,
    /** Null when the file has not been seen by a backup run yet (it will be backed up). */
    val status: BackupStatus?,
    /** Folder on the phone, e.g. `DCIM/Camera`. */
    val folder: String = "",
    val capturedAtMillis: Long = 0,
    /** Locked against deleting from the phone. */
    val locked: Boolean = false,
    /** Backed up, but the NAS copy is not in the NAS folder set up now. */
    val inOtherFolder: Boolean = false,
)

/** The backup status of the phone file [key]; [inOtherFolder] as in [PhoneItem.inOtherFolder]. */
data class PhoneBackup(val key: String, val status: BackupStatus, val inOtherFolder: Boolean)

/** The backup status per phone file of [source], judged by the NAS folder in [settings]. */
fun phoneBackups(source: String, rows: Flow<List<KeyStatus>>, settings: Flow<NasSettings>): Flow<List<PhoneBackup>> =
    combine(rows, settings) { list, current ->
        list.map { row ->
            val backedUp = row.status == BackupStatus.DONE || row.status == BackupStatus.PHONE_GONE
            PhoneBackup(row.key, row.status, backedUp && !current.isInNasRoot(source, row.remotePath))
        }
    }

data class MonthGroup(val month: YearMonth, val items: List<PhoneItem>)

/** NAS presence from the last known backup or verification status, not a live NAS check. */
enum class NasPresence { PRESENT, ABSENT, OTHER_FOLDER, UNKNOWN }

/** Where a grouped delete of the Phone-tab selection waits for the user. */
sealed interface PhoneDeleteStep {
    /** "Altijd vragen": one question for the whole group. */
    data class Ask(val targets: List<PhoneTarget>, val question: BatchDecision.NeedsChoice) : PhoneDeleteStep

    /** "Media beheren" is asked about first, as before a swipe delete. */
    data class ManageMedia(val plan: BatchPlan) : PhoneDeleteStep

    data class ConfirmOriginals(val plan: BatchPlan) : PhoneDeleteStep

    /** Every selected item is left out (e.g. locked); [summary] tells why. */
    data class NothingToDelete(val summary: BatchSummary) : PhoneDeleteStep

    /** Another grouped delete is still scheduled or running; nothing was scheduled. */
    data object Busy : PhoneDeleteStep

    /** The facts could not be read; nothing was scheduled. */
    data object Failed : PhoneDeleteStep

    data object Changed : PhoneDeleteStep
}

/** An app folder on the phone (Camera, WhatsApp, …) with its items, newest first. */
data class PhoneFolder(val name: String, val items: List<PhoneItem>)

/** What an exclude from the app did, for the snackbar. */
sealed interface ExcludeNotice {
    data class Excluded(val keys: Set<String>) : ExcludeNotice
    data object Failed : ExcludeNotice
    data object UndoFailed : ExcludeNotice
}

data class PhoneGalleryState(
    val loading: Boolean = true,
    val months: List<MonthGroup> = emptyList(),
    /** Media access missing or revoked. */
    val noPermission: Boolean = false,
    /** Show app folders instead of the timeline. */
    val byFolder: Boolean = false,
    /** Folders listed Z-A instead of 0-9, a-z. */
    val folderSortDescending: Boolean = false,
    /** The folder opened in folder view, or null for the folder list. */
    val openFolder: String? = null,
    /** Items picked for sharing, by key. */
    val selection: Selection = Selection(),
    /** Photos and videos left out of the app by the user; they are not in [months]. */
    val hiddenCount: Int = 0,
    /** Backup status of every phone file with one, shown or hidden, so the NAS tab still knows what is on the phone. */
    val backupByKey: Map<String, PhoneBackup> = emptyMap(),
    /** A scan asked for by the refresh button runs; the shown items stay until it ends. */
    val refreshing: Boolean = false,
    /** How many scans asked for by the refresh button have ended; the screen scrolls to the top once per new value. */
    val refreshCount: Int = 0,
) {
    /** The shown items newest first. */
    val items: List<PhoneItem> get() = months.flatMap { it.items }

    fun nasPresenceOf(key: String): NasPresence {
        val backup = backupByKey[key]
        return when (backup?.status) {
            BackupStatus.DONE, BackupStatus.PHONE_GONE -> if (backup.inOtherFolder) NasPresence.OTHER_FOLDER else NasPresence.PRESENT
            BackupStatus.NAS_GONE, BackupStatus.BOTH_GONE -> NasPresence.ABSENT
            BackupStatus.PENDING, BackupStatus.FAILED, BackupStatus.EXCLUDED, null -> NasPresence.UNKNOWN
        }
    }

    val lockedKeys: Set<String> get() = items.filter { it.locked }.mapTo(HashSet()) { it.key }

    /** App folders by name, [OTHER_FOLDER] last; items without a folder are under [OTHER_FOLDER]. */
    val folders: List<PhoneFolder>
        get() = items.groupBy { MediaCategory.of("${it.folder}/${it.name}") ?: OTHER_FOLDER }
            .map { (name, inFolder) -> PhoneFolder(name, inFolder) }
            .sortedWith(compareBy<PhoneFolder> { it.name == OTHER_FOLDER }.thenBy(FolderOrder.comparator(folderSortDescending)) { it.name })

    /** What the viewer swipes through: the open folder, or everything. */
    val shownItems: List<PhoneItem> get() = openFolder?.let { open -> folders.firstOrNull { it.name == open }?.items.orEmpty() } ?: items

    val selectedItems: List<PhoneItem> get() = items.filter { it.key in selection.keys }

    companion object {
        const val OTHER_FOLDER = ""
    }
}

/**
 * Local photos/videos newest first, grouped by month, each with its live backup status.
 * Scans run one at a time; while the gallery is shown it scans again after the media on the phone changed.
 */
class PhoneGalleryViewModel(
    private val scan: suspend () -> List<ScannedFile>,
    statuses: Flow<List<PhoneBackup>>,
    private val zone: ZoneId = ZoneId.systemDefault(),
    locks: Flow<List<String>> = flowOf(emptyList()),
    private val setLocked: suspend (key: String, locked: Boolean) -> Unit = { _, _ -> },
    byFolder: Flow<Boolean> = flowOf(false),
    private val setByFolder: suspend (Boolean) -> Unit = {},
    folderSortDescending: Flow<Boolean> = flowOf(false),
    private val setFolderSortDescending: suspend (Boolean) -> Unit = {},
    /** Keys left out at once, e.g. while their deletion can still be undone. */
    hidden: Flow<Set<String>> = flowOf(emptySet()),
    /** Keys moved to the Android trash; they stay out until the next scan no longer finds them. */
    trashed: Flow<Set<String>> = emptyFlow(),
    /** Emits when the phone's media changed, e.g. after a restore; only collected while the gallery is shown. */
    private val changes: Flow<Unit> = emptyFlow(),
    /** Decides a grouped delete of the selection, with the same rules as a swipe ([io.github.dewitweb.nasbackup.app.delete.DeleteExecutor.decide]).
     * The set holds the keys that the answered question showed as on the NAS. */
    private val decideDelete: suspend (List<PhoneTarget>, PhoneChoice?, Set<String>) -> BatchDecision = { _, _, _ -> BatchDecision.Delete(BatchPlan(emptyList())) },
    /** True when "Media beheren" should be asked about first, as before a swipe delete. */
    private val askManageMedia: suspend () -> Boolean = { false },
    /** Remembers that the user goes on without "Media beheren". */
    private val declineManageMedia: suspend () -> Unit = {},
    /** Schedules a grouped delete; false while another one is scheduled or running. */
    private val scheduleDelete: (BatchPlan) -> Boolean = { false },
    private val hasOriginals: suspend (BatchPlan) -> Boolean = { false },
    private val approveOriginal: suspend (DeletePlan) -> DeletePlan? = { it },
    exclusions: Flow<MediaExclusions> = flowOf(MediaExclusions()),
    /** Leaves these phone files out of the app; nothing is deleted. Returns the keys that were not excluded before. */
    private val excludePhotos: suspend (Collection<ScannedFile>) -> Set<String> = { emptySet() },
    /** Ends the exclusion of the single photos and videos with these keys. */
    private val includePhotos: suspend (Set<String>) -> Unit = {},
    /** Runs the filtering, sorting and grouping of the phone files; tests replace it to stay deterministic. */
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    /** Logs a scan that failed; the message holds no file names or paths. */
    private val warn: (message: String, cause: Exception) -> Unit = { _, _ -> },
) : ViewModel() {
    private val scanned = MutableStateFlow(Scanned(null, 0))
    private val removed = MutableStateFlow(emptySet<String>())
    private val files = combine(scanned, hidden, removed) { shown, h, r ->
        val scan = shown.scan
        if (scan is Scan.Files && (h.isNotEmpty() || r.isNotEmpty())) shown.copy(scan = Scan.Files(scan.files.filter { it.key !in h && it.key !in r })) else shown
    }
    private val openFolder = MutableStateFlow<String?>(null)
    /** Unreadable exclusions hide nothing: every file is shown. */
    private val readableExclusions = exclusions.catch { e ->
        if (e !is IOException) throw e
        emit(MediaExclusions())
    }
    private val backup = combine(statuses, readableExclusions) { list, rules -> list.associateBy { it.key } to rules }
    private val folderView = combine(byFolder, folderSortDescending) { folders, descending -> folders to descending }
    private val selection = MutableStateFlow(Selection())
    private val scanRequests = Channel<Unit>(Channel.CONFLATED)
    private val exclusionNotices = Channel<ExcludeNotice>(Channel.BUFFERED)

    /** The results of [excludeSelected] and [undoExclude], for a snackbar. */
    val excludeNotices: Flow<ExcludeNotice> = exclusionNotices.receiveAsFlow()
    private val tapped = MutableStateFlow(false)
    private val refreshing = MutableStateFlow(false)

    val state: StateFlow<PhoneGalleryState> = combine(files, backup, locks, folderView, openFolder) { shown, (backups, rules), locked, (folders, descending), open ->
        when (val scanned = shown.scan) {
            null -> PhoneGalleryState(loading = true, byFolder = folders, folderSortDescending = descending, refreshCount = shown.refreshCount)
            is Scan.NoPermission -> PhoneGalleryState(loading = false, noPermission = true, byFolder = folders, folderSortDescending = descending, refreshCount = shown.refreshCount)
            is Scan.Files -> {
                val (included, excluded) = scanned.files.partition { !rules.excludes(it) }
                val onPhone = scanned.files.mapTo(HashSet()) { it.key }
                PhoneGalleryState(
                    loading = false,
                    months = group(included, backups, locked.toSet()),
                    byFolder = folders,
                    folderSortDescending = descending,
                    openFolder = open.takeIf { folders },
                    hiddenCount = excluded.size,
                    backupByKey = backups.filterKeys { it in onPhone },
                    refreshCount = shown.refreshCount,
                )
            }
        }
    }.flowOn(computeDispatcher)
        .combine(selection) { s, picked -> s.copy(selection = picked.within(s.items.mapTo(HashSet()) { it.key })) }
        // Items that left the list (hidden, deleted, trashed) also leave the selection, so they come back unselected.
        .onEach { s -> selection.update { it.within(s.items.mapTo(HashSet()) { item -> item.key }) } }
        .combine(refreshing) { s, busy -> s.copy(refreshing = busy) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), PhoneGalleryState())

    init {
        // A request during a scan queues one more scan, so an older scan never replaces a newer result.
        viewModelScope.launch {
            for (request in scanRequests) {
                val tap = tapped.value
                tapped.value = false
                refreshing.value = tap
                try {
                    scanNow(tap)
                } finally {
                    refreshing.value = false
                }
            }
        }
        rescan()
        viewModelScope.launch {
            trashed.collect { keys ->
                removed.update { it + keys }
                rescan()
            }
        }
        viewModelScope.launch { watchChanges() }
    }

    /** The refresh button: scans again. A tap during a scan queues one more, which then also shows [PhoneGalleryState.refreshing]. */
    fun refresh() {
        tapped.value = true
        refreshing.value = true
        scanRequests.trySend(Unit)
    }

    /** Called each time the gallery is started again: scans without the refresh indicator or a scroll. */
    fun onShown() {
        rescan()
    }

    private fun rescan() {
        scanRequests.trySend(Unit)
    }

    /** Publishes the result and, for a scan asked for by a tap, the new count in the same value, so they reach the state together. */
    private suspend fun scanNow(tap: Boolean) {
        val trashedBefore = removed.value
        val before = scanned.value
        val result = try {
            Scan.Files(scan())
        } catch (e: SecurityException) {
            warn("Phone media access denied", e)
            Scan.NoPermission
        } catch (e: IOException) {
            // MediaStore did not answer: keep showing the last scan.
            warn("Phone media scan failed; the last scan stays shown", e)
            before.scan
        }
        scanned.value = Scanned(result, before.refreshCount + if (tap) 1 else 0)
        removed.update { it - trashedBefore }
    }

    /** While the state is collected: scans when [changes] settle, and once when shown again, as changes were not watched. */
    @OptIn(FlowPreview::class)
    private suspend fun watchChanges() {
        var shownBefore = false
        scanned.subscriptionCount.map { it > 0 }.distinctUntilChanged().collectLatest { shown ->
            if (!shown) return@collectLatest
            if (shownBefore) rescan()
            shownBefore = true
            changes.debounce(CHANGE_DEBOUNCE_MS).collect { rescan() }
        }
    }

    /** Switches between timeline and folder view; the choice is remembered. */
    fun showByFolder(byFolder: Boolean) {
        openFolder.value = null
        clearSelection()
        viewModelScope.launch { setByFolder(byFolder) }
    }

    /** Switches the folder order between 0-9, a-z and z-a; the choice is shared with the NAS tab. */
    fun toggleFolderSort() {
        val descending = !state.value.folderSortDescending
        viewModelScope.launch { setFolderSortDescending(descending) }
    }

    fun openFolder(name: String) {
        openFolder.value = name
        clearSelection()
    }

    fun closeFolder() {
        openFolder.value = null
        clearSelection()
    }

    /** Starts select mode with [key] picked. */
    fun startSelection(key: String) {
        selection.update { it.start(key) }
    }

    fun toggleSelected(key: String) {
        selection.update { it.toggle(key) }
    }

    /** Leaves select mode. */
    fun clearSelection() {
        selection.value = Selection()
    }

    fun toggleLock(item: PhoneItem) {
        viewModelScope.launch { setLocked(item.key, !item.locked) }
    }

    fun toggleLock(key: String) {
        state.value.items.firstOrNull { it.key == key }?.let(::toggleLock)
    }

    /**
     * Leaves the selected photos and videos out of the app. Nothing is deleted. The selection ends once they are
     * excluded; on an error nothing is hidden and the selection stays.
     */
    fun excludeSelected() {
        val keys = state.value.selectedItems.mapTo(HashSet()) { it.key }
        val files = (scanned.value.scan as? Scan.Files)?.files.orEmpty().filter { it.key in keys }
        if (files.isEmpty()) return
        viewModelScope.launch {
            try {
                val added = excludePhotos(files)
                clearSelection()
                if (added.isNotEmpty()) exclusionNotices.send(ExcludeNotice.Excluded(added))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                exclusionNotices.send(ExcludeNotice.Failed)
            }
        }
    }

    /** Takes back the exclusion that [excludeSelected] added for [keys]. */
    fun undoExclude(keys: Set<String>) {
        viewModelScope.launch {
            try {
                includePhotos(keys)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                exclusionNotices.send(ExcludeNotice.UndoFailed)
            }
        }
    }

    private val _deleteStep = MutableStateFlow<PhoneDeleteStep?>(null)

    /** Where the grouped delete of the selection waits for the user; kept across a screen rotation. */
    val deleteStep: StateFlow<PhoneDeleteStep?> = _deleteStep.asStateFlow()
    private var deciding: Job? = null

    private class DeleteRequest(
        val targets: List<PhoneTarget>,
        val ofSelection: Boolean,
        val guard: (suspend (BatchPlan) -> Boolean?)?,
    )

    private var deleteRequest: DeleteRequest? = null

    /** Deletes the selected items as one group; the selection ends only once the delete is scheduled. */
    fun deleteSelected() {
        val targets = state.value.selectedItems.map { PhoneTarget(it.key, it.uri) }
        if (targets.isEmpty() || !idle()) return
        val request = DeleteRequest(targets, ofSelection = true, guard = null)
        deleteRequest = request
        decide(request, null)
    }

    /** Deletes [targets] from elsewhere (the differences) as one group, with the usual questions; the selection stays. */
    fun deleteTargets(targets: List<PhoneTarget>, guarded: (suspend (BatchPlan) -> Boolean?)? = null) {
        if (targets.isEmpty() || !idle()) return
        val request = DeleteRequest(targets.toList(), ofSelection = false, guard = guarded)
        deleteRequest = request
        decide(request, null)
    }

    private fun idle(): Boolean = deciding?.isActive != true && _deleteStep.value == null

    /** The answer to [PhoneDeleteStep.Ask], for the whole group. */
    fun chooseDelete(choice: PhoneChoice) {
        val ask = _deleteStep.value as? PhoneDeleteStep.Ask ?: return
        val request = deleteRequest ?: return
        if (deciding?.isActive == true || ask.targets != request.targets) return
        _deleteStep.value = null
        decide(request, choice, ask.question.shownOnNas)
    }

    /** Goes on without "Media beheren" from [PhoneDeleteStep.ManageMedia]. */
    fun deleteWithoutManageMedia() {
        val step = _deleteStep.value as? PhoneDeleteStep.ManageMedia ?: return
        val request = deleteRequest ?: return
        if (deciding?.isActive == true) return
        _deleteStep.value = null
        deciding = viewModelScope.launch {
            try {
                declineManageMedia()
                currentCoroutineContext().ensureActive()
                if (deleteRequest === request) schedule(request, step.plan)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (deleteRequest === request) _deleteStep.value = PhoneDeleteStep.Failed
            }
        }
    }

    fun confirmOriginals() {
        val step = _deleteStep.value as? PhoneDeleteStep.ConfirmOriginals ?: return
        val request = deleteRequest ?: return
        if (deciding?.isActive == true) return
        _deleteStep.value = null
        deciding = viewModelScope.launch {
            try {
                val approved = ArrayList<DeletePlan>(step.plan.plans.size)
                for (plan in step.plan.plans) {
                    val checked = approveOriginal(plan)
                    currentCoroutineContext().ensureActive()
                    if (deleteRequest !== request) return@launch
                    if (checked == null) {
                        _deleteStep.value = PhoneDeleteStep.Failed
                        return@launch
                    }
                    approved += checked
                }
                val plan = step.plan.copy(plans = approved)
                val ask = askManageMedia()
                currentCoroutineContext().ensureActive()
                if (deleteRequest !== request) return@launch
                if (ask) _deleteStep.value = PhoneDeleteStep.ManageMedia(plan) else schedule(request, plan)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (deleteRequest === request) _deleteStep.value = PhoneDeleteStep.Failed
            }
        }
    }

    fun dismissDeleteStep() {
        _deleteStep.value = null
        deleteRequest = null
        deciding?.cancel()
        deciding = null
    }

    private fun decide(request: DeleteRequest, choice: PhoneChoice?, shownOnNas: Set<String> = emptySet()) {
        if (deleteRequest !== request || deciding?.isActive == true || _deleteStep.value != null) return
        deciding = viewModelScope.launch {
            try {
                val decision = decideDelete(request.targets, choice, shownOnNas)
                currentCoroutineContext().ensureActive()
                if (deleteRequest !== request) return@launch
                val step = when (decision) {
                    is BatchDecision.NeedsChoice -> PhoneDeleteStep.Ask(request.targets, decision)
                    is BatchDecision.Delete -> when {
                        decision.plan.plans.isEmpty() -> PhoneDeleteStep.NothingToDelete(decision.plan.summary)
                        hasOriginals(decision.plan) -> PhoneDeleteStep.ConfirmOriginals(decision.plan)
                        askManageMedia() -> PhoneDeleteStep.ManageMedia(decision.plan)
                        else -> {
                            schedule(request, decision.plan)
                            return@launch
                        }
                    }
                }
                currentCoroutineContext().ensureActive()
                if (deleteRequest === request) _deleteStep.value = step
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (deleteRequest === request) _deleteStep.value = PhoneDeleteStep.Failed
            }
        }
    }

    private suspend fun schedule(request: DeleteRequest, plan: BatchPlan) {
        if (deleteRequest !== request) return
        val result = if (request.guard != null) request.guard.invoke(plan) else scheduleDelete(plan)
        currentCoroutineContext().ensureActive()
        if (deleteRequest !== request) return
        if (result == true) {
            _deleteStep.value = null
            deleteRequest = null
            if (request.ofSelection) clearSelection()
        } else {
            _deleteStep.value = if (result == null) PhoneDeleteStep.Changed else PhoneDeleteStep.Busy
        }
    }

    private fun group(files: List<ScannedFile>, backups: Map<String, PhoneBackup>, locked: Set<String>): List<MonthGroup> =
        files.sortedByDescending { it.capturedAt }
            .groupBy { YearMonth.from(Instant.ofEpochMilli(it.capturedAt).atZone(zone)) }
            .map { (month, inMonth) ->
                MonthGroup(month, inMonth.map { PhoneItem(
                        it.key, it.uri, it.name, MediaTypes.kindOf(it.name) ?: MediaKind.IMAGE, backups[it.key]?.status,
                        folder = it.relativePath.substringBeforeLast('/', ""), capturedAtMillis = it.capturedAt,
                        locked = it.key in locked,
                        inOtherFolder = backups[it.key]?.inOtherFolder == true,
                    ) })
            }

    private sealed interface Scan {
        data class Files(val files: List<ScannedFile>) : Scan
        data object NoPermission : Scan
    }

    /** The last scan (null until the first one ends) with how many tapped scans have ended. */
    private data class Scanned(val scan: Scan?, val refreshCount: Int)

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val CHANGE_DEBOUNCE_MS = 500L
    }
}
