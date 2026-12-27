package io.github.dewitweb.nasbackup.app.gallery

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.KeyStatus
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.MediaTypes
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId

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
)

data class MonthGroup(val month: YearMonth, val items: List<PhoneItem>)

data class PhoneGalleryState(
    val loading: Boolean = true,
    val months: List<MonthGroup> = emptyList(),
    /** Media access missing or revoked. */
    val noPermission: Boolean = false,
)

/** Local photos/videos newest first, grouped by month, each with its live backup status. */
class PhoneGalleryViewModel(
    private val scan: suspend () -> List<ScannedFile>,
    statuses: Flow<List<KeyStatus>>,
    private val zone: ZoneId = ZoneId.systemDefault(),
    locks: Flow<List<String>> = flowOf(emptyList()),
    private val setLocked: suspend (key: String, locked: Boolean) -> Unit = { _, _ -> },
) : ViewModel() {
    private val files = MutableStateFlow<Scan?>(null)

    val state: StateFlow<PhoneGalleryState> = combine(files, statuses, locks) { scanned, keyStatuses, locked ->
        when (scanned) {
            null -> PhoneGalleryState(loading = true)
            is Scan.NoPermission -> PhoneGalleryState(loading = false, noPermission = true)
            is Scan.Files -> PhoneGalleryState(
                loading = false,
                months = group(scanned.files, keyStatuses.associate { it.key to it.status }, locked.toSet()),
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), PhoneGalleryState())

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            files.value = try {
                Scan.Files(scan())
            } catch (_: SecurityException) {
                Scan.NoPermission
            }
        }
    }

    fun toggleLock(item: PhoneItem) {
        viewModelScope.launch { setLocked(item.key, !item.locked) }
    }

    private fun group(files: List<ScannedFile>, statuses: Map<String, BackupStatus>, locked: Set<String>): List<MonthGroup> =
        files.sortedByDescending { it.capturedAt }
            .groupBy { YearMonth.from(Instant.ofEpochMilli(it.capturedAt).atZone(zone)) }
            .map { (month, inMonth) ->
                MonthGroup(month, inMonth.map { PhoneItem(
                        it.key, it.uri, it.name, MediaTypes.kindOf(it.name) ?: MediaKind.IMAGE, statuses[it.key],
                        folder = it.relativePath.substringBeforeLast('/', ""), capturedAtMillis = it.capturedAt,
                        locked = it.key in locked,
                    ) })
            }

    private sealed interface Scan {
        data class Files(val files: List<ScannedFile>) : Scan
        data object NoPermission : Scan
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
