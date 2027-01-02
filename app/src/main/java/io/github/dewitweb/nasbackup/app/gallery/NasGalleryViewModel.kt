// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.dewitweb.nasbackup.app.restore.RestoreQueued
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.media.FolderOrder
import io.github.dewitweb.nasbackup.core.media.NasFolder
import io.github.dewitweb.nasbackup.core.media.NasMedia
import io.github.dewitweb.nasbackup.core.media.NasMonth
import io.github.dewitweb.nasbackup.core.media.NasMonthWalker
import io.github.dewitweb.nasbackup.core.media.NasTimeline
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import java.time.ZoneId

enum class NasError { NOT_CONFIGURED, UNREACHABLE, NEEDS_USER }

/**
 * Restore asked for while the phone may have some of the files: the user chooses. [absent]: not on the phone;
 * [unknown]: not known (restoring them can make a duplicate); [onPhone]: on the phone, always left out.
 */
data class RestoreConfirm(
    val selected: Int,
    val absent: List<String>,
    val unknown: List<String>,
    val onPhone: Int,
    val alreadyQueued: Int,
    val endSelection: Boolean,
)

/**
 * What a restore request did: of [selected] files, [queued] were queued as restore [workId] and the others were left out
 * for the reason counted.
 */
data class RestoreOutcome(
    val selected: Int,
    val queued: Int,
    val onPhone: Int,
    val alreadyQueued: Int,
    val leftOutUnknown: Int,
    val workId: UUID? = null,
)

/** Restore started from the NAS tab: being queued, waiting for [confirm], [outcome] when queued, or [failed] to queue. */
data class NasRestoreRequest(
    val queuing: Boolean = false,
    val confirm: RestoreConfirm? = null,
    val outcome: RestoreOutcome? = null,
    val failed: Boolean = false,
)

data class NasGalleryState(
    val root: String? = null,
    val path: String? = null,
    val loading: Boolean = true,
    val folder: NasFolder? = null,
    val error: NasError? = null,
    /** One timeline of all media under [root], newest month first, like the Phone tab. */
    val continuous: Boolean = false,
    val sections: List<NasMonth> = emptyList(),
    val loadingMore: Boolean = false,
    val endReached: Boolean = false,
    /** NAS paths locked against deleting. */
    val locked: Set<String> = emptySet(),
    /** The folder list is shown Z-A instead of 0-9, a-z. */
    val folderSortDescending: Boolean = false,
    /** Media picked for sharing, by path. */
    val selection: Selection = Selection(),
    val restore: NasRestoreRequest = NasRestoreRequest(),
    /** Phone presence of the NAS files; null when no phone scan succeeded (all unknown). */
    val presence: PhonePresenceIndex? = null,
    /** NAS paths in a restore list that is not finished yet. */
    val restoring: Set<String> = emptySet(),
    /** Results of "Search on phone" by NAS path, for the files as shown; every new phone scan clears them. */
    val searched: Map<String, PhoneSearchResult> = emptyMap(),
    /** The search that runs now, if any. */
    val search: PhoneSearchRun? = null,
    /** A refresh asked for by the user runs; what is shown stays until its first part is there. */
    val refreshing: Boolean = false,
    /** Why the last refresh failed; the list from before it is still shown. */
    val refreshError: NasError? = null,
    /** How many refreshes asked for by the user have ended; the screen scrolls to the top once per new value. */
    val refreshCount: Int = 0,
    /** How many times the list was renewed at a moment the user did not choose, only while its top was shown; the screen stays at the top. */
    val autoRefreshCount: Int = 0,
) {
    fun presenceOf(path: String): PhonePresence = searched[path]?.presence ?: presence?.of(path) ?: PhonePresence.UNKNOWN

    /** Presence of the file at [path] with its reason, for the viewer. */
    fun presenceInfo(path: String): PresenceInfo = when {
        path in restoring -> PresenceInfo(null, PresenceReason.SCAN)
        else -> searched[path]?.let { PresenceInfo(it.presence, it.reason) } ?: PresenceInfo(presenceOf(path), PresenceReason.SCAN)
    }

    val canGoUp: Boolean get() = !continuous && path != null && root != null && path != root

    /** Path shown to the user, relative to the photo folder, e.g. `Camera/2026/12`. */
    val title: String get() = if (continuous || path == null || root == null) "" else relative(path)

    /** All media currently shown, in display order (for the viewer). */
    val media: List<NasMedia> get() = if (continuous) sections.flatMap { it.media } else folder?.media.orEmpty()

    val selectedMedia: List<NasMedia> get() = media.filter { it.path in selection.keys }

    /** Folder of the file at [path], e.g. `Camera / 2026 / 12`. */
    fun folderTitle(path: String): String = relative(RemotePaths.parent(path)).replace("/", " / ")

    /** This state without the media at [paths]; months left empty by it are dropped from the timeline. */
    fun without(paths: Set<String>): NasGalleryState {
        if (paths.isEmpty()) return this
        return copy(
            folder = folder?.let { f -> f.copy(media = f.media.filter { it.path !in paths }) },
            sections = sections.map { s -> s.copy(media = s.media.filter { it.path !in paths }) }
                .filterIndexed { i, s -> s.media.isNotEmpty() || sections[i].media.isEmpty() },
        )
    }

    /** This state with the folders of the folder view in the given order. */
    fun sortedFolders(descending: Boolean): NasGalleryState = copy(
        folderSortDescending = descending,
        folder = folder?.let { f -> f.copy(folders = f.folders.sortedWith(compareBy<RemoteEntry, String>(FolderOrder.comparator(descending)) { it.name })) },
    )

    private fun relative(p: String) = if (root == null) p else p.removePrefix(root).trim('/')
}

