// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.source

import android.content.Context
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.MediaStore
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.gallery.PhoneMedia
import io.github.dewitweb.nasbackup.app.gallery.PhoneScan
import java.io.InputStream

/** [PhoneMedia] from MediaStore, for "Search on phone". */
class AndroidPhoneMedia(private val context: Context) : PhoneMedia {
    private val scanner get() = MediaStoreScanner(context.contentResolver)

    /** A volume that goes away while it is read gives a token equal to none, so the search sees a change. */
    override fun epoch(): Any = try {
        MediaStore.getExternalVolumeNames(context).sorted().associateWith { volume ->
            MediaStore.getVersion(context, volume) to MediaStore.getGeneration(context, volume)
        }
    } catch (_: IllegalArgumentException) {
        Any()
    }

    override fun scan(includeVideos: Boolean): PhoneScan {
        val (files, skipped) = scanner.scanCounted(includeVideos)
        return PhoneScan(files, skipped, scanner.pendingCount(includeVideos))
    }

    override fun current(file: ScannedFile): ScannedFile? =
        file.key.removePrefix("${MediaStoreScanner.SOURCE}:").toLongOrNull()?.let(scanner::scanOne)

    override fun openOriginal(file: ScannedFile): InputStream = ContentLocalFile(
        context.contentResolver,
        BackupFileEntity(file.key, file.source, file.uri, file.name, file.relativePath, file.size, file.modifiedAt, file.capturedAt),
        requireOriginal = true,
    ).open()

    companion object {
        /**
         * Every storage volume Android lists is mounted and known to MediaStore. A removed memory card may not be listed at
         * all, so this alone does not prove that all storage is there; see [MediaStoreScanner.onUnseenStorage].
         */
        fun storageMounted(context: Context): Boolean {
            val known = MediaStore.getExternalVolumeNames(context)
            val volumes = context.getSystemService(StorageManager::class.java)?.storageVolumes ?: return false
            return volumes.all { volume ->
                (volume.state == Environment.MEDIA_MOUNTED || volume.state == Environment.MEDIA_MOUNTED_READ_ONLY) &&
                    volume.mediaStoreVolumeName in known
            }
        }
    }
}
