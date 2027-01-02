// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.delete.ChoiceDialog
import io.github.dewitweb.nasbackup.app.delete.DialogChoice
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.backupSources
import io.github.dewitweb.nasbackup.app.source.MediaExclusions
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.media.MediaTypes

enum class BackupAnswer { EVERYTHING, ONLY_NEW, CANCEL }

/**
 * Why a new backup would not copy this phone file now, apart from the exclusions; null when it would. Such a file is never
 * queued again: that drops its NAS path, and no upload would follow.
 */
fun BackupFileEntity.backupBlock(settings: NasSettings, canReadImages: Boolean, canReadVideos: Boolean): MissingBlock? = when {
    source !in settings.backupSources -> MissingBlock.FOLDER_REMOVED
    source != MediaStoreScanner.SOURCE || MediaStoreScanner.readable(canReadImages, canReadVideos, settings.includeVideos)(this) -> null
    !settings.includeVideos && MediaTypes.kindOf(name) != MediaKind.IMAGE -> MissingBlock.VIDEOS_OFF
    else -> MissingBlock.NO_ACCESS
}

/**
 * Asked before a backup the user starts: the phone files [keys] have no NAS copy any more, and no backup copies them again
 * without consent. [blocked]: the exclusions cannot be read, so none of them can be queued and some may be excluded.
 */
data class BackupQuestion(val keys: List<String>, val blocked: Boolean = false) {
    companion object {
        /** Null when there is nothing to ask. [rules] is null while the exclusions cannot be read; [block]: see [backupBlock]. */
        fun of(rows: List<BackupFileEntity>, rules: MediaExclusions?, block: (BackupFileEntity) -> MissingBlock?): BackupQuestion? {
            val keys = rows.filter { it.status == BackupStatus.NAS_GONE && block(it) == null && rules?.excludes(it) != true }.map { it.key }
            return if (keys.isEmpty()) null else BackupQuestion(keys, blocked = rules == null)
        }
    }
}

@Composable
fun BackupQuestionDialog(question: BackupQuestion, onAnswer: (BackupAnswer) -> Unit) {
    val count = question.keys.size
    val text = if (question.blocked) R.plurals.backup_question_text_blocked else R.plurals.backup_question_text
    ChoiceDialog(
        title = pluralStringResource(R.plurals.backup_question_title, count, count),
        message = pluralStringResource(text, count, count),
        choices = listOf(
            DialogChoice(
                pluralStringResource(R.plurals.backup_question_everything, count, count), "backupEverything",
                hint = if (question.blocked) stringResource(R.string.missing_exclusions_unreadable) else null,
            ) { onAnswer(BackupAnswer.EVERYTHING) },
            DialogChoice(pluralStringResource(R.plurals.backup_question_only_new, count, count), "backupOnlyNew") { onAnswer(BackupAnswer.ONLY_NEW) },
        ),
        onDismiss = { onAnswer(BackupAnswer.CANCEL) },
    )
}
