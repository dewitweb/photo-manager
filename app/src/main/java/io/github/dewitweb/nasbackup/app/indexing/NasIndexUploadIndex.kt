// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.indexing

import io.github.dewitweb.nasbackup.app.delete.deleteScope
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.backup.RemotePaths
import io.github.dewitweb.nasbackup.core.backup.UploadIndex
import io.github.dewitweb.nasbackup.core.remote.RemoteFs

/** Cached paths are only candidates. Every use checks the current binding and rereads the NAS content. */
class NasIndexUploadIndex(
    private val tracked: UploadIndex,
    private val dao: NasIndexDao,
    private val settings: () -> NasSettings,
) : UploadIndex by tracked {
    private fun binding(): NasIndexBinding? = try {
        val current = settings()
        if (current.hostKeyFingerprint.isNullOrBlank()) null else {
            val root = RemotePaths.normalizeBaseDir(current.photoBaseDir)
            NasIndexBinding(current.deleteScope(), root, root, 0)
        }
    } catch (_: IllegalArgumentException) {
        null
    }

    override fun candidates(sha256: String): List<String> {
        val binding = binding() ?: return emptyList()
        return (listOfNotNull(tracked.findPath(sha256)) + dao.candidates(binding.scope, binding.photoRoot, sha256).map { it.path }).distinct()
    }

    override fun verifyCandidate(remote: RemoteFs, path: String, sha256: String, size: Long): Boolean {
        val binding = binding() ?: return false
        val scan = NasIndexScan(remote, binding, current = { it == binding() })
        val found = (scan.hashFile(path) as? NasIndexResult.Done<NasIndexFile>)?.value ?: return false
        return found.node.size == size && found.sha256 == sha256 && binding == binding()
    }
}
