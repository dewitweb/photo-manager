// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import io.github.dewitweb.nasbackup.core.share.ShareFolderPlanner
import io.github.dewitweb.nasbackup.core.share.ShareFolderProposal
import io.github.dewitweb.nasbackup.core.share.ShareLayout
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/** A photo or video, on the phone or only on the NAS, with a proven backup of exactly this content. */
data class SharePhoto(
    /** [io.github.dewitweb.nasbackup.app.data.BackupFileEntity.key] of the phone file, or [nasPath]. */
    val key: String,
    /** Of the phone file; empty for one chosen on the NAS. */
    val uri: String,
    val name: String,
    val size: Long,
    val modifiedAt: Long,
    val sha256: String,
    /** The certain date of the file; null when it has none. */
    val found: ShareDate?,
    /** The phone's own date for a photo without a certain date. It can be wrong, so it counts only when the user confirms it. */
    val suggestion: Instant? = null,
    /** The user asked to share it although it was shared before; see [ShareProposal.shareAgain]. */
    val again: Boolean = false,
    /** The day the user picked or confirmed; it goes before [found]. */
    val picked: ShareDate? = null,
    /** The path of the backup, for a photo chosen on the NAS; null for one chosen on the phone. */
    val nasPath: String? = null,
    /** The month folder a photo from the NAS is in. It can be wrong and has no day, so it only helps the user to pick one. */
    val month: YearMonth? = null,
) {
    /** Null while the user must still tell the day. */
    val date: ShareDate? get() = picked ?: found
}

/** Why a photo cannot be shared (now). */
enum class ShareObstacle {
    /** No proven backup of the file as it is now: back it up first. */
    NOT_BACKED_UP,

    /** Not on the phone any more. */
    GONE,

    /** The app may not see it: access to only some photos, or storage that is not mounted. */
    NO_ACCESS,

    /** Not a photo or video of the gallery, such as a file from a chosen folder. */
    NOT_IN_GALLERY,
    UNREADABLE,

    /** The file changed after it was proposed. */
    CHANGED,

    /** The name or folder cannot be used. */
    INVALID,

    /** The NAS or the shared folder is not the one of the proposal any more. */
    TARGET_CHANGED,

    /** A file on the NAS that the app does not know, or not as it is now, as a backup with one content. */
    NAS_NOT_PROVEN,

    /** The backup on the NAS does not have the size that the app stored for it. */
    BACKUP_CHANGED,

    /** Not on the NAS any more. */
    NAS_GONE,
    NAS_UNREACHABLE,

    /** The app cannot log in to the NAS. */
    NAS_LOGIN,
}

/** A photo that is left out; [name] is null when nothing is known of the file. */
data class ShareLeftOut(val key: String, val name: String?, val obstacle: ShareObstacle)

/** The folder of a [ShareGroup] inside its year folder. */
sealed interface ShareFolder {
    /** The folder with this name will be used; null while that is not decided. */
    val name: String?

    /** Not on the NAS yet; [description] as the user typed it, [name] as the folder will be called. */
    data class New(override val name: String, val description: String) : ShareFolder

    /** [waiting]: earlier approved copies wait for this folder; [failed]: such copies failed. The NAS may not have it yet then. */
    data class Existing(override val name: String, val waiting: Boolean = false, val failed: Boolean = false) : ShareFolder

    /** More than one folder fits; the user picks one of [ShareGroup.options] or describes a new one. */
    data object Choose : ShareFolder {
        override val name: String? get() = null
    }

    /**
     * A folder of this day is a symbolic link ([ShareGroup.links]), which the app does not write to. A new folder next to it
     * is made only when the user asks for one; the user can also pick one of [ShareGroup.options].
     */
    data object Linked : ShareFolder {
        override val name: String? get() = null
    }

    /** The folders on the NAS are not known, so nothing is proposed; see [ShareProposer.listFolders]. */
    data class Unknown(val problem: ShareListProblem) : ShareFolder {
        override val name: String? get() = null
    }

    /** The fixed folder of a month. */
    data class Month(override val name: String) : ShareFolder
}

/** Photos for one folder. [date] is the day of the folder, or the first day of its month. */
data class ShareGroup(
    val date: LocalDate,
    val yearFolder: String,
    val folder: ShareFolder,
    /** The folders on the NAS that fit [date], sorted. */
    val existing: List<String>,
    val photos: List<SharePhoto>,
    /** Folders that fit [date] and that waiting copies will use, but that were not on the NAS yet; sorted. */
    val waiting: List<String> = emptyList(),
    /** Symbolic links that fit [date]; they cannot be used. */
    val links: List<String> = emptyList(),
    /** Like [waiting], for copies that failed. */
    val failed: List<String> = emptyList(),
) {
    /** What the user can pick. */
    val options: List<String> get() = (existing + waiting + failed).sorted()

    /** The folder [name] of [options] with what is known of it. */
    fun existingFolder(name: String) = ShareFolder.Existing(name, waiting = name in waiting, failed = name in failed)
}

