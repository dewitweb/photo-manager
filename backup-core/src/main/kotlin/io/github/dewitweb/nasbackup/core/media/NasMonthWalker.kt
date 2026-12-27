// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.media

import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import java.io.IOException
import java.time.YearMonth
import java.util.TreeMap

/** The media of one month across all categories, or the media outside any year/month folder when [month] is null. */
data class NasMonth(val month: YearMonth?, val media: List<NasMedia>)

/**
 * Walks the photo folder month by month, newest first, for a timeline like the Phone tab. Each month merges every
 * `<root>/<category>/yyyy/MM` with the legacy `<root>/yyyy/MM`; a folder directly under [root] named as a year is a
 * legacy year, any other folder is a category (categories may be nested). Media outside a year/month folder is returned
 * last as one group with month null. Folders are listed lazily: categories once, then years and months as needed.
 * Not thread-safe; call [next] from one coroutine at a time. Blocking; run on an I/O thread.
 */
class NasMonthWalker(root: String, private val browser: NasBrowser = NasBrowser()) {
    private val containers = ArrayDeque(listOf(root))
    private val yearFolders = TreeMap<Int, MutableList<String>>()
    private val pendingYear = ArrayDeque<String>()
    private val monthFolders = TreeMap<Int, MutableList<String>>()
    private var currentYear = 0
    private var currentMonth: YearMonth? = null
    private val pendingMonth = ArrayDeque<String>()
    private val monthMedia = mutableListOf<NasMedia>()
    private val otherFolders = ArrayDeque<String>()
    private val otherMedia = mutableListOf<NasMedia>()
    private val _skipped = mutableListOf<String>()

    var isDone: Boolean = false
        private set

    /** Folders left out because they could not be read while the connection itself was fine. */
    val skipped: List<String> get() = _skipped

    /**
     * Returns the next whole months that contain media, at least [minMedia] files in total unless the walk ends.
     * When the connection fails, nothing already returned is lost and calling [next] again retries the folder; a folder
     * that cannot be read on a healthy connection (e.g. no permission) is skipped so it cannot block the rest of the walk.
     */
    fun next(remote: RemoteFs, minMedia: Int = 60): List<NasMonth> {
        val found = mutableListOf<NasMonth>()
        var count = 0
        while (!isDone && count < minMedia) {
            val month = try {
                step(remote)
            } catch (e: IOException) {
                if (found.isEmpty()) throw e
                break
            }
            if (month != null && month.media.isNotEmpty()) {
                found += month
                count += month.media.size
            }
        }
        return found
    }

    /** Lists at most one folder; returns a month once all its folders are listed. */
    private fun step(remote: RemoteFs): NasMonth? {
        when {
            containers.isNotEmpty() -> list(remote, containers) { folder ->
                otherMedia += folder.media
                for (dir in folder.folders) {
                    val year = dir.name.takeIf { it.length == 4 && it.all(Char::isDigit) }?.toInt()
                    if (year == null) containers.addLast(dir.path) else yearFolders.getOrPut(year) { mutableListOf() } += dir.path
                }
            }
            currentMonth != null && pendingMonth.isNotEmpty() -> list(remote, pendingMonth) { folder ->
                monthMedia += folder.media
                otherFolders += folder.folders.map { it.path }
            }
            currentMonth != null -> {
                val month = NasMonth(currentMonth, monthMedia.toList())
                currentMonth = null
                monthMedia.clear()
                return month
            }
            pendingYear.isNotEmpty() -> list(remote, pendingYear) { folder ->
                otherMedia += folder.media
                for (dir in folder.folders) {
                    val month = dir.name.takeIf { it.length in 1..2 && it.all(Char::isDigit) }?.toInt()?.takeIf { it in 1..12 }
                    if (month == null) otherFolders += dir.path else monthFolders.getOrPut(month) { mutableListOf() } += dir.path
                }
            }
            monthFolders.isNotEmpty() -> {
                val (month, folders) = monthFolders.pollLastEntry()
                currentMonth = YearMonth.of(currentYear, month)
                pendingMonth += folders
            }
            yearFolders.isNotEmpty() -> {
                val (year, folders) = yearFolders.pollLastEntry()
                currentYear = year
                pendingYear += folders
            }
            otherFolders.isNotEmpty() -> list(remote, otherFolders) { folder ->
                otherMedia += folder.media
                otherFolders += folder.folders.map { it.path }
            }
            else -> {
                isDone = true
                return NasMonth(null, otherMedia.toList())
            }
        }
        return null
    }

    /** Lists the first folder of [queue] and removes it once handled; keeps it when the connection failed. */
    private inline fun list(remote: RemoteFs, queue: ArrayDeque<String>, handle: (NasFolder) -> Unit) {
        val folder = try {
            browser.list(remote, queue.first())
        } catch (e: IOException) {
            if (runCatching { remote.stat("/") }.isFailure) throw e
            _skipped += queue.removeFirst()
            return
        }
        queue.removeFirst()
        handle(folder)
    }
}
