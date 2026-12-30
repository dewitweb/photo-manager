// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.source.ExcludedPhoto
import io.github.dewitweb.nasbackup.app.source.MediaExclusions
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import io.github.dewitweb.nasbackup.app.source.pathSegments
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.IOException
import kotlinx.coroutines.flow.retryWhen

/**
 * The phone photos and videos the user left out of the backup. They are in the same store as [NasSettings] but apart
 * from them: every change here touches only these keys, so it never rewrites the NAS password, and saving or restoring
 * settings never changes them. They are not part of a settings backup.
 */
class ExclusionStore(private val store: DataStore<Preferences>) {
    /**
     * Fails with an [IOException] when the store cannot be read; that never means "nothing is excluded". A damaged entry
     * does not stop the others ([damaged]): a photo entry with a readable key still keeps that photo out of the backup.
     */
    val exclusions: Flow<MediaExclusions> = store.data
        .map { Triple(it[FOLDERS].orEmpty(), it[APPS].orEmpty(), it[PHOTOS].orEmpty()) }
        .distinctUntilChanged()
        .map { (folders, apps, photos) ->
            MediaExclusions(
                folders.filterTo(LinkedHashSet(), ::isFolder), apps.filterTo(LinkedHashSet(), ::isApp),
                photos.mapNotNullTo(LinkedHashSet(), ::decode), photos.filter { decode(it) == null }.mapNotNullTo(LinkedHashSet(), ::damagedKey),
            )
        }

    /** How many entries are damaged; [removeDamaged] ends them. */
    val damaged: Flow<Int> = store.data.map { p ->
        p[FOLDERS].orEmpty().count { !isFolder(it) } + p[APPS].orEmpty().count { !isApp(it) } + p[PHOTOS].orEmpty().count { decode(it) == null }
    }.distinctUntilChanged()

    /** Removes the damaged entries. The photos they still kept out are backed up again, so ask the user first. */
    suspend fun removeDamaged() {
        store.edit { p ->
            p.change(FOLDERS) { old -> old.filterTo(HashSet(), ::isFolder) }
            p.change(APPS) { old -> old.filterTo(HashSet(), ::isApp) }
            p.change(PHOTOS) { old -> old.filterTo(HashSet()) { decode(it) != null } }
        }
    }

    /** Excludes the phone folder [path] (e.g. `DCIM/Camera`) with its subfolders, or ends that. */
    suspend fun setFolderExcluded(path: String, excluded: Boolean) {
        val folder = pathSegments(path).joinToString("/")
        require(folder.isNotEmpty()) { "No folder" }
        edit(FOLDERS) { old -> old.filterNotTo(HashSet()) { it.equals(folder, ignoreCase = true) }.also { if (excluded) it += folder } }
    }

    /** Excludes all files of the app folder [category] (see [io.github.dewitweb.nasbackup.app.source.MediaCategory]), or ends that. */
    suspend fun setAppExcluded(category: String, excluded: Boolean) {
        require(category.isNotBlank()) { "No app" }
        edit(APPS) { old -> old.filterNotTo(HashSet()) { it.equals(category, ignoreCase = true) }.also { if (excluded) it += category } }
    }

    /**
     * Excludes single photos and videos, as the phone scan found them. Returns the keys that were not excluded before,
     * read in the same step as the write; a key that was already excluded is not in it.
     */
    suspend fun excludePhotos(files: Collection<ScannedFile>): Set<String> {
        val picked = files.filter { it.source == MediaStoreScanner.SOURCE }.map(ExcludedPhoto::of).associateBy { it.key }
        var added: Set<String> = emptySet()
        store.edit { p ->
            added = picked.keys - p[PHOTOS].orEmpty().mapTo(HashSet(), ::keyOf)
            p.change(PHOTOS) { old -> old.filterTo(HashSet()) { keyOf(it) !in picked }.also { it += picked.values.map(::encode) } }
        }
        return added
    }

