// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.sharedcopy

import android.util.Log
import io.github.dewitweb.nasbackup.app.data.BackupFileDao
import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.OpenFolder
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.data.SharedCopyDao
import io.github.dewitweb.nasbackup.app.data.SharedCopyState
import io.github.dewitweb.nasbackup.app.data.hasOlderCopy
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.app.settings.isInNasRoot
import io.github.dewitweb.nasbackup.app.settings.nasRootOf
import io.github.dewitweb.nasbackup.app.source.MediaStoreScanner
import io.github.dewitweb.nasbackup.core.media.FileNameDates
import io.github.dewitweb.nasbackup.core.share.ShareLayout
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import kotlin.coroutines.cancellation.CancellationException

/** What became of a submitted proposal. */
data class ShareSubmitResult(val queued: Int, val alreadyWaiting: Int, val alreadyShared: Int, val refused: List<ShareLeftOut>)

/** The answer to [ShareProposer.submit]. Only [Done] can have queued something. */
sealed interface ShareSubmission {
    data class Done(val result: ShareSubmitResult) : ShareSubmission

    /** The folders on the NAS changed since the proposal was shown; [proposal] has them, for the user to approve. */
    data class FoldersChanged(val proposal: ShareProposal) : ShareSubmission

    /** The folders could not be looked at again; the user can submit the same proposal again. */
    data class NotListed(val problem: ShareListProblem) : ShareSubmission

    data object Incomplete : ShareSubmission
}

/** What the phone tells about a backup key. */
sealed interface PhoneLookup {
    data class Found(val file: ScannedFile) : PhoneLookup

    data class Missing(val obstacle: ShareObstacle) : PhoneLookup
}

/** Finds a phone file as it is now. */
fun interface SharePhoneFiles {
    /** [known] is the backup record of [key]. Blocking; an exception means that the phone gave no answer. */
    fun find(key: String, known: BackupFileEntity?): PhoneLookup
}

/** [SharePhoneFiles] from MediaStore. A file is called gone only when the app would see it if it were there. */
class MediaStoreSharePhoneFiles(
    private val scanOne: (Long) -> ScannedFile?,
    /** [MediaStoreScanner.scope] with the permissions and storage of now. */
    private val covers: () -> (BackupFileEntity) -> Boolean,
    /** Full access to all photos and videos; for a file without a record. */
    private val seesAll: () -> Boolean,
) : SharePhoneFiles {
    override fun find(key: String, known: BackupFileEntity?): PhoneLookup {
        val id = key.removePrefix("${MediaStoreScanner.SOURCE}:").takeIf { it != key }?.toLongOrNull()
            ?: return PhoneLookup.Missing(ShareObstacle.NOT_IN_GALLERY)
        scanOne(id)?.let { return PhoneLookup.Found(it) }
        val visible = if (known != null) covers()(known) else seesAll()
        return PhoneLookup.Missing(if (visible) ShareObstacle.GONE else ShareObstacle.NO_ACCESS)
    }
}

/**
 * Makes the proposal for the photos the user selected, on the phone or on the NAS, and queues it once the user approved it. It
 * only reads the phone and the NAS; [ShareRunner] copies, and checks the content again.
 */
