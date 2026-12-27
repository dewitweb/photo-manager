package io.github.dewitweb.nasbackup.app.restore

import io.github.dewitweb.nasbackup.core.backup.UploadIndex
import io.github.dewitweb.nasbackup.core.media.MediaTypes
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.restore.RemoteFileNotFoundException
import io.github.dewitweb.nasbackup.core.restore.RestoreEngine
import kotlin.coroutines.cancellation.CancellationException

enum class RestoreOutcome { RESTORED, ALREADY_ON_PHONE }

/**
 * Restores one NAS photo/video into its original phone folder ([PhoneFolders]) unless the phone already has it.
 * The file stays invisible until it is complete and verified; on failure the unfinished item is removed.
 * A restored file is recorded in the backup's content [index], so the next backup recognizes it instead of uploading it again.
 * Blocking; run on an I/O thread.
 */
class PhoneRestorer(
    private val phone: PhoneMediaStore,
    private val baseDir: String,
    /** Content URIs of phone files whose backup is at the given NAS path. */
    private val backedUpUris: suspend (remotePath: String) -> List<String>,
    private val index: UploadIndex,
    private val engine: RestoreEngine = RestoreEngine(),
) {
    suspend fun restore(remote: RemoteFs, path: String, progress: (received: Long, total: Long) -> Unit = { _, _ -> }): RestoreOutcome {
        val entry = remote.stat(path)?.takeUnless { it.isDirectory } ?: throw RemoteFileNotFoundException(path)
        val kind = MediaTypes.kindOf(entry.name) ?: throw IllegalArgumentException("Not a photo or video: $path")
        val folder = PhoneFolders.forNasPath(baseDir, path, kind)
        if (isOnPhone(path, folder, entry.name, entry.size)) return RestoreOutcome.ALREADY_ON_PHONE

        val target = phone.pending(folder, entry.name, kind)
        val result = try {
            engine.restore(remote, path, target, progress = progress)
        } catch (e: CancellationException) {
            // Stopped on purpose: keep the pending data so the next run resumes it.
            throw e
        } catch (e: Exception) {
            runCatching { target.discard() }
            throw e
        }
        // The NAS file has no known capture date here; null keeps the one recorded at backup time.
        index.record(result.sha256, path, entry.size, null)
        return RestoreOutcome.RESTORED
    }

    /** The backed-up original still exists, or the target folder already has a file with this name and size. */
    private suspend fun isOnPhone(path: String, folder: String, name: String, size: Long): Boolean =
        backedUpUris(path).any(phone::exists) || phone.hasFile(folder, name, size)
}