/** What the user picked for a folder. */
sealed interface ShareFolderPick {
    data class New(val description: String) : ShareFolderPick

    data class Existing(val name: String) : ShareFolderPick
}

/**
 * What will be shared and where, for the user to check and change. Immutable and pure: each edit returns a new proposal,
 * and an edit that does not fit (any more) returns the same one. Nothing is copied before [ShareProposer.submit].
 */
data class ShareProposal(
    val target: ShareTarget,
    val layout: ShareLayout,
    val zone: ZoneId,
    /** In the order of the selection. */
    val photos: List<SharePhoto>,
    val notShareable: List<ShareLeftOut> = emptyList(),
    /** Their copies wait already, with the folder approved then. */
    val alreadyWaiting: List<SharePhoto> = emptyList(),
    /** Copied before; somebody may have removed the copy since. */
    val alreadyShared: List<SharePhoto> = emptyList(),
    /** What is known of the year folders on the NAS. */
    val years: Map<String, YearFolders> = emptyMap(),
    /** One folder for all photos; see [inOneFolder]. */
    val oneFolder: Boolean = false,
    private val picks: Map<LocalDate, ShareFolderPick> = emptyMap(),
    private val onePick: ShareFolderPick? = null,
) {
    private val planner = ShareFolderPlanner(zone)

    /** Photos whose day the user must still pick or confirm; they are in no group. */
    val undated: List<SharePhoto> = photos.filter { it.date == null }

    /** Earliest first. */
    val groups: List<ShareGroup> = makeGroups()

    /**
     * The years to ask for with [ShareProposer.listFolders], also those that failed before. Not empty is no reason to ask by
     * itself again and again: see there.
     */
    val yearsToList: Set<String> =
        if (layout == ShareLayout.PER_MONTH) emptySet() else groups.map { it.yearFolder }.filterTo(LinkedHashSet()) { years[it] !is YearFolders.Known }

    /** Every photo has a day and a folder, so this can be submitted. */
    val isComplete: Boolean = photos.isNotEmpty() && undated.isEmpty() && groups.all { it.folder.name != null }

    /** Sets [day] for the photos [keys], also when the file or its name has another date. The day found there gives that date back. */
    fun withDay(keys: Set<String>, day: LocalDate): ShareProposal =
        redated(keys) { if (it.found?.day == day) null else ShareDates.picked(day, it.suggestion, zone) }

    /** The user confirms the suggested date of the photos [keys]. */
    fun withSuggestion(keys: Set<String>): ShareProposal = redated(keys) { photo ->
        if (photo.suggestion == null) photo.picked else ShareDates.picked(photo.suggestion.atZone(zone).toLocalDate(), photo.suggestion, zone)
    }

    /** Uses the folder [name] of [ShareGroup.options] for the group of [date]. */
    fun withExistingFolder(date: LocalDate, name: String): ShareProposal =
        if (group(date)?.options.orEmpty().contains(name)) withPick(date, ShareFolderPick.Existing(name)) else this

    /**
     * A new folder with this [description], which may be empty, for the group of [date]; [ShareFolder.New.name] shows the
     * result. When a folder with that name is on the NAS already, that one is used.
     */
    fun withNewFolder(date: LocalDate, description: String): ShareProposal =
        if (group(date) != null) withPick(date, ShareFolderPick.New(description)) else this

    /** One folder for all photos, dated by the first day, or back to a folder per day. Only for [ShareLayout.PER_DAY]. */
    fun inOneFolder(on: Boolean): ShareProposal = if (layout == ShareLayout.PER_DAY) copy(oneFolder = on) else this

    /** Shares the photos [keys] of [alreadyShared] once more, e.g. because the copy was removed. */
    fun shareAgain(keys: Set<String>): ShareProposal {
        val (again, rest) = alreadyShared.partition { it.key in keys }
        return copy(photos = photos + again.map { it.copy(again = true) }, alreadyShared = rest)
    }

    /** Leaves the photos [keys] out. */
    fun without(keys: Set<String>): ShareProposal = copy(photos = photos.filter { it.key !in keys })

    /** With new answers of the NAS; what the user picked stays when it still fits. */
    fun withYears(listed: Map<String, YearFolders>): ShareProposal = copy(years = years + listed)

    /** What to queue; null while this is not complete. The folder and its year come from one date. */
    fun toItems(): List<ShareItem>? {
        if (!isComplete) return null
        val places = groups.flatMap { group -> group.photos.map { it.key to group } }.toMap()
        return photos.map { photo ->
            val group = places.getValue(photo.key)
            ShareItem(photo.key.takeIf { photo.nasPath == null }, photo.sha256, photo.size, photo.name, photo.date!!.at.toEpochMilli(), group.yearFolder, group.folder.name!!)
        }
    }

    private fun group(date: LocalDate) = groups.firstOrNull { layout == ShareLayout.PER_DAY && it.date == date }

    private fun withPick(date: LocalDate, pick: ShareFolderPick) = if (oneFolder) copy(onePick = pick) else copy(picks = picks + (date to pick))

    private fun redated(keys: Set<String>, date: (SharePhoto) -> ShareDate?) = copy(
        photos = photos.map { photo -> if (photo.key in keys) photo.copy(picked = date(photo)) else photo },
    )

    /**
     * Whether the folders shown here for the photos [keys] are still right in [fresh], the same proposal with new answers of
     * the NAS: a new folder has no match that was not shown, and an existing one is still there.
     */
    internal fun stillFits(fresh: ShareProposal, keys: Set<String>): Boolean = groups.zip(fresh.groups).all { (shown, now) ->
        shown.photos.none { it.key in keys } || shown.stillFits(now)
    }

    /** The groups for which [fresh], the same proposal with new answers of the NAS, has another folder or another choice. */
    internal fun changedFolders(fresh: ShareProposal): Set<LocalDate> =
        groups.zip(fresh.groups).filter { (shown, now) -> shown.folder.name != now.folder.name || !shown.stillFits(now) }.mapTo(LinkedHashSet()) { it.second.date }

    private fun ShareGroup.stillFits(now: ShareGroup): Boolean = when (val folder = folder) {
        is ShareFolder.New -> (options + links).containsAll(now.options + now.links)
        is ShareFolder.Existing -> folder.name in now.options
        is ShareFolder.Month -> true
        ShareFolder.Choose, ShareFolder.Linked, is ShareFolder.Unknown -> false
    }

    private fun makeGroups(): List<ShareGroup> {
        val dated = photos.mapNotNull { photo -> photo.date?.let { it.day to photo } }
        if (dated.isEmpty()) return emptyList()
        val first = dated.minOf { it.first }
        val folderDates = dated.groupBy({ (day, _) ->
            when {
                layout == ShareLayout.PER_MONTH -> YearMonth.from(day).atDay(1)
                oneFolder -> first
                else -> day
            }
        }, { it.second })
        return folderDates.toSortedMap().map { (date, members) -> groupOf(date, members) }
    }

    private fun groupOf(date: LocalDate, members: List<SharePhoto>): ShareGroup {
        val year = planner.yearFolder(date)
        if (layout == ShareLayout.PER_MONTH) return ShareGroup(date, year, ShareFolder.Month(planner.monthFolder(date)), emptyList(), members)
        val known = when (val listed = years[year]) {
            is YearFolders.Known -> listed
            is YearFolders.Unknown -> return ShareGroup(date, year, ShareFolder.Unknown(listed.problem), emptyList(), members)
            null -> return ShareGroup(date, year, ShareFolder.Unknown(ShareListProblem.NOT_LISTED), emptyList(), members)
        }
        val existing = matching(date, known.names)
        val links = matching(date, known.links)
        val waiting = matching(date, known.waiting) - existing - links
        val failed = matching(date, known.failed) - existing - links - waiting
        val open = ShareGroup(date, year, ShareFolder.Choose, existing, members, waiting, links, failed)
        return open.copy(folder = folderOf(open, if (oneFolder) onePick else picks[date]))
    }

    private fun matching(date: LocalDate, names: List<String>): List<String> = when (val proposal = planner.propose(date, names)) {
        is ShareFolderProposal.New -> emptyList()
        is ShareFolderProposal.Existing -> listOf(proposal.name)
        is ShareFolderProposal.Choose -> proposal.names
    }

    private fun folderOf(group: ShareGroup, pick: ShareFolderPick?): ShareFolder {
        val options = group.options
        return when {
            pick is ShareFolderPick.New -> newFolder(group, pick.description)
            pick is ShareFolderPick.Existing && pick.name in options -> group.existingFolder(pick.name)
            group.links.isNotEmpty() -> ShareFolder.Linked
            options.isEmpty() -> newFolder(group, "")
            options.size == 1 -> group.existingFolder(options.single())
            else -> ShareFolder.Choose
        }
    }

    private fun newFolder(group: ShareGroup, description: String): ShareFolder {
        val name = planner.folderName(group.date, description)
        // Also in other case: for a network share that is the same folder.
        val same = group.options.firstOrNull { it == name } ?: group.options.firstOrNull { it.equals(name, ignoreCase = true) }
        return when {
            same != null -> group.existingFolder(same)
            group.links.any { it.equals(name, ignoreCase = true) } -> ShareFolder.Linked
            else -> ShareFolder.New(name, description)
        }
    }
}
