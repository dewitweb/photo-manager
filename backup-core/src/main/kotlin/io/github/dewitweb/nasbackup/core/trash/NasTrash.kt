// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.trash

import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.media.MediaTypes
import io.github.dewitweb.nasbackup.core.remote.ChangeFailedException
import io.github.dewitweb.nasbackup.core.remote.ChangeRefusedException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
import io.github.dewitweb.nasbackup.core.remote.RemoveRefusedException
import io.github.dewitweb.nasbackup.core.trash.TrashResult.Done
import io.github.dewitweb.nasbackup.core.trash.TrashResult.Kept
import io.github.dewitweb.nasbackup.core.trash.TrashResult.Unknown
import java.io.IOException
import java.time.Instant
import java.util.UUID

/**
 * The checks and actions for one file in the trash of the app on the NAS. It works only on the exact path that follows
 * from a [TrashRecord]; it never lists the trash, never empties a folder and never overwrites. [roots] are the backup folders that are
 * set now, normalized. The database, the locks and the waiting times are for the caller. Blocking; run on an I/O thread.
 *
 * An exception of a callback that stores a record goes to the caller, and then the request is not sent.
 */
class NasTrash(private val remote: RemoteFs, private val roots: Collection<String>) {
    /**
     * Moves the photo or video [path] to the trash with one request. It never removes it, also not when the move fails.
     * With [expected] only when the file is still the one that was checked before. [beforeMove] must store the record
     * durably; the move is sent right after it. [id] must be new.
     */
    fun move(path: String, id: String, expected: FileFacts? = null, beforeMove: (TrashRecord) -> Unit): TrashResult<MovedFile> {
        val name = path.substringAfterLast('/')
        val place = TrashPaths.rootFor(roots, path)?.let { TrashPaths.place(roots, it, id, path, name) }
            ?: return Kept(KeptReason.INVALID_PATH)
        if (MediaTypes.kindOf(name) == null) return Kept(KeptReason.NOT_MEDIA)
        val file = when (val spot = fileAt(place.root, path)) {
            is Spot.None -> return spot.kept()
            is Spot.File -> spot
        }
        if (expected != null && !file.matches(expected.size, expected.modifiedAt)) return Kept(KeptReason.CHANGED)
        val record = TrashRecord(id, place.root, path, name, file.size, file.modifiedAt, expected?.sha256, TrashState.MOVING)

        makeFolders(place.root, TrashPaths.trashDir(place.root))?.let { return it }
        // Not accepted when it is already there: then it is not ours.
        try {
            remote.makeDir(place.folder)
        } catch (e: Exception) {
            return Kept(KeptReason.NO_FOLDER, e)
        }
        folderAt(place.root, place.folder)?.let { return Kept(KeptReason.NO_FOLDER, it.cause) }
        try {
            beforeMove(record)
        } catch (e: Throwable) {
            removeFolder(record)
            throw e
        }
        return when (val sent = send(record, place.root, path, place.file)) {
            is Done -> Done(MovedFile(record.copy(state = TrashState.TRASHED), folderTime(record)))
            is Kept -> sent.also { removeFolder(record) }
            is Unknown -> sent
        }
    }

    /** What happened to a move that had no clear result. */
    fun checkMove(record: TrashRecord): MoveCheck {
        val place = placeOf(record) ?: return MoveCheck.WAIT
        return compare(record, place.root, record.originalPath, place.file)
    }

    /** The modification time of the folder of [record], which the move changed: the clock of the NAS at that moment. */
    fun folderTime(record: TrashRecord): Instant? {
        val place = placeOf(record) ?: return null
        return timeOfFolder(place.root, place.folder)
    }

