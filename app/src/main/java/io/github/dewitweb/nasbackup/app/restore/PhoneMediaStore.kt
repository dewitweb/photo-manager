// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.restore

import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.core.media.MediaKind
import io.github.dewitweb.nasbackup.core.restore.RestoreTarget

/** The phone's media library as far as restoring needs it; behind an interface so restoring is testable on the JVM. */
interface PhoneMediaStore {
    /**
     * True when the media item at [uri] is still on the phone with [size] bytes and is not pending or in the trash.
     * Throws when the phone cannot be asked (never reports a failed query as absent).
     */
    fun exists(uri: String, size: Long): Boolean

    /**
     * True when [folder] (RELATIVE_PATH, ending with `/`) already holds a finished file of [size] bytes named [name]
     * or named as MediaStore renames it on a name clash ([MediaStoreNames.isSameOrRenamed]). Throws when the phone cannot be asked.
     */
    fun hasFile(folder: String, name: String, size: Long): Boolean

    /**
     * A pending (not yet visible) item [name] in [folder]; continues the data of an earlier interrupted restore when
     * one is left. [RestoreTarget.commit] makes it visible, [RestoreTarget.discard] removes it.
     */
    fun pending(folder: String, name: String, kind: MediaKind): PendingMedia

    /** The finished item [id] as the backup scan reports it ([io.github.dewitweb.nasbackup.app.source.MediaStoreScanner]), or null. */
    fun scanOne(id: Long): ScannedFile?

    /** DATE_TAKEN (epoch millis) of the item at [uri]; null when it is not set. */
    fun dateTaken(uri: String): Long?

    fun setDateTaken(uri: String, millis: Long)
}

/** A pending item of [PhoneMediaStore]; [id] is its MediaStore id and stays the same after [commit]. */
interface PendingMedia : RestoreTarget {
    val id: Long
    val contentUri: String
}

object MediaStoreNames {
    /** True when [candidate] is [name] or the name MediaStore gives it when [name] is taken, e.g. `X (1).jpg` for `X.jpg`. */
    fun isSameOrRenamed(candidate: String, name: String): Boolean {
        if (candidate == name) return true
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = name.substring(stem.length)
        if (!candidate.startsWith("$stem (") || !candidate.endsWith(")$ext")) return false
        val number = candidate.substring(stem.length + 2, candidate.length - ext.length - 1)
        return number.isNotEmpty() && number.all(Char::isDigit)
    }
}