class ShareProposer(
    private val files: BackupFileDao,
    private val copies: SharedCopyDao,
    private val queue: ShareQueue,
    private val phone: SharePhoneFiles,
    private val dates: EmbeddedDateReader,
    private val folders: ShareFolderLister,
    private val nas: ShareNasFiles,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val clock: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    /**
     * A proposal for the phone files [keys]; null when [settings] have no shared folder that can be used. Can be cancelled
     * between two files. [progress] gets the number of files read, on a background thread; after the last one the NAS is asked.
     */
    suspend fun prepare(keys: List<String>, settings: NasSettings, layout: ShareLayout, progress: (done: Int) -> Unit = {}): ShareProposal? {
        val target = settings.shareTarget() ?: return null
        val proposal = withContext(io) {
            val zone = zone()
            val now = Instant.ofEpochMilli(clock())
            val states = states(target)
            val shareable = ArrayList<SharePhoto>()
            val waiting = ArrayList<SharePhoto>()
            val shared = ArrayList<SharePhoto>()
            val leftOut = ArrayList<ShareLeftOut>()
            keys.distinct().forEachIndexed { done, key ->
                currentCoroutineContext().ensureActive()
                progress(done)
                when (val checked = check(key, settings)) {
                    is Checked.No -> leftOut += checked.why
                    is Checked.Yes -> when (states[checked.photo.sha256]) {
                        SharedCopyState.PENDING -> waiting += checked.photo
                        SharedCopyState.DONE -> addDated(checked, zone, now, shared, leftOut)
                        SharedCopyState.FAILED, SharedCopyState.SOURCE_GONE, null -> addDated(checked, zone, now, shareable, leftOut)
                    }
                }
            }
            progress(keys.distinct().size)
            ShareProposal(target, layout, zone, shareable, leftOut, waiting, shared)
        }
        return listFolders(proposal)
    }

    /**
     * Like [prepare], for the files [paths] on the NAS. Only a file that the backup records prove to be a backup of one content
     * can be shared. The content of another file is not read to find out: that would not prove whose file it is, and it can
     * take very long. The date of the file comes from the file itself, else from its name; its month folder is only a hint.
     */
    suspend fun prepareFromNas(paths: List<String>, settings: NasSettings, layout: ShareLayout, progress: (done: Int) -> Unit = {}): ShareProposal? {
        val target = settings.shareTarget() ?: return null
        val proposal = withContext(io) {
            val zone = zone()
            val now = Instant.ofEpochMilli(clock())
            val states = states(target)
            val shareable = ArrayList<SharePhoto>()
            val waiting = ArrayList<SharePhoto>()
            val shared = ArrayList<SharePhoto>()
            val leftOut = ArrayList<ShareLeftOut>()
            fun no(path: String, obstacle: ShareObstacle) {
                leftOut += ShareLeftOut(path, path.substringAfterLast('/'), obstacle)
            }
            val selected = paths.distinct()
            val backups = LinkedHashMap<String, BackupFileEntity>()
            for (path in selected) {
                currentCoroutineContext().ensureActive()
                val backup = files.byRemotePath(path).provenBackup()?.takeIf { it.isInNasRoot(settings) }
                if (backup == null) no(path, ShareObstacle.NAS_NOT_PROVEN) else backups[path] = backup
            }
            val unknown = leftOut.size
            val found = nas.read(backups.mapValues { settings.nasRootOf(it.value.source) }, zone) { done -> progress(unknown + done) }
            for ((path, backup) in backups) {
                when (val file = found[path] ?: NasLookup.Missing(ShareObstacle.UNREADABLE)) {
                    is NasLookup.Missing -> no(path, file.obstacle)
                    is NasLookup.Found -> if (file.size != backup.size) {
                        no(path, ShareObstacle.BACKUP_CHANGED)
                    } else {
                        val photo = nasPhoto(path, file, backup.sha256!!.lowercase(), zone, now)
                        when (states[photo.sha256]) {
                            SharedCopyState.PENDING -> waiting += photo
                            SharedCopyState.DONE -> shared += photo
                            SharedCopyState.FAILED, SharedCopyState.SOURCE_GONE, null -> shareable += photo
                        }
                    }
                }
            }
            progress(selected.size)
            ShareProposal(target, layout, zone, shareable, leftOut, waiting, shared)
        }
        // After a refused login the NAS is asked again only when the user wants that.
        return if (proposal.notShareable.any { it.obstacle == ShareObstacle.NAS_LOGIN }) proposal else listFolders(proposal)
    }

    private fun nasPhoto(path: String, file: NasLookup.Found, sha256: String, zone: ZoneId, now: Instant): SharePhoto {
        val name = path.substringAfterLast('/')
        val date = ShareDates.certain(name, file.embedded, zone, now)
        val month = if (date != null) null else FileNameDates.parseMonthFolder(path, zone)?.let { YearMonth.from(Instant.ofEpochMilli(it).atZone(zone)) }
        return SharePhoto(path, uri = "", name, file.size, file.modifiedAt, sha256, found = date, nasPath = path, month = month)
    }

    /**
     * Asks the NAS for the folders [proposal] still needs: after an edit that brought a new year, or to try again. Read only;
     * a problem is in the result. Apply [ShareProposal.years] of the result with [ShareProposal.withYears] when the user
     * edited meanwhile.
     *
     * Each call can log in to the NAS. After a problem call it only when the user asks for it, and never automatically after
     * [ShareListProblem.NEEDS_USER]: a NAS can block the address of the phone after a few failed logins.
     */
    suspend fun listFolders(proposal: ShareProposal): ShareProposal =
        if (proposal.yearsToList.isEmpty()) proposal else proposal.withYears(listYears(proposal.target, proposal.yearsToList))

    /** Also with the folders of waiting and failed copies, read first: one that is finished meanwhile is then on the NAS. */
    private suspend fun listYears(target: ShareTarget, years: Set<String>): Map<String, YearFolders> {
        val open = copies.openFolders(target.host, target.sharedDir).groupBy { it.yearFolder }
        fun List<OpenFolder>.names(state: SharedCopyState) = filter { it.state == state }.map { it.folder }
        return folders.list(target, years).mapValues { (year, listed) ->
            val here = open[year].orEmpty()
            if (listed is YearFolders.Known) listed.copy(waiting = here.names(SharedCopyState.PENDING), failed = here.names(SharedCopyState.FAILED)) else listed
        }
    }

    /**
     * Queues the approved [proposal]. Each file is looked at again first, and with a folder per day the folders on the NAS too:
     * when those do not fit any more or cannot be listed, nothing is queued. [beforeStore] is called just before the copies are
     * queued, on a background thread; when it throws, or when this is cancelled before it, nothing is queued.
     */
    suspend fun submit(proposal: ShareProposal, beforeStore: () -> Unit = {}): ShareSubmission {
        val items = proposal.toItems() ?: return ShareSubmission.Incomplete
        return withContext(io) {
            val states = states(proposal.target)
            var waiting = 0
            var shared = 0
            val refused = ArrayList<ShareLeftOut>()
            val accepted = LinkedHashMap<Triple<String, String, String>, MutableList<Pair<SharePhoto, ShareItem>>>()
            proposal.photos.zip(items).forEach { (photo, item) ->
                currentCoroutineContext().ensureActive()
                val state = states[photo.sha256]
                val obstacle = obstacle(photo)
                when {
                    state == SharedCopyState.PENDING -> waiting++
                    state == SharedCopyState.DONE && !photo.again -> shared++
                    obstacle != null -> refused += ShareLeftOut(photo.key, photo.name, obstacle)
                    // The same content once per folder.
                    else -> accepted.getOrPut(Triple(item.sha256, item.yearFolder, item.folder)) { ArrayList() } += photo to item
                }
            }
            if (accepted.isNotEmpty() && proposal.layout == ShareLayout.PER_DAY) {
                val listed = listYears(proposal.target, accepted.keys.mapTo(LinkedHashSet()) { it.second })
                listed.values.firstNotNullOfOrNull { it as? YearFolders.Unknown }?.let { return@withContext ShareSubmission.NotListed(it.problem) }
                val fresh = proposal.withYears(listed)
                val keys = accepted.values.flatten().mapTo(HashSet()) { (photo, _) -> photo.key }
                if (!proposal.stillFits(fresh, keys)) return@withContext ShareSubmission.FoldersChanged(fresh)
            }
            var queued = 0
            val same = accepted.values.toList()
            currentCoroutineContext().ensureActive()
            beforeStore()
            queue.enqueue(proposal.target, same.map { it.first().second }).zip(same).forEach { (result, equal) ->
                val obstacle = when (result) {
                    ShareEnqueueResult.ADDED, ShareEnqueueResult.APPROVED_AGAIN -> {
                        queued++
                        waiting += equal.size - 1
                        null
                    }
                    ShareEnqueueResult.ALREADY_WAITING -> {
                        waiting += equal.size
                        null
                    }
                    ShareEnqueueResult.NOT_BACKED_UP -> ShareObstacle.NOT_BACKED_UP
                    ShareEnqueueResult.INVALID -> ShareObstacle.INVALID
                    ShareEnqueueResult.TARGET_CHANGED -> ShareObstacle.TARGET_CHANGED
                }
                if (obstacle != null) equal.mapTo(refused) { (photo, _) -> ShareLeftOut(photo.key, photo.name, obstacle) }
            }
            ShareSubmission.Done(ShareSubmitResult(queued, waiting, shared, refused))
        }
    }

    private sealed interface Checked {
        data class Yes(val file: ScannedFile, val photo: SharePhoto) : Checked

        data class No(val why: ShareLeftOut) : Checked
    }

    /**
     * Whether the file [key] as it is now has a backup. Its hash is of the last backup, so it counts only while size and time
     * are still the same and it is not the hash of an older version.
     */
    private suspend fun check(key: String, settings: NasSettings): Checked {
        val row = files.get(key)
        fun no(obstacle: ShareObstacle, name: String? = row?.name) = Checked.No(ShareLeftOut(key, name, obstacle))
        val file = try {
            when (val found = phone.find(key, row)) {
                is PhoneLookup.Found -> found.file
                is PhoneLookup.Missing -> return no(found.obstacle)
            }
        } catch (e: Exception) {
            return no(unreadable(e))
        }
        val sha256 = row?.sha256?.takeIf { !row.hasOlderCopy && row.size == file.size && row.modifiedAt == file.modifiedAt }?.lowercase()
        if (sha256 == null || !files.isBackedUp(sha256, file.size, settings)) return no(ShareObstacle.NOT_BACKED_UP, file.name)
        return Checked.Yes(file, SharePhoto(key, file.uri, file.name, file.size, file.modifiedAt, sha256, found = null))
    }

    /** Adds the photo with its date to [to]; one that cannot be read goes to [leftOut] and does not stop the others. */
    private fun addDated(checked: Checked.Yes, zone: ZoneId, now: Instant, to: MutableList<SharePhoto>, leftOut: MutableList<ShareLeftOut>) {
        val (file, photo) = checked
        val embedded = try {
            dates.read(file, zone)
        } catch (e: Exception) {
            leftOut += ShareLeftOut(file.key, file.name, unreadable(e))
            return
        }
        val date = ShareDates.certain(file.name, embedded, zone, now)
        val suggestion = if (date != null) null else Instant.ofEpochMilli(file.capturedAt).takeIf { ShareDates.isPlausible(it, zone, now) }
        to += photo.copy(found = date, suggestion = suggestion)
    }

    private suspend fun obstacle(photo: SharePhoto): ShareObstacle? {
        if (photo.nasPath != null) {
            val backup = files.byRemotePath(photo.nasPath).provenBackup()
            return ShareObstacle.CHANGED.takeIf { backup?.sha256?.lowercase() != photo.sha256 || backup.size != photo.size }
        }
        val file = try {
            when (val found = phone.find(photo.key, files.get(photo.key))) {
                is PhoneLookup.Found -> found.file
                is PhoneLookup.Missing -> return found.obstacle
            }
        } catch (e: Exception) {
            return unreadable(e)
        }
        return ShareObstacle.CHANGED.takeIf { file.size != photo.size || file.modifiedAt != photo.modifiedAt }
    }

    private fun unreadable(e: Exception): ShareObstacle {
        if (e is CancellationException) throw e
        Log.w(ShareRunner.TAG, "A photo to share cannot be read: ${e.javaClass.simpleName}")
        return if (e is SecurityException) ShareObstacle.NO_ACCESS else ShareObstacle.UNREADABLE
    }

    private suspend fun states(target: ShareTarget): Map<String, SharedCopyState> =
        copies.observeStatus(target.host, target.sharedDir).first().associate { it.sha256 to it.state }
}
