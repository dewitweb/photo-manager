// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.gallery.monthTitle
import io.github.dewitweb.nasbackup.core.share.ShareLayout
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale

@get:StringRes
internal val ShareWait.text: Int
    get() = when (this) {
        ShareWait.NAS_BUSY -> R.string.shared_copy_wait_busy
        ShareWait.OFFLINE -> R.string.shared_copy_wait_offline
        ShareWait.NEEDS_WIFI -> R.string.shared_copy_wait_wifi
        ShareWait.NEEDS_USER -> R.string.shared_copy_wait_user
        ShareWait.UPDATE_PENDING -> R.string.shared_copy_wait_update
        ShareWait.LATER -> R.string.shared_copy_wait_later
    }

@get:StringRes
internal val ShareListProblem.text: Int
    get() = when (this) {
        ShareListProblem.NOT_LISTED -> R.string.shared_copy_list_not_listed
        ShareListProblem.BUSY -> R.string.shared_copy_list_busy
        ShareListProblem.UNREACHABLE -> R.string.shared_copy_list_unreachable
        ShareListProblem.NEEDS_USER -> R.string.shared_copy_list_needs_user
        ShareListProblem.SHARED_FOLDER_MISSING -> R.string.shared_copy_list_folder_missing
        ShareListProblem.LIST_FAILED -> R.string.shared_copy_list_failed
        ShareListProblem.TARGET_CHANGED -> R.string.shared_copy_list_target_changed
    }

@get:StringRes
internal val ShareObstacle.text: Int
    get() = when (this) {
        ShareObstacle.NOT_BACKED_UP -> R.string.shared_copy_obstacle_not_backed_up
        ShareObstacle.GONE -> R.string.shared_copy_obstacle_gone
        ShareObstacle.NO_ACCESS -> R.string.shared_copy_obstacle_no_access
        ShareObstacle.NOT_IN_GALLERY -> R.string.shared_copy_obstacle_not_in_gallery
        ShareObstacle.UNREADABLE -> R.string.shared_copy_obstacle_unreadable
        ShareObstacle.CHANGED -> R.string.shared_copy_obstacle_changed
        ShareObstacle.INVALID -> R.string.shared_copy_obstacle_invalid
        ShareObstacle.TARGET_CHANGED -> R.string.shared_copy_obstacle_target_changed
        ShareObstacle.NAS_NOT_PROVEN -> R.string.shared_copy_obstacle_nas_not_proven
        ShareObstacle.BACKUP_CHANGED -> R.string.shared_copy_obstacle_backup_changed
        ShareObstacle.NAS_GONE -> R.string.shared_copy_obstacle_nas_gone
        ShareObstacle.NAS_UNREACHABLE -> R.string.shared_copy_obstacle_nas_unreachable
        ShareObstacle.NAS_LOGIN -> R.string.shared_copy_obstacle_nas_login
    }

/** E.g. "donderdag 31 december 2026" in the phone's language. */
internal fun dayTitle(day: LocalDate, locale: Locale = Locale.getDefault()): String =
    day.format(DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", locale))

/** The day or month of the folder of the group of [date]. */
internal fun ShareProposal.dateTitle(date: LocalDate): String =
    if (layout == ShareLayout.PER_MONTH) monthTitle(YearMonth.from(date)) else dayTitle(date)

/** "3 foto's en video's". */
@Composable
internal fun photoCount(count: Int): String = pluralStringResource(R.plurals.shared_copy_photos, count, count)

@Composable
internal fun blockerText(blocker: ShareBlocker, proposal: ShareProposal): String = when (blocker) {
    ShareBlocker.NoPhotos -> stringResource(R.string.shared_copy_block_none)
    ShareBlocker.Listing -> stringResource(R.string.shared_copy_listing)
    ShareBlocker.FoldersChanged -> stringResource(R.string.shared_copy_block_changed)
    is ShareBlocker.Undated -> pluralStringResource(R.plurals.shared_copy_block_undated, blocker.count, blocker.count)
    ShareBlocker.FoldersUnknown -> stringResource(R.string.shared_copy_block_unknown)
    is ShareBlocker.NoFolder -> stringResource(R.string.shared_copy_block_folder, proposal.dateTitle(blocker.date))
}

/** What the user must know about a folder before copies go there. */
@Composable
internal fun folderText(folder: ShareFolder, links: List<String>): String = when (folder) {
    is ShareFolder.New -> stringResource(R.string.shared_copy_folder_new)
    is ShareFolder.Existing -> stringResource(
        when {
            folder.waiting -> R.string.shared_copy_folder_waiting
            folder.failed -> R.string.shared_copy_folder_failed
            else -> R.string.shared_copy_folder_on_nas
        },
    )
    ShareFolder.Choose -> stringResource(R.string.shared_copy_folder_choose)
    ShareFolder.Linked -> stringResource(R.string.shared_copy_folder_linked, links.joinToString(", "))
    is ShareFolder.Unknown -> stringResource(R.string.shared_copy_folder_unknown)
    is ShareFolder.Month -> stringResource(R.string.shared_copy_folder_month)
}
