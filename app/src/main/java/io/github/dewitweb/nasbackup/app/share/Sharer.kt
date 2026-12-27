// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.share

import android.content.Context
import android.content.Intent
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.dewitweb.nasbackup.app.R
import io.github.dewitweb.nasbackup.app.gallery.PhoneItem
import io.github.dewitweb.nasbackup.core.media.NasMedia
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/** Builds share intents: phone items by their MediaStore URI, NAS files as temporary copies behind the FileProvider. */
class Sharer(private val context: Context, private val downloader: NasShareDownloader) {
    private val authority = "${context.packageName}.share"

    fun phone(items: List<PhoneItem>): Intent = ShareIntents.send(
        items.map { ShareIntents.phoneUri(it.uri, it.kind).toUri() },
        items.map { ShareMime.forName(it.name, it.kind) },
    )

    suspend fun nas(media: List<NasMedia>, onProgress: (ShareProgress) -> Unit): Intent {
        val files = downloader.download(media, onProgress)
        return ShareIntents.send(
            files.map { FileProvider.getUriForFile(context, authority, it) },
            media.map { ShareMime.forName(it.name, it.kind) },
        )
    }
}

/** What the activity must do for a share: open the share sheet with [Ready.chooser], or report a failed download. */
sealed interface ShareEvent {
    data class Ready(val chooser: Intent) : ShareEvent
    data object Failed : ShareEvent
}

/**
 * Starts shares from the gallery and the viewer. It lives in the app [scope], so a NAS download continues when the
 * activity is recreated (rotation, dark mode). [progress] is set while downloading and [cancel] stops it. Each
 * [events] item is delivered once, to the activity that collects it while started.
 */
class ShareController(
    private val phoneIntent: (List<PhoneItem>) -> Intent,
    private val nasIntent: suspend (List<NasMedia>, (ShareProgress) -> Unit) -> Intent,
    private val scope: CoroutineScope,
) {
    constructor(sharer: Sharer, scope: CoroutineScope) : this(sharer::phone, sharer::nas, scope)

    private val _progress = MutableStateFlow<ShareProgress?>(null)
    val progress: StateFlow<ShareProgress?> = _progress.asStateFlow()
    // An event taken by an activity that stopped before handling it is queued again for the next one.
    private val _events: Channel<ShareEvent> = Channel(Channel.UNLIMITED, onUndeliveredElement = { _events.trySend(it) })
    val events: Flow<ShareEvent> = _events.receiveAsFlow()
    private var job: Job? = null

    fun sharePhone(items: List<PhoneItem>) {
        if (items.isNotEmpty()) _events.trySend(ShareEvent.Ready(ShareIntents.chooser(phoneIntent(items))))
    }

    fun shareNas(media: List<NasMedia>) {
        if (media.isEmpty() || job?.isActive == true) return
        _progress.value = ShareProgress(0, media.sumOf { it.entry.size })
        job = scope.launch {
            try {
                val intent = nasIntent(media) { _progress.value = it }
                _events.trySend(ShareEvent.Ready(ShareIntents.chooser(intent)))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _events.trySend(ShareEvent.Failed)
            } finally {
                _progress.value = null
            }
        }
    }

    fun cancel() {
        job?.cancel()
    }
}

/** Download progress of a NAS share; the cancel button and back stop it. */
@Composable
fun ShareProgressDialog(controller: ShareController) {
    val progress by controller.progress.collectAsStateWithLifecycle()
    val p = progress ?: return
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = controller::cancel,
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text(stringResource(R.string.share_downloading)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LinearProgressIndicator(
                    progress = { if (p.totalBytes > 0) (p.doneBytes.toFloat() / p.totalBytes).coerceIn(0f, 1f) else 0f },
                    modifier = Modifier.fillMaxWidth().testTag("shareProgress"),
                )
                Text(
                    stringResource(
                        R.string.share_progress,
                        Formatter.formatShortFileSize(context, p.doneBytes),
                        Formatter.formatShortFileSize(context, p.totalBytes),
                    ),
                )
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = controller::cancel, modifier = Modifier.testTag("shareCancel")) { Text(stringResource(R.string.cancel)) }
        },
    )
}
