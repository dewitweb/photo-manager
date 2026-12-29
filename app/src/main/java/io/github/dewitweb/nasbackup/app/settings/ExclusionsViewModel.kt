// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.source.ExcludedPhoto
import io.github.dewitweb.nasbackup.app.source.MediaCategory
import io.github.dewitweb.nasbackup.app.source.MediaExclusions
import io.github.dewitweb.nasbackup.app.source.pathSegments
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.IOException

/** Whether the phone media could be scanned; the rules are shown in every case. */
enum class PhoneScanState { WAITING, READY, NO_PERMISSION }

/** An app (folder category) with its file count on the phone; [count] is null without a scan. */
data class ExclusionAppRow(val name: String, val count: Int?, val excluded: Boolean)

/**
 * A phone folder. [through] is the excluded folder that covers this one; the switch is then fixed and shows it as
 * excluded.
 */
data class ExclusionFolderRow(val path: String, val count: Int?, val excluded: Boolean, val through: String?)

/** A single excluded photo or video, with its name and folder. */
data class ExclusionPhotoRow(val key: String, val name: String, val folder: String)

data class ExclusionsState(
    val scan: PhoneScanState = PhoneScanState.WAITING,
    val unreadable: Boolean = false,
    val damaged: Int = 0,
    val apps: List<ExclusionAppRow> = emptyList(),
    val folders: List<ExclusionFolderRow> = emptyList(),
    val photos: List<ExclusionPhotoRow> = emptyList(),
)

sealed interface ExclusionsNotice {
    /** A change was not saved; the switches show what is still stored. */
    data object ChangeFailed : ExclusionsNotice
}

/**
 * Shows and changes the exclusion rules next to the phone media. The phone scan is the one the Phone tab uses, passed
 * in as [scan]. Grouping runs on [computeDispatcher].
 */
