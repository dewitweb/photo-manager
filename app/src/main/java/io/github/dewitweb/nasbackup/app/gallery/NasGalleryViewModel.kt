package io.github.dewitweb.nasbackup.app.gallery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.media.FolderOrder
import io.github.dewitweb.nasbackup.core.media.NasFolder
import io.github.dewitweb.nasbackup.core.media.NasMedia
import io.github.dewitweb.nasbackup.core.media.NasTreeWalker
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.RemoteEntry
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException

enum class NasError { NOT_CONFIGURED, UNREACHABLE, NEEDS_USER }

data class NasGalleryState(
    val root: String? = null,
    val path: String? = null,
    val loading: Boolean = true,
    val folder: NasFolder? = null,
    val error: NasError? = null,
    /** One continuous list of all media under [root], with a header per folder. */
    val continuous: Boolean = false,
    val sections: List<NasFolder> = emptyList(),
    val loadingMore: Boolean = false,
    val endReached: Boolean = false,
    /** NAS paths locked against deleting. */
    val locked: Set<String> = emptySet(),
    /** The folder list is shown Z-A instead of 0-9, a-z. */
    val folderSortDescending: Boolean = false,
    /** Media picked for sharing, by path. */
    val selection: Selection = Selection(),
) {
    val canGoUp: Boolean get() = !continuous && path != null && root != null && path != root

    /** Path shown to the user, relative to the photo folder, e.g. `Camera/2026/12`. */
    val title: String get() = if (continuous || path == null || root == null) "" else relative(path)

    /** All media currently shown, in display order (for the viewer). */
    val media: List<NasMedia> get() = if (continuous) sections.flatMap { it.media } else folder?.media.orEmpty()

    val selectedMedia: List<NasMedia> get() = media.filter { it.path in selection.keys }

    /** Header of a section in the continuous list, e.g. `Camera / 2026 / 12`. */
    fun sectionTitle(section: NasFolder): String = relative(section.path).replace("/", " / ")

    /** This state without the media at [paths]; folders left empty by it are dropped from the continuous list. */
    fun without(paths: Set<String>): NasGalleryState {
        if (paths.isEmpty()) return this
        fun NasFolder.filtered() = copy(media = media.filter { it.path !in paths })
        return copy(
            folder = folder?.filtered(),
            sections = sections.map { it.filtered() }.filterIndexed { i, s -> s.media.isNotEmpty() || sections[i].media.isEmpty() },
        )
    }

    /** This state with the folders of the folder view in the given order. */
    fun sortedFolders(descending: Boolean): NasGalleryState = copy(
        folderSortDescending = descending,
        folder = folder?.let { f -> f.copy(folders = f.folders.sortedWith(compareBy<RemoteEntry, String>(FolderOrder.comparator(descending)) { it.name })) },
    )

    private fun relative(p: String) = if (root == null) p else p.removePrefix(root).trim('/')
}

/** Browses the photo folder on the NAS, one folder at a time or as one continuous list. */
class NasGalleryViewModel(
    private val rootDir: suspend () -> String?,
    private val browse: suspend (String) -> NasFolder,
    private val continuous: suspend () -> Boolean = { false },
    private val walk: suspend (NasTreeWalker) -> List<NasFolder> = { emptyList() },
    locks: Flow<List<String>> = flowOf(emptyList()),
    private val setLocked: suspend (path: String, locked: Boolean) -> Unit = { _, _ -> },
    private val setContinuous: suspend (Boolean) -> Unit = {},
    folderSortDescending: Flow<Boolean> = flowOf(false),
    private val setFolderSortDescending: suspend (Boolean) -> Unit = {},
    /** NAS paths left out at once, e.g. while their deletion can still be undone. */
    hidden: Flow<Set<String>> = flowOf(emptySet()),
    /** NAS paths that were deleted. */
    deleted: Flow<String> = emptyFlow(),
) : ViewModel() {
    private val _state = MutableStateFlow(NasGalleryState())
    private val selection = MutableStateFlow(Selection())
    val state: StateFlow<NasGalleryState> = combine(_state, hidden, folderSortDescending, selection) { s, h, descending, picked ->
        s.without(h).sortedFolders(descending).let { shown -> shown.copy(selection = picked.within(shown.media.mapTo(HashSet()) { it.path })) }
    }
        .stateIn(viewModelScope, SharingStarted.Eagerly, NasGalleryState())
    private var loadJob: Job? = null
    private var walker: NasTreeWalker? = null

    init {
        viewModelScope.launch { locks.collect { paths -> _state.update { it.copy(locked = paths.toSet()) } } }
        viewModelScope.launch { deleted.collect { path -> _state.update { it.without(setOf(path)) } } }
        reload()
    }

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

    /** Starts again at the photo folder, e.g. after the settings changed. */
    fun reload() {
        clearSelection()
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val root = rootDir()?.takeIf { it.isNotBlank() }?.let(RemotePaths::normalizeBaseDir)
            if (root == null) {
                _state.value = NasGalleryState(loading = false, error = NasError.NOT_CONFIGURED, locked = _state.value.locked)
                return@launch
            }
            if (continuous()) {
                walker = NasTreeWalker(root)
                _state.value = NasGalleryState(root = root, path = root, loading = true, continuous = true, locked = _state.value.locked)
                loadNextSections()
            } else {
                walker = null
                _state.value = NasGalleryState(root = root, locked = _state.value.locked)
                load(root, root)
            }
        }
    }

    fun open(path: String) = navigate(path)

    fun up() {
        val s = _state.value
        if (s.canGoUp) navigate(RemotePaths.parent(s.path!!))
    }

    /** Continuous list: loads the next folders when the user scrolled near the end. */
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
        loadJob?.cancel()
        loadJob = viewModelScope.launch { load(_state.value.root!!, path) }
    }

    private suspend fun load(root: String, path: String) {
        _state.value = _state.value.copy(root = root, path = path, loading = true, error = null)
        _state.value = try {
            _state.value.copy(loading = false, folder = browse(path))
        } catch (e: Exception) {
            _state.value.copy(loading = false, folder = null, error = e.toNasError() ?: throw e)
        }
    }

    private suspend fun loadNextSections() {
        val w = walker ?: return
        _state.value = _state.value.copy(loadingMore = true, error = null)
        _state.value = try {
            val more = walk(w)
            _state.value.copy(loading = false, loadingMore = false, sections = _state.value.sections + more, endReached = w.isDone)
        } catch (e: Exception) {
            _state.value.copy(loading = false, loadingMore = false, error = e.toNasError() ?: throw e)
        }
    }

    private fun Exception.toNasError(): NasError? = when (this) {
        is NasNotConfiguredException -> NasError.NOT_CONFIGURED
        is AuthenticationFailedException, is UnknownHostKeyException, is HostKeyMismatchException -> NasError.NEEDS_USER
        is IOException -> NasError.UNREACHABLE
        else -> null
    }
}