    /**
     * Reads the whole file and gives its SHA-256, for a record that has none yet. [onBytes] gets the number of bytes read
     * and may throw to stop, but not an [IOException]: that counts as an error of the NAS.
     */
    fun hash(record: TrashRecord, onBytes: (Long) -> Unit = {}): TrashResult<String> {
        if (record.state != TrashState.TRASHED) return Kept(KeptReason.NOT_IN_TRASH)
        val place = placeOf(record) ?: return Kept(KeptReason.INVALID_PATH)
        unchanged(record, place)?.let { return it }
        val content = try {
            remote.openRead(place.file).use { Sha256.of(it, onBytes) }
        } catch (e: IOException) {
            return Kept(KeptReason.UNREADABLE, e)
        }
        unchanged(record, place)?.let { return it }
        return if (content.bytes == record.size) Done(content.hex) else Kept(KeptReason.CHANGED)
    }

    /** Reads the whole file and compares everything with [record]: the only way to get what [remove] needs. */
    fun verify(record: TrashRecord, onBytes: (Long) -> Unit = {}): TrashResult<VerifiedTrashFile> {
        if (record.state != TrashState.TRASHED) return Kept(KeptReason.NOT_IN_TRASH)
        if (MediaTypes.kindOf(record.name) == null) return Kept(KeptReason.NOT_MEDIA)
        if (record.sha256 == null) return Kept(KeptReason.NO_HASH)
        return when (val read = hash(record, onBytes)) {
            is Done -> if (read.value == record.sha256) Done(VerifiedTrashFile(record)) else Kept(KeptReason.CHANGED)
            is Kept -> read
            is Unknown -> read
        }
    }

    /**
     * Removes the verified file for good with one request. [current] is the record, read again under the lock of the caller;
     * null when it is gone. [beforeRemove] must store REMOVING durably; the remove is sent right after it. After
     * [Done] the caller removes the record first and then calls [removeFolder].
     */
    fun remove(verified: VerifiedTrashFile, current: TrashRecord?, beforeRemove: () -> Unit): TrashResult<Unit> {
        val record = verified.record
        if (current != record || !verified.use()) return Kept(KeptReason.RECORD_CHANGED)
        val place = placeOf(record) ?: return Kept(KeptReason.INVALID_PATH)
        unchanged(record, place)?.let { return it }
        beforeRemove()
        return try {
            remote.removeFile(place.file)
            Done(Unit)
        } catch (e: RemoveRefusedException) {
            Kept(KeptReason.REFUSED, e)
        } catch (e: Exception) {
            Unknown(e)
        }
    }

    /** What happened to a remove that had no clear result. Call it before [removeFolder], which removes the proof. */
    fun checkRemove(record: TrashRecord): RemoveCheck {
        val place = placeOf(record) ?: return RemoveCheck.WAIT
        return when ((fileAt(place.root, place.file) as? Spot.None ?: return RemoveCheck.STILL_THERE).reason) {
            KeptReason.NOT_A_FILE -> RemoveCheck.STILL_THERE
            KeptReason.MISSING -> when (folderAt(place.root, place.folder)?.reason) {
                null -> RemoveCheck.REMOVED
                KeptReason.MISSING -> RemoveCheck.NOT_FOUND
                else -> RemoveCheck.WAIT
            }
            else -> RemoveCheck.WAIT
        }
    }

