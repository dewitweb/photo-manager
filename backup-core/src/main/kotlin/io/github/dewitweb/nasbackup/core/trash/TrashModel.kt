// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.trash

import java.time.Instant

enum class TrashState { MOVING, TRASHED, RESTORING, REMOVING, NOT_MOVED }

/**
 * What the app recorded of one file that it moved to its trash itself. [root] and [originalPath] tell where it was;
 * [sha256] stays null until the app read the file in full.
 */
data class TrashRecord(
    val id: String,
    val root: String,
    val originalPath: String,
    val name: String,
    val size: Long,
    val modifiedAt: Instant,
    val sha256: String?,
    val state: TrashState,
)

/** What an earlier check saw of a file. [sha256] only when that check read this file in full, never from a backup record. */
data class FileFacts(val size: Long, val modifiedAt: Instant, val sha256: String? = null)

/** [record] is now TRASHED. [folderTime] is the move according to the clock of the NAS, or null when it gave no time. */
data class MovedFile(val record: TrashRecord, val folderTime: Instant?)

/** Proof of [NasTrash.verify] that the whole file was just read and is the recorded one. Good for one remove. */
class VerifiedTrashFile internal constructor(val record: TrashRecord) {
    private var used = false

    @Synchronized
    internal fun use(): Boolean = !used.also { used = true }
}

/**
 * The result of one action. An action gives its failures as a result and not as an exception, so that a caller that
 * repeats work after an exception cannot send a move or a remove again.
 */
sealed interface TrashResult<out T> {
    data class Done<T>(val value: T) : TrashResult<T>

    /** Certainly not done: the file is where it was. */
    data class Kept(val reason: KeptReason, val cause: Exception? = null) : TrashResult<Nothing>

    /**
     * Sent, but it is not proven whether the NAS did it or still will. Never send it again; look again later with
     * [NasTrash.checkMove], [NasTrash.checkRestore] or [NasTrash.checkRemove]. [seen] is what a move looked like right after it.
     */
    data class Unknown(val cause: Exception?, val seen: MoveCheck? = null) : TrashResult<Nothing>
}

enum class KeptReason {
    /** The record is not TRASHED. */
    NOT_IN_TRASH,

    /** There is no record any more, or it is not the one that was verified. */
    RECORD_CHANGED,

    /** The record or path does not fit the backup folders that are set now, or is in a reserved folder. */
    INVALID_PATH,

    /** Only photos and videos go to the trash and out of it for good. */
    NOT_MEDIA,

    /** The backup folder is not there: the disk may not be mounted. Nothing may be taken as gone. */
    ROOT_MISSING,

    /** The backup folder is there and the file is not. */
    MISSING,

    /** A folder or a link is at the path of the file. */
    NOT_A_FILE,

    /** A folder in the path is a link or something else. */
    LINK_IN_PATH,

    /** Another size, modification time or content than recorded. */
    CHANGED,

    /** No SHA-256 is recorded yet. */
    NO_HASH,

    /** A folder could not be made. */
    NO_FOLDER,

    /** The NAS did not do it, and the file is still there. */
    REFUSED,

    /** The NAS could not be read, so nothing was sent. */
    UNREADABLE,
}

/** What the old and the new place of a move show. */
enum class MoveCheck {
    /** Only at the new place, or something else is at the old place now. */
    MOVED,

    /** Still at the old place. Without an answer of the NAS the move can still come. */
    NOT_MOVED,

    /** The same content at both places: the NAS may be halfway. */
    BOTH,

    /** Neither place has the recorded file. */
    LOST,

    /** Could not be read, or the record does not fit the settings: look again later. */
    WAIT,
}

enum class RemoveCheck {
    /** The file is gone and its own folder is still there. */
    REMOVED,

    /** Something is still at the path; only a new full check may lead to another remove. */
    STILL_THERE,

    /** The folder of the file is gone too, so this proves nothing: the disk may not be mounted. */
    NOT_FOUND,

    WAIT,
}
