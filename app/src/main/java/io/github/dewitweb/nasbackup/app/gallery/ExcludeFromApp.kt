// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import android.content.res.Resources
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.delete.ChoiceDialog
import io.github.dewitweb.nasbackup.app.delete.DialogChoice
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest

/** Asks before the selected photos and videos leave the app; nothing is deleted. */
@Composable
fun ExcludeFromAppDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    ChoiceDialog(
        title = stringResource(R.string.gallery_exclude_title),
        message = stringResource(R.string.gallery_exclude_message),
        choices = listOf(DialogChoice(stringResource(R.string.gallery_exclude_confirm), "excludeConfirm", onClick = onConfirm)),
        onDismiss = onDismiss,
    )
}

/** Shows each [ExcludeNotice]; the undo of an exclusion calls [undo] with the keys it added. */
suspend fun showExcludeNotices(notices: Flow<ExcludeNotice>, snackbar: SnackbarHostState, resources: Resources, undo: (Set<String>) -> Unit) {
    notices.collectLatest { notice ->
        snackbar.currentSnackbarData?.dismiss()
        when (notice) {
            is ExcludeNotice.Excluded -> {
                val count = notice.keys.size
                val result = snackbar.showSnackbar(
                    resources.getQuantityString(R.plurals.gallery_excluded_snackbar, count, count),
                    actionLabel = resources.getString(R.string.delete_undo),
                    duration = SnackbarDuration.Long,
                )
                if (result == SnackbarResult.ActionPerformed) undo(notice.keys)
            }
            ExcludeNotice.Failed -> snackbar.showSnackbar(resources.getString(R.string.gallery_exclude_failed), duration = SnackbarDuration.Long)
            ExcludeNotice.UndoFailed -> snackbar.showSnackbar(resources.getString(R.string.gallery_exclude_undo_failed), duration = SnackbarDuration.Long)
        }
    }
}
