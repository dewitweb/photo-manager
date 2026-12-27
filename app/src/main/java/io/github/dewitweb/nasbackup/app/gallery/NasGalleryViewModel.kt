package io.github.dewitweb.nasbackup.app.gallery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.media.NasFolder
import io.github.dewitweb.nasbackup.core.remote.AuthenticationFailedException
import io.github.dewitweb.nasbackup.core.remote.HostKeyMismatchException
import io.github.dewitweb.nasbackup.core.remote.UnknownHostKeyException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException

enum class NasError { NOT_CONFIGURED, UNREACHABLE, NEEDS_USER }

data class NasGalleryState(
    val root: String? = null,
    val path: String? = null,
    val loading: Boolean = true,
    val folder: NasFolder? = null,
    val error: NasError? = null,
) {
    val canGoUp: Boolean get() = path != null && root != null && path != root

    /** Path shown to the user, relative to the photo folder, e.g. `Camera/2026/12`. */
    val title: String get() = if (path == null || root == null) "" else path.removePrefix(root).trim('/')
}

/** Browses the photo folder on the NAS, one folder at a time. */
class NasGalleryViewModel(
    private val rootDir: suspend () -> String?,
    private val browse: suspend (String) -> NasFolder,
) : ViewModel() {
    private val _state = MutableStateFlow(NasGalleryState())
    val state: StateFlow<NasGalleryState> = _state.asStateFlow()
    private var loadJob: Job? = null

    init {
        reload()
    }

    /** Starts again at the photo folder, e.g. after the settings changed. */
    fun reload() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val root = rootDir()?.takeIf { it.isNotBlank() }?.let(RemotePaths::normalizeBaseDir)
            if (root == null) {
                _state.value = NasGalleryState(loading = false, error = NasError.NOT_CONFIGURED)
                return@launch
            }
            load(root, root)
        }
    }

    fun open(path: String) = navigate(path)

    fun up() {
        val s = _state.value
        if (s.canGoUp) navigate(RemotePaths.parent(s.path!!))
    }

    fun retry() {
        val s = _state.value
        if (s.root == null || s.path == null) reload() else navigate(s.path)
    }

    private fun navigate(path: String) {
        val root = _state.value.root ?: return
        loadJob?.cancel()
        loadJob = viewModelScope.launch { load(root, path) }
    }

    private suspend fun load(root: String, path: String) {
        _state.value = _state.value.copy(root = root, path = path, loading = true, error = null)
        _state.value = try {
            _state.value.copy(loading = false, folder = browse(path))
        } catch (_: NasNotConfiguredException) {
            _state.value.copy(loading = false, folder = null, error = NasError.NOT_CONFIGURED)
        } catch (e: IOException) {
            val error = if (e is AuthenticationFailedException || e is UnknownHostKeyException || e is HostKeyMismatchException) {
                NasError.NEEDS_USER
            } else {
                NasError.UNREACHABLE
            }
            _state.value.copy(loading = false, folder = null, error = error)
        }
    }
}
