// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import androidx.annotation.StringRes
import io.github.dewitweb.nasbackup.app.R

/**
 * Why a shared copy was not made. Stored by name in [io.github.dewitweb.nasbackup.app.data.SharedCopyEntity.error], so the
 * text follows the app language; a technical detail may follow on the next line.
 */
enum class ShareProblem(@StringRes val text: Int) {
    NOT_SET_UP(R.string.shared_copy_problem_not_set_up),
    RISK_NOT_ACCEPTED(R.string.shared_copy_problem_risk),
    NAS_CHANGED(R.string.shared_copy_problem_nas_changed),
    FOLDER_CHANGED(R.string.shared_copy_problem_folder_changed),
    NOT_BACKED_UP(R.string.shared_copy_problem_not_backed_up),

    /** The shared folder itself is not on the NAS: a typo or a disk that is not mounted. It is never created. */
    FOLDER_MISSING(R.string.shared_copy_problem_folder_missing),

    /** The app's own guard refused the place, e.g. a hidden name or a folder behind a link. */
    REFUSED(R.string.shared_copy_problem_refused),
    NAME_TAKEN(R.string.shared_copy_problem_name_taken),
    SOURCE_MISSING(R.string.shared_copy_problem_source_missing),
    SOURCE_CHANGED(R.string.shared_copy_problem_source_changed),

    /** The backup itself has other content than the app stored, so to choose the file again does not help. */
    BACKUP_CHANGED(R.string.shared_copy_problem_backup_changed),
    SOURCE_UNREADABLE(R.string.shared_copy_problem_source_unreadable),
    NAS_ERROR(R.string.shared_copy_problem_nas_error),
    UNEXPECTED(R.string.shared_copy_problem_unexpected);

    fun stored(detail: String? = null): String = if (detail.isNullOrBlank()) name else "$name\n$detail"

    companion object {
        /** The problem of a stored error; null without an error. */
        fun of(stored: String?): ShareProblem? = stored?.let { text ->
            val name = text.substringBefore('\n')
            entries.firstOrNull { it.name == name } ?: UNEXPECTED
        }
    }
}

/** Why waiting copies do not go on now. */
enum class ShareWait {
    /** A backup, a scan or a delete uses the NAS; the copy starts by itself when that is done. */
    NAS_BUSY,
    OFFLINE,
    NEEDS_WIFI,

    /** Wrong password, an unknown or changed NAS key, or incomplete settings; see [ShareStarter] for when it is tried again. */
    NEEDS_USER,
    UPDATE_PENDING,

    /** Android or the app could not run it now; tried again later. */
    LATER,
}
