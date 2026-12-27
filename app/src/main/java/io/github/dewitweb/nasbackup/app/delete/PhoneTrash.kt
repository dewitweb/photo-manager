package io.github.dewitweb.nasbackup.app.delete

import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.core.net.toUri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** One Android trash confirmation for the activity to launch; skip it when it is no longer [pending]. */
class TrashRequest(val sender: IntentSender) {
    internal val result = CompletableDeferred<Boolean>()
    val pending: Boolean get() = !result.isCompleted
}

/**
 * Moves phone photos/videos to the Android trash (restorable for 30 days). Android asks the user to confirm unless
 * the app has "Media beheren" access; the activity launches each [requests] item while it is started, calls
 * [launching] and reports back via [onResult]. Without an answer within [timeoutMillis] the delete counts as
 * cancelled, so a lost confirmation never blocks later deletes.
 */
class PhoneTrash(
    private val context: Context,
    private val timeoutMillis: Long = TIMEOUT_MILLIS,
    private val createRequest: (List<String>) -> IntentSender = { uris ->
        MediaStore.createTrashRequest(context.contentResolver, uris.map { it.toUri() }, true).intentSender
    },
) {
    private val mutex = Mutex()
    private val _requests = Channel<TrashRequest>(Channel.UNLIMITED)
    val requests: Flow<TrashRequest> = _requests.receiveAsFlow()
    @Volatile private var launched: TrashRequest? = null

    suspend fun trash(uris: List<String>): Boolean = mutex.withLock {
        val request = TrashRequest(createRequest(uris))
        try {
            _requests.send(request)
            withTimeoutOrNull(timeoutMillis) { request.result.await() } ?: false
        } finally {
            request.result.complete(false)
        }
    }

    fun launching(request: TrashRequest) {
        launched = request
    }

    fun onResult(trashed: Boolean) {
        launched?.result?.complete(trashed)
        launched = null
    }

    /** Whether the app has "Media beheren" access; always true before Android 12, where that access does not exist. */
    fun manageMediaGranted(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || MediaStore.canManageMedia(context)

    @RequiresApi(Build.VERSION_CODES.S)
    fun manageMediaSettings(): Intent =
        Intent(Settings.ACTION_REQUEST_MANAGE_MEDIA, "package:${context.packageName}".toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    companion object {
        const val TIMEOUT_MILLIS = 120_000L
    }
}

/** Decides when to ask for "Media beheren" before a phone delete, and when a remembered decline is stale. */
object ManageMediaPrompt {
    fun shouldAsk(declined: Boolean, granted: Boolean): Boolean = !declined && !granted

    /** A grant clears the remembered decline, so that a later revoke asks again. */
    fun declinedAfter(declined: Boolean, granted: Boolean): Boolean = declined && !granted
}