class ExclusionsViewModel(
    private val scan: suspend () -> List<ScannedFile>,
    exclusions: Flow<MediaExclusions>,
    damaged: Flow<Int>,
    private val setFolderExcluded: suspend (path: String, excluded: Boolean) -> Unit,
    private val setAppExcluded: suspend (name: String, excluded: Boolean) -> Unit,
    private val includePhotos: suspend (Set<String>) -> Unit,
    private val removeDamaged: suspend () -> Unit,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    private val scanned = MutableStateFlow<PhoneScan?>(null)
    private val stored: Flow<Stored> = combine<MediaExclusions, Int, Stored>(exclusions, damaged) { rules, broken -> Stored.Readable(rules, broken) }
        .catch { e ->
            if (e !is IOException) throw e
            emit(Stored.Unreadable)
        }
    private val notices = Channel<ExclusionsNotice>(Channel.BUFFERED)

    /** Failed changes; each one is shown once. */
    val changeNotices: Flow<ExclusionsNotice> = notices.receiveAsFlow()

    val state: StateFlow<ExclusionsState> = combine(scanned, stored) { phone, rules -> build(phone, rules) }
        .flowOn(computeDispatcher)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), ExclusionsState())

    /** Scans the phone; the screen calls this each time it is opened. */
    fun refresh() {
        viewModelScope.launch { scanNow() }
    }

    fun setApp(name: String, excluded: Boolean) = change { setAppExcluded(name, excluded) }

    fun setFolder(path: String, excluded: Boolean) = change { setFolderExcluded(path, excluded) }

    fun includePhoto(key: String) = change { includePhotos(setOf(key)) }

    /** Ends every single exclusion shown; folder and app rules still apply. */
    fun includeAllPhotos() {
        val keys = state.value.photos.mapTo(HashSet()) { it.key }
        if (keys.isNotEmpty()) change { includePhotos(keys) }
    }

    /** Ends the damaged exclusions; the photos they still kept out are backed up again at the next run. */
    fun removeDamagedExclusions() = change { removeDamaged() }

    private fun change(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (_: IOException) {
                notices.send(ExclusionsNotice.ChangeFailed)
            }
        }
    }

    private suspend fun scanNow() {
        scanned.value = try {
            PhoneScan.Files(scan())
        } catch (_: SecurityException) {
            PhoneScan.NoPermission
        } catch (_: IOException) {
            // MediaStore did not answer: keep the last scan.
            scanned.value
        }
    }

    private fun build(phone: PhoneScan?, stored: Stored): ExclusionsState = when (stored) {
        Stored.Unreadable -> ExclusionsState(scan = phone.toState(), unreadable = true)
        is Stored.Readable -> {
            val files = (phone as? PhoneScan.Files)?.files
            ExclusionsState(
                scan = phone.toState(),
                damaged = stored.damaged,
                apps = appRows(files, stored.rules),
                folders = folderRows(files, stored.rules),
                photos = stored.rules.photos.map { ExclusionPhotoRow(it.key, it.name, folderOf(it)) }.sortedWith(compareBy({ it.folder.lowercase() }, { it.name.lowercase() })),
            )
        }
    }

    private sealed interface Stored {
        data class Readable(val rules: MediaExclusions, val damaged: Int) : Stored
        data object Unreadable : Stored
    }

    private sealed interface PhoneScan {
        data class Files(val files: List<ScannedFile>) : PhoneScan
        data object NoPermission : PhoneScan
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L

        fun PhoneScan?.toState(): PhoneScanState = when (this) {
            null -> PhoneScanState.WAITING
            is PhoneScan.Files -> PhoneScanState.READY
            PhoneScan.NoPermission -> PhoneScanState.NO_PERMISSION
        }

        fun folderOf(photo: ExcludedPhoto): String = photo.relativePath.substringBeforeLast('/', "")

        fun appRows(files: List<ScannedFile>?, rules: MediaExclusions): List<ExclusionAppRow> {
            val counts = files?.mapNotNull { MediaCategory.of(it.relativePath) }?.groupingBy { it.lowercase() }?.eachCount()
            val names = LinkedHashMap<String, String>()
            files?.forEach { file -> MediaCategory.of(file.relativePath)?.let { names.putIfAbsent(it.lowercase(), it) } }
            rules.apps.forEach { names.putIfAbsent(it.lowercase(), it) }
            return names.map { (lower, name) ->
                ExclusionAppRow(name, counts?.let { it[lower] ?: 0 }, excluded = rules.apps.any { it.equals(name, ignoreCase = true) })
            }.sortedBy { it.name.lowercase() }
        }

        fun folderRows(files: List<ScannedFile>?, rules: MediaExclusions): List<ExclusionFolderRow> {
            val rulePaths = rules.folders.associateBy { pathSegments(it).joinToString("/").lowercase() }
            val counts = files?.let { folderCounts(it) }
            val names = LinkedHashMap<String, String>()
            files?.forEach { file ->
                val folder = file.relativePath.substringBeforeLast('/', "")
                if (folder.isNotEmpty()) names.putIfAbsent(pathSegments(folder).joinToString("/").lowercase(), pathSegments(folder).joinToString("/"))
            }
            rulePaths.forEach { (lower, rule) -> names.putIfAbsent(lower, pathSegments(rule).joinToString("/")) }
            return names.map { (lower, path) ->
                val segments = pathSegments(path)
                val exact = lower in rulePaths
                val through = if (exact) null else rulePaths.entries
                    .filter { (rule, _) -> rule.split('/').size < segments.size && segments.take(rule.split('/').size).joinToString("/").lowercase() == rule }
                    .minByOrNull { (rule, _) -> rule.length }?.key
                ExclusionFolderRow(
                    path = path,
                    count = counts?.let { it[lower] ?: 0 },
                    excluded = exact || through != null,
                    through = through?.let { names[it] },
                )
            }.sortedBy { it.path.lowercase() }
        }

        /**
         * Files per folder, lowercase path as key, counting each file in every folder above it too: a folder rule also
         * skips its subfolders. One pass over the files; each file costs its folder depth.
         */
        fun folderCounts(files: List<ScannedFile>): Map<String, Int> {
            val counts = HashMap<String, Int>()
            files.forEach { file ->
                var key = ""
                pathSegments(file.relativePath).dropLast(1).forEach { segment ->
                    key = if (key.isEmpty()) segment.lowercase() else "$key/${segment.lowercase()}"
                    counts.merge(key, 1, Int::plus)
                }
            }
            return counts
        }
    }
}
