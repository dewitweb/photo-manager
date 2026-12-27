// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.source

import android.content.ContentResolver
import androidx.core.net.toUri
import android.provider.MediaStore
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.core.backup.LocalFile
import java.io.FileNotFoundException
import java.io.InputStream
import java.time.Instant

/**
 * [LocalFile] read through a content URI. For MediaStore items with [requireOriginal], the unredacted original
 * is opened so GPS location in photos is kept in the backup (needs ACCESS_MEDIA_LOCATION).
 */
class ContentLocalFile(
    private val resolver: ContentResolver,
    private val entity: BackupFileEntity,
    private val requireOriginal: Boolean,
) : LocalFile {
    override val id: String get() = entity.key
    override val name: String get() = entity.name
    override val size: Long get() = entity.size
    override val capturedAt: Instant get() = Instant.ofEpochMilli(entity.capturedAt)
    override val relativePath: String get() = entity.relativePath
    override val category: String?
        get() = if (entity.source == MediaStoreScanner.SOURCE) MediaCategory.of(entity.relativePath) else null

    override fun open(): InputStream {
        val uri = entity.uri.toUri()
        val target = if (requireOriginal && uri.authority == MediaStore.AUTHORITY) MediaStore.setRequireOriginal(uri) else uri
        return resolver.openInputStream(target) ?: throw FileNotFoundException("Cannot open ${entity.uri}")
    }
}