    /**
     * Removes the folder of [record] when it is empty; the NAS refuses it when anything is in it. True only when the folder is
     * certainly gone, so that a late move has no target.
     */
    fun removeFolder(record: TrashRecord): Boolean {
        val place = placeOf(record) ?: return false
        val none = folderAt(place.root, place.folder)
        if (none != null) return none.reason == KeptReason.MISSING && folderAt(place.root, TrashPaths.trashDir(place.root)) == null
        return try {
            remote.removeEmptyDir(place.folder)
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Moves the file back to its old path, or to a free name next to it, and gives the path. [beforeMove] must store that path
     * and RESTORING durably. It is called again with another name when the name was taken at the last moment.
     * After [Done] the caller removes the record first and then calls [removeFolder].
     */
    fun restore(record: TrashRecord, beforeMove: (target: String) -> Unit): TrashResult<String> {
        if (record.state != TrashState.TRASHED) return Kept(KeptReason.NOT_IN_TRASH)
        val place = placeOf(record) ?: return Kept(KeptReason.INVALID_PATH)
        unchanged(record, place)?.let { return it }
        makeFolders(place.root, RemotePaths.parent(record.originalPath))?.let { return it }
        var attempt = 1
        while (true) {
            val target = try {
                RemotePaths.resolveConflict(record.originalPath) { remote.lstat(it) != null }
            } catch (e: Exception) {
                return Kept(KeptReason.UNREADABLE, e)
            }
            beforeMove(target)
            when (val sent = send(record, place.root, place.file, target)) {
                is Done -> return Done(target)
                is Unknown -> return sent
                is Kept -> if (attempt++ == RESTORE_ATTEMPTS || !isTaken(target)) return sent
            }
        }
    }

    /** What happened to a restore to [target] that had no clear result; MOVED means restored. */
    fun checkRestore(record: TrashRecord, target: String): MoveCheck {
        val place = placeOf(record) ?: return MoveCheck.WAIT
        if (!RemotePaths.isConflictVariant(record.originalPath, target)) return MoveCheck.WAIT
        return compare(record, place.root, place.file, target)
    }

    /**
     * The time on the NAS now, read from a new empty folder in the trash of [root] that is removed again. Null when there is no
     * trash or no time. After a crash only an empty folder stays behind.
     */
    fun readClock(root: String): Instant? {
        val trash = TrashPaths.trashDir(root)
        if (root !in roots || folderAt(root, trash) != null) return null
        val folder = RemotePaths.join(trash, "clock-${UUID.randomUUID()}")
        try {
            remote.makeDir(folder)
        } catch (_: Exception) {
            return null
        }
        val time = timeOfFolder(root, folder)
        try {
            remote.removeEmptyDir(folder)
        } catch (_: Exception) {
        }
        return time
    }

    /** The one place that sends a move. Only a refusal, or an answer followed by a look at both places, gives [Kept]. */
    private fun send(record: TrashRecord, root: String, from: String, to: String): TrashResult<Unit> {
        val failure = try {
            remote.moveFile(from, to)
            null
        } catch (e: ChangeRefusedException) {
            return Kept(KeptReason.REFUSED, e)
        } catch (e: Exception) {
            e
        }
        val seen = compare(record, root, from, to)
        return when {
            seen == MoveCheck.MOVED -> Done(Unit)
            seen == MoveCheck.NOT_MOVED && failure is ChangeFailedException -> Kept(KeptReason.REFUSED, failure)
            else -> Unknown(failure, seen)
        }
    }

    private fun compare(record: TrashRecord, root: String, from: String, to: String): MoveCheck {
        val old = look(record, root, from)
        val new = look(record, root, to)
        return when {
            old == Seen.UNREADABLE || new == Seen.UNREADABLE -> MoveCheck.WAIT
            old == Seen.SAME && new == Seen.SAME -> MoveCheck.BOTH
            old == Seen.SAME && new == Seen.OTHER_TIME || old == Seen.OTHER_TIME && new == Seen.SAME -> try {
                when {
                    contentOf(from) == contentOf(to) -> MoveCheck.BOTH
                    new == Seen.SAME -> MoveCheck.MOVED
                    else -> MoveCheck.NOT_MOVED
                }
            } catch (_: Exception) {
                MoveCheck.WAIT
            }
            new == Seen.SAME -> MoveCheck.MOVED
            old == Seen.SAME -> MoveCheck.NOT_MOVED
            else -> MoveCheck.LOST
        }
    }

    private enum class Seen { NOTHING, SAME, OTHER_TIME, OTHER, UNREADABLE }

    private fun look(record: TrashRecord, root: String, path: String): Seen = when (val spot = fileAt(root, path)) {
        is Spot.File -> when {
            spot.size != record.size -> Seen.OTHER
            spot.modifiedAt != record.modifiedAt -> Seen.OTHER_TIME
            else -> Seen.SAME
        }
        is Spot.None -> when (spot.reason) {
            KeptReason.MISSING -> Seen.NOTHING
            KeptReason.NOT_A_FILE -> Seen.OTHER
            else -> Seen.UNREADABLE
        }
    }

    private fun contentOf(path: String): Sha256.Result = remote.openRead(path).use { Sha256.of(it) }

    private fun isTaken(path: String): Boolean = try {
        remote.lstat(path) != null
    } catch (_: Exception) {
        false
    }

    private fun placeOf(record: TrashRecord): TrashPaths.Place? =
        TrashPaths.place(roots, record.root, record.id, record.originalPath, record.name)

    /** Null when the file in the trash still has the recorded size and time. */
    private fun unchanged(record: TrashRecord, place: TrashPaths.Place): Kept? = when (val spot = fileAt(place.root, place.file)) {
        is Spot.None -> spot.kept()
        is Spot.File -> if (spot.matches(record.size, record.modifiedAt)) null else Kept(KeptReason.CHANGED)
    }

    private sealed interface Spot {
        data class File(val size: Long, val modifiedAt: Instant) : Spot {
            fun matches(size: Long, modifiedAt: Instant) = this.size == size && this.modifiedAt == modifiedAt
        }

        data class None(val reason: KeptReason, val cause: Exception? = null) : Spot {
            fun kept() = Kept(reason, cause)
        }
    }

    private fun fileAt(root: String, path: String): Spot {
        folderAt(root, RemotePaths.parent(path))?.let { return it }
        return try {
            val node = remote.lstat(path) ?: return Spot.None(KeptReason.MISSING)
            val size = node.size
            val time = node.modifiedAt
            when {
                node.type == RemoteNodeType.UNKNOWN -> Spot.None(KeptReason.UNREADABLE)
                node.type != RemoteNodeType.FILE -> Spot.None(KeptReason.NOT_A_FILE)
                size == null || time == null -> Spot.None(KeptReason.UNREADABLE)
                else -> Spot.File(size, time)
            }
        } catch (e: Exception) {
            Spot.None(KeptReason.UNREADABLE, e)
        }
    }

    /**
     * Null when [path] and every folder between it and [root] are real folders. Only [root] itself may be a link, because the
     * user chose it.
     */
    private fun folderAt(root: String, path: String): Spot.None? = try {
        if (remote.stat(root)?.isDirectory != true) {
            Spot.None(KeptReason.ROOT_MISSING)
        } else {
            foldersBelow(root, path).firstNotNullOfOrNull { folder ->
                when (remote.lstat(folder)?.type) {
                    RemoteNodeType.DIRECTORY -> null
                    null -> Spot.None(KeptReason.MISSING)
                    RemoteNodeType.UNKNOWN -> Spot.None(KeptReason.UNREADABLE)
                    else -> Spot.None(KeptReason.LINK_IN_PATH)
                }
            }
        }
    } catch (e: Exception) {
        Spot.None(KeptReason.UNREADABLE, e)
    }

    /** Makes the missing folders from [root] to [path] one by one. Never [root] itself: its disk may not be mounted. */
    private fun makeFolders(root: String, path: String): Kept? {
        folderAt(root, root)?.let { return it.kept() }
        for (folder in foldersBelow(root, path)) {
            val none = folderAt(root, folder) ?: continue
            if (none.reason != KeptReason.MISSING) return none.kept()
            val failure = try {
                remote.makeDir(folder)
                null
            } catch (e: Exception) {
                e
            }
            // Another phone can have made it at the same time.
            if (folderAt(root, folder) != null) return Kept(KeptReason.NO_FOLDER, failure)
        }
        return null
    }

    private fun foldersBelow(root: String, path: String): List<String> =
        path.removePrefix(root).split('/').filter { it.isNotEmpty() }.runningFold(root) { dir, part -> RemotePaths.join(dir, part) }.drop(1)

    private fun timeOfFolder(root: String, folder: String): Instant? = try {
        if (folderAt(root, folder) != null) null else remote.lstat(folder)?.modifiedAt?.takeIf { it > Instant.EPOCH }
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val RESTORE_ATTEMPTS = 3
    }
}