    /** Ends the exclusion of the single photos and videos with these [keys]; a folder or app rule still applies to them. */
    suspend fun includePhotos(keys: Set<String>) {
        edit(PHOTOS) { old -> old.filterTo(HashSet()) { keyOf(it) !in keys } }
    }

    /**
     * Replaces each excluded photo by the one it is now (old to new), in one step. An exclusion the user removed or
     * changed meanwhile is left alone.
     */
    suspend fun replacePhotos(changes: Map<ExcludedPhoto, ExcludedPhoto>) {
        if (changes.isEmpty()) return
        edit(PHOTOS) { old ->
            val still = changes.filterKeys { encode(it) in old }
            val replaced = still.keys.mapTo(HashSet(), ::encode)
            val newKeys = still.values.mapTo(HashSet()) { it.key }
            old.filterTo(HashSet()) { it !in replaced && keyOf(it) !in newKeys }.also { it += still.values.map(::encode) }
        }
    }

    private suspend fun edit(key: Preferences.Key<Set<String>>, change: (Set<String>) -> Set<String>) {
        store.edit { it.change(key, change) }
    }

    private fun MutablePreferences.change(key: Preferences.Key<Set<String>>, change: (Set<String>) -> Set<String>) {
        val changed = change(this[key].orEmpty())
        if (changed.isEmpty()) remove(key) else this[key] = changed
    }

    private companion object {
        val FOLDERS = stringSetPreferencesKey("exclusion_folders")
        val APPS = stringSetPreferencesKey("exclusion_apps")
        val PHOTOS = stringSetPreferencesKey("exclusion_photos")

        /** The path comes last: it may hold any character. */
        fun encode(photo: ExcludedPhoto): String =
            listOf(photo.key, photo.size, photo.modifiedAt, photo.capturedAt, photo.relativePath).joinToString("\t")

        fun keyOf(line: String): String = line.substringBefore('\t')

        val PHOTO_KEY = Regex("${MediaStoreScanner.SOURCE}:\\d+")

        fun isFolder(line: String): Boolean = pathSegments(line).isNotEmpty()

        fun isApp(line: String): Boolean = line.isNotBlank()

        /** The key of a damaged entry; only one that ends with its separator is known to be whole. */
        fun damagedKey(line: String): String? = keyOf(line).takeIf { '\t' in line && PHOTO_KEY.matches(it) }

        /** Null for a damaged entry. */
        fun decode(line: String): ExcludedPhoto? {
            val parts = line.split('\t', limit = 5)
            val numbers = parts.drop(1).take(3).map { it.toLongOrNull() }
            if (parts.size != 5 || !PHOTO_KEY.matches(parts[0]) || parts[4].isEmpty() || null in numbers) return null
            return ExcludedPhoto(parts[0], parts[4], numbers[0]!!, numbers[1]!!, numbers[2]!!)
        }
    }
}

/**
 * The exclusions for screens: while they cannot be read, every file is shown as if none is excluded and they are read again
 * every [retryMs], so one failed read does not last until a restart. Never use this to decide on an upload.
 */
fun Flow<MediaExclusions>.orNoneWhileUnreadable(retryMs: Long = 30_000, onFailure: (IOException) -> Unit = {}): Flow<MediaExclusions> =
    orNullWhileUnreadable(retryMs, onFailure).map { it ?: MediaExclusions() }.distinctUntilChanged()

/** Like [orNoneWhileUnreadable], with null instead of no exclusions, for a screen that tells unreadable rules apart. */
fun Flow<MediaExclusions>.orNullWhileUnreadable(retryMs: Long = 30_000, onFailure: (IOException) -> Unit = {}): Flow<MediaExclusions?> =
    map<MediaExclusions, MediaExclusions?> { it }.retryWhen { e, _ ->
        if (e !is IOException) return@retryWhen false
        onFailure(e)
        emit(null)
        delay(retryMs)
        true
    }.distinctUntilChanged()
