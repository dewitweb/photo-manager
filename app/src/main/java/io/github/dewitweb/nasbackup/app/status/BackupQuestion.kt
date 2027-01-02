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

enum class BackupAnswer { EVERYTHING, ONLY_NEW, CANCEL }

/**
 * Asked before a backup the user starts: the phone files [keys] have no NAS copy any more, and no backup copies them again
 * without consent. [blocked]: the exclusions cannot be read, so none of them can be queued and some may be excluded.
 */
data class BackupQuestion(val keys: List<String>, val blocked: Boolean = false) {
    companion object {
        /** Null when there is nothing to ask. [rules] is null while the exclusions cannot be read. */
        fun of(rows: List<BackupFileEntity>, settings: NasSettings, rules: MediaExclusions?): BackupQuestion? {
            val sources = settings.backupSources
            val keys = rows.filter { it.status == BackupStatus.NAS_GONE && it.source in sources && rules?.excludes(it) != true }.map { it.key }
            return if (keys.isEmpty()) null else BackupQuestion(keys, blocked = rules == null)
        }
    }
}

@Composable
fun BackupQuestionDialog(question: BackupQuestion, onAnswer: (BackupAnswer) -> Unit) {
    ChoiceDialog(
        title = stringResource(R.string.backup_question_title),
        message = pluralStringResource(R.plurals.backup_question_text, question.keys.size, question.keys.size),
        choices = listOf(
            DialogChoice(
                stringResource(R.string.backup_question_everything), "backupEverything",
                hint = if (question.blocked) stringResource(R.string.missing_exclusions_unreadable) else null,
            ) { onAnswer(BackupAnswer.EVERYTHING) },
            DialogChoice(stringResource(R.string.backup_question_only_new), "backupOnlyNew") { onAnswer(BackupAnswer.ONLY_NEW) },
        ),
        onDismiss = { onAnswer(BackupAnswer.CANCEL) },
    )
}
