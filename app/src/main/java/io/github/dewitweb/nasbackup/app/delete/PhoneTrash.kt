// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * What MediaStore says about one phone item right now, trashed items included. [modifiedAt] is in millis like the
 * backup rows. Trashing renames the file and changes its row, so only [size] and [modifiedAt] (the file's own time)
 * identify the same content before and after the trash.
 */
data class PhoneItemState(val trashed: Boolean, val size: Long, val modifiedAt: Long) {
    fun sameContent(other: PhoneItemState): Boolean = size == other.size && modifiedAt == other.modifiedAt
}

/**
 * One Android trash confirmation for the activity to launch; [id] ties the dialog result to this request. It is unique,
 * also across process restarts, so a late result can find the queued NAS deletes that wait for it.
 */
class TrashRequest(val id: String, val sender: IntentSender) {
    internal val shown = CompletableDeferred<Unit>()
    internal val result = CompletableDeferred<Boolean>()

    /** Suspends until the dialog of this request answered (or the request was given up before it was shown). */
    suspend fun awaitDone() {
        result.await()
    }
}

/**
 * Moves phone photos/videos to the Android trash (restorable for 30 days). Android asks the user to confirm unless
 * the app has "Media beheren" access. The activity launches each [requests] item while it is started, one dialog at
 * a time: it calls [launching] first and reports the answer via [onResult]. A request not shown within
 * [timeoutMillis] counts as cancelled, so a lost request never blocks later deletes; once shown, the app waits for
 * the user's real answer, or until the activity is closed for good ([abandonShown]). Only one request exists at a
 * time, so a result always belongs to the dialog that produced it.
 */
class PhoneTrash(
    private val context: Context,
    private val timeoutMillis: Long = TIMEOUT_MILLIS,
    private val queryState: (String) -> PhoneItemState? = { uri -> phoneItemState(context.contentResolver, uri) },
    private val createRequest: (List<String>) -> IntentSender = { uris ->
        val resolver = context.contentResolver
        MediaStore.createTrashRequest(resolver, uris.map { TrashUris.forTrash(it, mediaType(resolver, it)).toUri() }, true).intentSender
    },
) {
    private val mutex = Mutex()
    private val lock = Any()
    private val _requests = Channel<TrashRequest>(Channel.UNLIMITED)
    val requests: Flow<TrashRequest> = flow {
        collecting(1)
        try {
            emitAll(_requests.receiveAsFlow())
        } finally {
            collecting(-1)
        }
    }

    private var collectors = 0
    private val _visible = MutableStateFlow(false)

    /**
     * True while at least one activity collects [requests], so while a confirmation can be shown. Counted, because a new
     * activity can start before the old one stops.
     */
    val visible: StateFlow<Boolean> = _visible.asStateFlow()

    private var launched: TrashRequest? = null

    private fun collecting(change: Int) = synchronized(lock) {
        collectors += change
        _visible.value = collectors > 0
    }

    suspend fun trash(uris: List<String>): Boolean = mutex.withLock { ask(UUID.randomUUID().toString(), create(uris)) }

    /**
     * Builds Android's confirmation [id] for [uris] now and returns the step that shows it and waits for the answer. A
     * grouped delete builds it under the operation gate and waits outside it.
     */
    fun request(id: String, uris: List<String>): suspend () -> Boolean {
        val sender = create(uris)
        return { mutex.withLock { ask(id, sender) } }
    }

    private fun create(uris: List<String>): IntentSender = try {
        createRequest(uris)
    } catch (e: Exception) {
        Log.w(TAG, "createTrashRequest failed for ${uris.size} item(s)", e)
        throw e
    }

    private suspend fun ask(id: String, sender: IntentSender): Boolean {
        val request = TrashRequest(id, sender)
        try {
            _requests.send(request)
            val shown = withTimeoutOrNull(timeoutMillis) { request.shown.await() } != null
            if (!shown && synchronized(lock) { giveUpUnlessShown(request) }) return false
            // No limit once shown: the dialog may still be on screen, and its answer must never meet another request.
            return request.result.await()
        } finally {
            synchronized(lock) {
                request.result.complete(false)
                if (launched === request) launched = null
            }
        }
    }

    /**
     * The actual MediaStore state of each uri; a uri that cannot be found or read is missing from the result. A
     * confirmed dialog is no proof: only an item reported [PhoneItemState.trashed] here is in the trash.
     */
    suspend fun state(uris: List<String>): Map<String, PhoneItemState> = withContext(Dispatchers.IO) {
        uris.distinct().mapNotNull { uri ->
            try {
                queryState(uri)?.let { uri to it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Cannot read the trash state of a phone item", e)
                null
            }
        }.toMap()
    }

    /** True when the timed-out request was not shown yet and is now given up. */
    private fun giveUpUnlessShown(request: TrashRequest): Boolean {
        if (request.shown.isCompleted) return false
        request.result.complete(false)
        return true
    }

    /** Returns false when the request was already given up; the activity must not show it then. */
    fun launching(request: TrashRequest): Boolean = synchronized(lock) {
        if (request.result.isCompleted || (launched != null && launched !== request)) return false
        launched = request
        request.shown.complete(Unit)
        true
    }

    /**
     * Gives the answer to the request on screen; false for any other request (a stale dialog, or one of a process that
     * died), which the caller may still give to the NAS delete queue.
     */
    fun onResult(id: String, trashed: Boolean): Boolean = synchronized(lock) {
        val request = launched?.takeIf { it.id == id } ?: return false
        launched = null
        request.result.complete(trashed)
        true
    }

    /**
     * Only an activity that is [finishing] closed for good. One destroyed by the system (memory, "Don't keep
     * activities") is recreated and still gets the dialog result, so its request keeps waiting.
     */
    fun onActivityDestroyed(finishing: Boolean) {
        if (finishing) abandonShown()
    }

    /** The activity closed for good while its dialog was shown: no answer will come, so the delete is cancelled. */
    fun abandonShown() {
        synchronized(lock) {
            launched?.result?.complete(false)
            launched = null
        }
    }

    /** Whether the app has "Media beheren" access; always true before Android 12, where that access does not exist. */
    fun manageMediaGranted(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || MediaStore.canManageMedia(context)

    @RequiresApi(Build.VERSION_CODES.S)
    fun manageMediaSettings(): Intent =
        Intent(Settings.ACTION_REQUEST_MANAGE_MEDIA, "package:${context.packageName}".toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    companion object {
        const val TIMEOUT_MILLIS = 120_000L
        const val TAG = "NasBackupDelete"

        /** Android (target SDK 37) accepts at most this many items in one trash request. */
        const val MAX_URIS_PER_REQUEST = 2_000
    }
}

private fun mediaType(resolver: ContentResolver, uri: String): Int? {
    if (!TrashUris.isFilesItem(uri)) return null
    return resolver.query(uri.toUri(), arrayOf(MediaStore.Files.FileColumns.MEDIA_TYPE), null, null, null)
        ?.use { if (it.moveToFirst() && !it.isNull(0)) it.getInt(0) else null }
}

/** Reads [uri] with trashed items included; null when MediaStore does not know it. */
private fun phoneItemState(resolver: ContentResolver, uri: String): PhoneItemState? {
    val args = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE) }
    val columns = arrayOf(MediaStore.MediaColumns.IS_TRASHED, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED)
    return resolver.query(uri.toUri(), columns, args, null)?.use { cursor ->
        if (!cursor.moveToFirst() || cursor.isNull(1) || cursor.isNull(2)) return@use null
        PhoneItemState(trashed = cursor.getInt(0) == 1, size = cursor.getLong(1), modifiedAt = cursor.getLong(2) * 1000)
    }
}

/**
 * Trash requests only accept Images/Video item URIs; MediaProvider rejects the generic Files URIs
 * (content://media/<volume>/file/<id>) that the scanner stores. The stored URIs and keys stay unchanged.
 */
object TrashUris {
    private val FILES_ITEM = Regex("^content://media/([^/]+)/file/(\\d+)$")

    fun isFilesItem(uri: String): Boolean = FILES_ITEM.matches(uri)

    /** The Images or Video URI of a Files [uri] with this MEDIA_TYPE; other URIs are returned unchanged. */
    fun forTrash(uri: String, mediaType: Int?): String {
        val (volume, id) = FILES_ITEM.matchEntire(uri)?.destructured ?: return uri
        val collection = when (mediaType) {
            MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE -> "images"
            MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO -> "video"
            else -> return uri
        }
        return "content://media/$volume/$collection/media/$id"
    }
}

/** Decides when to ask for "Media beheren" before a phone delete, and when a remembered decline is stale. */
object ManageMediaPrompt {
    fun shouldAsk(declined: Boolean, granted: Boolean): Boolean = !declined && !granted

    /** A grant clears the remembered decline, so that a later revoke asks again. */
    fun declinedAfter(declined: Boolean, granted: Boolean): Boolean = declined && !granted
}