private data class RestoreView(
    val request: NasRestoreRequest,
    val presence: PhonePresenceIndex?,
    val restoring: Set<String>,
    val search: SearchView,
)

/** A "Search on phone" for [path] that runs now; [progress] once bytes are compared. */
data class PhoneSearchRun(val path: String, val progress: SearchProgress? = null, internal val id: Long = 0)

/** A search result for the NAS file as it was listed ([size], [modifiedAt]): it is dropped once the file changed. */
private data class Found(val result: PhoneSearchResult, val size: Long, val modifiedAt: java.time.Instant?)

private data class SearchView(val found: Map<String, Found> = emptyMap(), val run: PhoneSearchRun? = null)

/** The request without its "queued" message once that restore ended: its result is shown instead. */
private fun NasRestoreRequest.shown(finished: Set<UUID>): NasRestoreRequest =
    if (outcome?.workId != null && outcome.workId in finished) NasRestoreRequest() else this

/** Browses the photo folder on the NAS, one folder at a time or as one timeline per month. */
class NasGalleryViewModel(
    private val rootDir: suspend () -> String?,
    private val browse: suspend (String) -> NasFolder,
    private val continuous: suspend () -> Boolean = { false },
    private val walk: suspend (NasMonthWalker) -> List<NasMonth> = { emptyList() },
    /** Known capture dates (epoch millis) by NAS path, to order the files inside a month. */
    private val capturedAt: suspend (paths: List<String>) -> Map<String, Long> = { emptyMap() },
    private val zone: ZoneId = ZoneId.systemDefault(),
    locks: Flow<List<String>> = flowOf(emptyList()),
    private val setLocked: suspend (path: String, locked: Boolean) -> Unit = { _, _ -> },
    private val setContinuous: suspend (Boolean) -> Unit = {},
    folderSortDescending: Flow<Boolean> = flowOf(false),
    private val setFolderSortDescending: suspend (Boolean) -> Unit = {},
    /** NAS paths left out at once, e.g. while their deletion can still be undone. */
    hidden: Flow<Set<String>> = flowOf(emptySet()),
    /** NAS paths that were deleted. */
    deleted: Flow<String> = emptyFlow(),
    /**
     * Checks the phone again, leaves out files it has, saves the others as a restore list and queues it; null when this
     * view cannot restore.
     */
    private val startRestore: (suspend (List<String>) -> RestoreQueued)? = null,
    private val onRestoreFailed: (Exception) -> Unit = {},
    presence: Flow<PhonePresenceIndex?> = flowOf(null),
    restoring: Flow<Set<String>> = flowOf(emptySet()),
    /** Ids of the restores that ended. */
    finishedRestores: Flow<Set<UUID>> = flowOf(emptySet()),
    /** All photos/videos in a NAS folder and its subfolders. */
    private val collectFolder: suspend (String) -> List<String> = { emptyList() },
    /** "Search on phone" for one file of unknown presence; null when this view cannot search. */
    private val searchPhone: (suspend (NasMedia, (SearchProgress) -> Unit) -> PhoneSearchResult)? = null,
    /** Changes each time a backup that put files in the photo folder ended. */
    private val backupRuns: StateFlow<Long> = MutableStateFlow(0L),
) : ViewModel() {
    private val _state = MutableStateFlow(NasGalleryState())
    private val selection = MutableStateFlow(Selection())
    private val restore = MutableStateFlow(NasRestoreRequest())
    private val search = MutableStateFlow(SearchView())
    private var searchJob: Job? = null
    private var searchIds = 0L

    /** Counts the phone scans seen; a search result from before the last one is not shown. */
    @Volatile
    private var presenceEpoch = 0L
    private val restoreView = combine(restore, presence, restoring, finishedRestores, search) { r, p, q, done, s ->
        RestoreView(r.shown(done), p, q, s)
    }
    val state: StateFlow<NasGalleryState> = combine(_state, hidden, folderSortDescending, selection, restoreView) { s, h, descending, picked, r ->
        s.without(h).sortedFolders(descending).let { shown ->
            val entries = shown.media.associateBy { it.path }
            shown.copy(
                selection = picked.within(entries.keys),
                restore = r.request,
                presence = r.presence,
                restoring = r.restoring,
                searched = r.search.found.filter { (path, f) ->
                    entries[path]?.entry?.let { it.size == f.size && it.modifiedAt == f.modifiedAt } == true
                }.mapValues { it.value.result },
                search = r.search.run,
            )
        }
    }
        .stateIn(viewModelScope, SharingStarted.Eagerly, NasGalleryState())
    private var loadJob: Job? = null
    private var walker: NasMonthWalker? = null
    private var refreshJob: Job? = null

    /** [backupRuns] when the shown list was read, and at the last refresh that failed. */
    private var shownRuns = backupRuns.value
    private var failedRuns: Long? = null

    /** Deleted since the running refresh began: its list may still have them. */
    private val deletedSinceRefresh = mutableSetOf<String>()

    /** Whether the list is at its top; null while the NAS tab is not shown. */
    private val atTop = MutableStateFlow<Boolean?>(null)
    private val covered = MutableStateFlow(false)

    /** Whether the list was scrolled down when last shown. */
    private val scrolledDown = MutableStateFlow(false)

    init {
        viewModelScope.launch { locks.collect { paths -> _state.update { it.copy(locked = paths.toSet()) } } }
        viewModelScope.launch {
            deleted.collect { path ->
                deletedSinceRefresh += path
                _state.update { it.without(setOf(path)) }
            }
        }
        // A new phone scan (MediaStore changed, app started again, access may have changed) makes search results old.
        viewModelScope.launch {
            presence.collect {
                presenceEpoch++
                search.update { it.copy(found = emptyMap()) }
            }
        }
        reload()
        viewModelScope.launch {
            combine(backupRuns, atTop, inUseFlow(), _state.map { it.loading }.distinctUntilChanged()) { _, _, _, _ -> }
                .collect { refreshAfterBackup() }
        }
    }

    /**
     * Searches the phone for the shown file at [path] whose presence is unknown; see [PhoneSearch]. One search runs at a
     * time: a new one ends the old one. The result is kept for the file as shown until the next phone scan.
     */
    fun searchOnPhone(path: String) {
        val searchPhone = searchPhone ?: return
        val s = state.value
        val media = s.media.firstOrNull { it.path == path } ?: return
        if (path in s.restoring || s.presenceOf(path) != PhonePresence.UNKNOWN) return
        searchJob?.cancel()
        val id = ++searchIds
        val epoch = presenceEpoch
        search.update { it.copy(run = PhoneSearchRun(path, id = id)) }
        searchJob = viewModelScope.launch {
            try {
                val result = searchPhone(media) { p ->
                    search.update { v -> v.run?.takeIf { it.id == id }?.let { v.copy(run = it.copy(progress = p)) } ?: v }
                }
                val shown = if (presenceEpoch == epoch) result else PhoneSearchResult(PhonePresence.UNKNOWN, PresenceReason.PHONE_CHANGED)
                search.update { v ->
                    if (v.run?.id != id) v else SearchView(v.found + (path to Found(shown, media.entry.size, media.entry.modifiedAt)), run = null)
                }
            } finally {
                search.update { v -> if (v.run?.id == id) v.copy(run = null) else v }
            }
        }
    }

    /** Ends the running search, e.g. when the viewer closes or shows another file; nothing of it is shown. */
    fun cancelSearch() {
        searchJob?.cancel()
        searchJob = null
        search.update { it.copy(run = null) }
    }

    /** Whether this view can search the phone for files of unknown presence. */
    val canSearchPhone: Boolean get() = searchPhone != null

    /** Switches between the continuous list and browsing per folder; the choice is remembered. */
    fun showContinuous(continuous: Boolean) {
        if (continuous == _state.value.continuous) return
        viewModelScope.launch {
            setContinuous(continuous)
            reload()
        }
    }

    fun toggleLock(path: String) {
        val locked = path in _state.value.locked
        viewModelScope.launch { setLocked(path, !locked) }
    }

    /** Switches the folder order between 0-9, a-z and z-a; the choice is shared with the Phone tab. */
    fun toggleFolderSort() {
        val descending = !state.value.folderSortDescending
        viewModelScope.launch { setFolderSortDescending(descending) }
    }

    /** Starts select mode with [path] picked. */
    fun startSelection(path: String) {
        selection.update { it.start(path) }
    }

    fun toggleSelected(path: String) {
        selection.update { it.toggle(path) }
    }

    /** Leaves select mode. */
    fun clearSelection() {
        selection.value = Selection()
    }

    /** Restores the shown file at [path] to the phone in the background; see [request]. */
    fun restore(path: String) {
        if (state.value.media.any { it.path == path }) request(listOf(path), endSelection = false)
    }

    /** Restores the selected files that are still shown; the selection is cleared once they are queued. */
    fun restoreSelected() = request(state.value.selectedMedia.map { it.path }, endSelection = true)

    /** Restores all photos/videos in the NAS folder [path] and its subfolders. */
    fun restoreFolder(path: String) {
        if (startRestore == null || restore.value.queuing || restore.value.confirm != null) return
        restore.value = NasRestoreRequest(queuing = true)
        viewModelScope.launch {
            val paths = try {
                collectFolder(path)
            } catch (e: CancellationException) {
                restore.value = NasRestoreRequest()
                throw e
            } catch (e: Exception) {
                onRestoreFailed(e)
                restore.value = NasRestoreRequest(failed = true)
                return@launch
            }
            restore.value = NasRestoreRequest()
            request(paths, endSelection = false)
        }
    }

    /** The user chose in [RestoreConfirm]: restore also the files of unknown presence, or only the absent ones. */
    fun confirmRestore(includeUnknown: Boolean) {
        val c = restore.value.confirm ?: return
        val paths = if (includeUnknown) c.absent + c.unknown else c.absent
        val outcome = RestoreOutcome(c.selected, 0, c.onPhone, c.alreadyQueued, if (includeUnknown) 0 else c.unknown.size)
        restore.value = NasRestoreRequest()
        queueRestore(paths, outcome, c.endSelection)
    }

    fun dismissRestore() {
        restore.update { if (it.queuing) it else NasRestoreRequest() }
    }

    /**
     * Files the phone has are never queued; files in an unfinished restore are not queued again. Absent files are queued
     * at once; when the phone may have some files, the user chooses first ([RestoreConfirm]).
     */
    private fun request(paths: List<String>, endSelection: Boolean) {
        if (startRestore == null) return
        val unique = paths.distinct()
        val r = restore.value
        if (unique.isEmpty() || r.queuing || r.confirm != null) return
        val s = state.value
        val (queued, asked) = unique.partition { it in s.restoring }
        val byPresence = asked.groupBy { s.presenceOf(it) }
        val absent = byPresence[PhonePresence.ABSENT].orEmpty()
        val unknown = byPresence[PhonePresence.UNKNOWN].orEmpty()
        val onPhone = byPresence[PhonePresence.PRESENT].orEmpty().size
        if (unknown.isNotEmpty()) {
            restore.value = NasRestoreRequest(confirm = RestoreConfirm(unique.size, absent, unknown, onPhone, queued.size, endSelection))
        } else {
            queueRestore(absent, RestoreOutcome(unique.size, 0, onPhone, queued.size, 0), endSelection)
        }
    }

    /** Queues [paths]; [outcome] holds the files left out before, the queue adds what it left out. */
    private fun queueRestore(paths: List<String>, outcome: RestoreOutcome, endSelection: Boolean) {
        val start = startRestore ?: return
        if (paths.isEmpty()) {
            if (endSelection) clearSelection()
            restore.value = NasRestoreRequest(outcome = outcome)
            return
        }
        restore.value = NasRestoreRequest(queuing = true)
        viewModelScope.launch {
            val result = try {
                start(paths)
            } catch (e: CancellationException) {
                restore.value = NasRestoreRequest()
                throw e
            } catch (e: Exception) {
                onRestoreFailed(e)
                restore.value = NasRestoreRequest(failed = true)
                return@launch
            }
            if (endSelection) clearSelection()
            restore.value = NasRestoreRequest(
                outcome = outcome.copy(
                    queued = result.queued,
                    onPhone = outcome.onPhone + result.onPhone,
                    alreadyQueued = outcome.alreadyQueued + result.alreadyQueued,
                    workId = result.workId,
                ),
            )
        }
    }

    /** Starts again at the photo folder, e.g. after the settings changed. */
    fun reload() {
        clearSelection()
        cancelRefresh()
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            shownRuns = backupRuns.value
            val root = rootDir()?.takeIf { it.isNotBlank() }?.let(RemotePaths::normalizeBaseDir)
            if (root == null) {
                _state.value = _state.value.emptied().copy(loading = false, error = NasError.NOT_CONFIGURED)
                return@launch
            }
            if (continuous()) {
                walker = NasMonthWalker(root)
                _state.value = _state.value.emptied().copy(root = root, path = root, continuous = true)
                loadNextSections()
            } else {
                walker = null
                _state.value = _state.value.emptied().copy(root = root)
                load(root, root)
            }
        }
    }

    /** A new list; the locks are still known, and the counts go on so the screen sees no refresh in it. */
    private fun NasGalleryState.emptied() = NasGalleryState(locked = locked, refreshCount = refreshCount, autoRefreshCount = autoRefreshCount)

    /** The refresh button: reads the timeline again from its newest month, or the open folder. */
    fun refresh() {
        val s = _state.value
        clearSelection()
        when {
            s.root == null || s.path == null -> reload()
            // Nothing is shown that could stay.
            s.continuous && (s.loading || s.sections.isEmpty()) -> reload()
            !s.continuous && (s.loading || s.folder == null) -> navigate(s.path)
            else -> startRefresh(s.root, s.path, asked = true)
        }
    }

    /** The NAS tab is shown with its list at the top or not; null when it is no longer shown, e.g. in the background. */
    fun onPlace(top: Boolean?) {
        // Shown again later, the NAS may be reachable.
        if (top == null) failedRuns = null else scrolledDown.value = !top
        atTop.value = top
    }

    /** Whether a full-screen viewer covers the NAS tab. */
    fun onCovered(covers: Boolean) {
        covered.value = covers
    }

    /** The user looks at a photo, picks files or answers a question about the shown list: it is not replaced now. */
    private fun inUse() = covered.value || selection.value.active || restore.value.confirm != null

    private fun inUseFlow() = combine(covered, selection, restore) { _, _, _ -> inUse() }.distinctUntilChanged()

    /** Shows the files of a backup that ended after the list was read, once that does not disturb the user. */
    private fun refreshAfterBackup() {
        val s = _state.value
        val runs = backupRuns.value
        if (runs == shownRuns || runs == failedRuns || s.root == null || s.path == null || s.loading) return
        if (refreshJob == null && atTop.value == true && !inUse()) startRefresh(s.root, s.path, asked = false)
    }

    /**
     * Reads the first part of a new list next to the shown one and then replaces that. When it fails the shown list stays
     * and can still load more. Not [asked] for by the user: it tells no error, and is given up when it would disturb them.
     * A timeline that got shorter would move a user who scrolled down, so it is replaced when they are at the top again.
     */
    private fun startRefresh(root: String, path: String, asked: Boolean) {
        cancelRefresh()
        deletedSinceRefresh.clear()
        if (asked) _state.update { it.copy(refreshing = true, refreshError = null) }
        val runs = backupRuns.value
        val newWalker = if (_state.value.continuous) NasMonthWalker(root) else null
        // Lazy, so the job is known before it can end.
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val sections = newWalker?.let { nextSections(it) }.orEmpty()
                val folder = if (newWalker == null) browse(path) else null
                ensureActive()
                var waitedForTop = false
                fun belowTop() = newWalker?.isDone == false && scrolledDown.value
                fun mustWait() = inUse() || belowTop()
                while (asked && mustWait()) {
                    if (belowTop()) {
                        waitedForTop = true
                        // Not busy any more: the button can be used to go to the top and read again.
                        _state.update { it.copy(refreshing = false) }
                    }
                    // Scrolling down while the list is in use must be seen too.
                    combine(inUseFlow(), scrolledDown) { _, _ -> !mustWait() || !waitedForTop && belowTop() }.first { it }
                }
                if (asked || (atTop.value == true && !inUse())) {
                    // A part of the old list that still loads must not be added to the new one.
                    loadJob?.cancel()
                    walker = newWalker
                    shownRuns = runs
                    _state.update {
                        it.copy(
                            folder = folder, sections = sections, endReached = newWalker?.isDone == true, loadingMore = false,
                            error = null, refreshError = null, refreshing = false,
                            refreshCount = it.refreshCount + if (asked) 1 else 0,
                            autoRefreshCount = it.autoRefreshCount + if (asked && !waitedForTop) 0 else 1,
                        ).without(deletedSinceRefresh)
                    }
                }
            } catch (e: Exception) {
                // A read that fails after the cancel throws its own error: another list is shown or loads now.
                ensureActive()
                val error = e.toNasError() ?: throw e
                // While the tab is not shown, coming back to it tries again.
                if (atTop.value != null) failedRuns = runs
                if (asked) _state.update { it.copy(refreshing = false, refreshError = error, refreshCount = it.refreshCount + 1) }
            }
            if (refreshJob !== coroutineContext[Job]) return@launch
            refreshJob = null
            refreshAfterBackup()
        }
        refreshJob = job
        job.start()
    }

    private fun cancelRefresh() {
        refreshJob?.cancel()
        refreshJob = null
        _state.update { it.copy(refreshing = false) }
    }

    fun open(path: String) = navigate(path)

    fun up() {
        val s = _state.value
        if (s.canGoUp) navigate(RemotePaths.parent(s.path!!))
    }

    /** Timeline: loads the next months when the user scrolled near the end. */
    fun loadMore() {
        val s = _state.value
        if (!s.continuous || s.loadingMore || s.loading || s.endReached || s.error != null) return
        loadJob = viewModelScope.launch { loadNextSections() }
    }

    fun retry() {
        val s = _state.value
        when {
            s.root == null || s.path == null -> reload()
            s.continuous && s.sections.isNotEmpty() -> {
                _state.value = s.copy(error = null)
                loadMore()
            }
            s.continuous -> reload()
            else -> navigate(s.path)
        }
    }

    private fun navigate(path: String) {
        if (_state.value.root == null || _state.value.continuous) return
        clearSelection()
        cancelRefresh()
        loadJob?.cancel()
        loadJob = viewModelScope.launch { load(_state.value.root!!, path) }
    }

    private suspend fun load(root: String, path: String) {
        shownRuns = backupRuns.value
        _state.value = _state.value.copy(root = root, path = path, loading = true, error = null, refreshError = null)
        _state.value = try {
            val folder = browse(path)
            currentCoroutineContext().ensureActive()
            _state.value.copy(loading = false, folder = folder)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            _state.value.copy(loading = false, folder = null, error = e.toNasError() ?: throw e)
        }
    }

    private suspend fun loadNextSections() {
        val w = walker ?: return
        _state.value = _state.value.copy(loadingMore = true, error = null)
        _state.value = try {
            val more = nextSections(w)
            currentCoroutineContext().ensureActive()
            _state.value.copy(loading = false, loadingMore = false, refreshError = null, sections = _state.value.sections + more, endReached = w.isDone)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            _state.value.copy(loading = false, loadingMore = false, error = e.toNasError() ?: throw e)
        }
    }

    private suspend fun nextSections(w: NasMonthWalker): List<NasMonth> =
        walk(w).map { month -> NasTimeline.order(month, capturedAt(month.media.map { it.path }), zone) }

    private fun Exception.toNasError(): NasError? = when (this) {
        is NasNotConfiguredException -> NasError.NOT_CONFIGURED
        is AuthenticationFailedException, is UnknownHostKeyException, is HostKeyMismatchException -> NasError.NEEDS_USER
        is IOException -> NasError.UNREACHABLE
        else -> null
    }
}
