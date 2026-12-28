// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

/**
 * This installation and this process. [installId] is kept in the app's no-backup folder [dir], so no Android backup,
 * database backup or settings backup carries it to another phone: queued NAS deletes of another installation are never
 * seen. [processId] is new in every process, so a claim left by a process that died is told apart from a live one.
 * A damaged id is never replaced: a new one would silently leave this installation's queued deletes behind.
 */
class InstallIdentity(
    private val dir: File,
    /** Forces the folder entries of [dir] to disk; replaced in tests. */
    private val syncDir: (File) -> Unit = ::forceDirectory,
) {
    val processId: String = UUID.randomUUID().toString()

    /** Reads or creates the id; blocking, call it off the main thread. Throws [IOException] when it cannot be trusted. */
    val installId: String by lazy { readOrCreate() }

    /** The owner of the claims of one worker run. */
    fun owner(runId: String): String = "$processId:$runId"

    /** Matches (SQL LIKE) every owner of this process. */
    val ownerPattern: String get() = "$processId:%"

    private fun readOrCreate(): String {
        val file = File(dir, FILE)
        if (file.exists()) {
            val text = try {
                file.readText(Charsets.US_ASCII).trim()
            } catch (e: IOException) {
                throw IOException("Cannot read the installation id", e)
            }
            if (!ID.matches(text)) throw IOException("The installation id is damaged")
            // A process may have died between the rename and the sync of an earlier start.
            syncDir(dir)
            return text
        }
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create ${dir.name}")
        val id = UUID.randomUUID().toString()
        val tmp = File(dir, "$FILE.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(id.toByteArray(Charsets.US_ASCII))
            out.fd.sync()
        }
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw IOException("Cannot save the installation id")
        }
        try {
            syncDir(dir)
        } catch (e: IOException) {
            // Not yet durable and not yet used: removed, so a later start makes and syncs a new one.
            file.delete()
            throw IOException("Cannot sync the installation id", e)
        }
        return id
    }

    private companion object {
        const val FILE = "install-id"
        val ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}

/** fsync of the folder itself, so a rename in it survives a power cut. */
private fun forceDirectory(dir: File) {
    try {
        val fd = Os.open(dir.path, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC, 0)
        try {
            Os.fsync(fd)
        } finally {
            Os.close(fd)
        }
    } catch (e: ErrnoException) {
        throw IOException("Cannot sync ${dir.name}", e)
    }
}
