// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import io.github.dewitweb.nasbackup.core.backup.LocalFile

/** The phone's files as a shared copy needs them. Blocking; called on an I/O thread. */
interface SharePhone {
    fun open(file: BackupFileEntity): LocalFile

    /** Whether [file] would be found if it were on the phone: full access to its kind and its storage is mounted. */
    fun canSee(file: BackupFileEntity): Boolean

    /**
     * Whether files are read as they are. Without access to photo locations Android removes the location from what the app
     * reads, so other content then does not prove that the photo changed.
     */
    fun readsOriginals(): Boolean

    /** Whether the phone shows the app all files of the kind of [name] now; if not, none can be called missing. */
    fun showsAll(name: String): Boolean

    /** The photos and videos that the phone shows now. Slow with many of them. */
    fun list(): List<BackupFileEntity>
}

/** [SharePhone] from MediaStore. It only reads: a photo found here is recorded by the next backup scan, not by sharing. */
class MediaStoreSharePhone(
    private val scan: () -> List<ScannedFile>,
    /** [MediaStoreScanner.readable] with the permissions of now. */
    private val readable: () -> (BackupFileEntity) -> Boolean,
    /** [MediaStoreScanner.scope] with the permissions and storage of now. */
    private val covers: () -> (BackupFileEntity) -> Boolean,
    private val originals: () -> Boolean,
    private val openFile: (BackupFileEntity) -> LocalFile,
) : SharePhone {
    override fun open(file: BackupFileEntity) = openFile(file)

    override fun canSee(file: BackupFileEntity) = covers()(file)

    override fun readsOriginals() = originals()

    override fun showsAll(name: String) = readable()(
        BackupFileEntity(
            key = "", source = MediaStoreScanner.SOURCE, uri = "", name = name, relativePath = name, size = 0, modifiedAt = 0, capturedAt = 0,
        ),
    )

    override fun list(): List<BackupFileEntity> = scan().map {
        BackupFileEntity(it.key, it.source, it.uri, it.name, it.relativePath, it.size, it.modifiedAt, it.capturedAt)
    }
}

/**
 * The files of [phone] by size, listed once and then kept, for one run. A kept list can be old: a file in it is only a place
 * to look, and nothing is known to be missing before [refresh].
 */
internal class SharePhoneList(private val phone: SharePhone) {
    private var bySize: Map<Long, List<BackupFileEntity>>? = null

    /** Whether [sameSize] answers from a list made earlier. */
    val isKept: Boolean get() = bySize != null

    /**
     * The files with [size] bytes; one of them may be a photo that moved and has a new key. Throws when the phone does not
     * show all files of the kind of [name].
     */
    fun sameSize(name: String, size: Long): List<BackupFileEntity> {
        if (!phone.showsAll(name)) throw SecurityException("No access to all photos and videos")
        val files = bySize ?: phone.list().groupBy { it.size }.also { bySize = it }
        return files[size].orEmpty()
    }

    fun refresh() {
        bySize = null
    }
}
