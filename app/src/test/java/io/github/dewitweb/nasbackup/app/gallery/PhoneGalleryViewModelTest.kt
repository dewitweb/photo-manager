// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.gallery

import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.KeyStatus
import io.github.dewitweb.nasbackup.app.data.ScannedFile
import io.github.dewitweb.nasbackup.app.delete.BatchDecision
import io.github.dewitweb.nasbackup.app.delete.BatchPlan
import io.github.dewitweb.nasbackup.app.delete.BatchSummary
import io.github.dewitweb.nasbackup.app.delete.DeletePlan
import io.github.dewitweb.nasbackup.app.delete.PhoneChoice
import io.github.dewitweb.nasbackup.app.delete.PhoneTarget
import io.github.dewitweb.nasbackup.app.delete.OriginalApproval
import io.github.dewitweb.nasbackup.app.delete.OriginalContent
import io.github.dewitweb.nasbackup.app.settings.NasSettings
import io.github.dewitweb.nasbackup.core.media.MediaKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import io.github.dewitweb.nasbackup.app.source.ExcludedPhoto
import io.github.dewitweb.nasbackup.app.settings.ExclusionStore
import io.github.dewitweb.nasbackup.app.source.MediaExclusions
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneGalleryViewModelTest {
    private val statuses = MutableStateFlow(listOf<PhoneBackup>())
    private var files = listOf<ScannedFile>()
    private var permission = true

    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun file(id: Int, name: String, at: String, folder: String = "DCIM/Camera") =
        ScannedFile("media:$id", "media", "content://media/$id", name, "$folder/$name", 1, 1, Instant.parse(at).toEpochMilli())

    private val locks = MutableStateFlow(listOf<String>())

    private var scans = 0
    private var scansRunning = 0
    private var maxScansRunning = 0

    /** When set, the next scan waits for it after reading the files. */
    private var pauseNextScan: CompletableDeferred<Unit>? = null
    private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** When set, the next scan fails like a MediaStore that does not answer. */
    private var failNextScan = false

    private suspend fun scan(): List<ScannedFile> {
        if (!permission) throw SecurityException("denied")
        if (failNextScan) {
            failNextScan = false
            throw IOException("MediaStore did not answer")
        }
        val found = files
        scans++
        maxScansRunning = maxOf(maxScansRunning, ++scansRunning)
        try {
            pauseNextScan?.also { pauseNextScan = null }?.await()
        } finally {
            scansRunning--
        }
        return found
    }

    /** What each decision was told the question showed as on the NAS. */
    private val shownWithChoice = mutableListOf<Set<String>>()

    private fun vm(
        decide: suspend (List<PhoneTarget>, PhoneChoice?) -> BatchDecision = { _, _ -> BatchDecision.Delete(BatchPlan(emptyList())) },
        schedule: (BatchPlan) -> Boolean = { false },
        askManageMedia: suspend () -> Boolean = { false },
        hasOriginals: suspend (BatchPlan) -> Boolean = { false },
        approveOriginal: suspend (DeletePlan) -> DeletePlan? = { it },
        exclusions: Flow<MediaExclusions> = flowOf(MediaExclusions()),
        excludePhotos: suspend (Collection<ScannedFile>) -> Set<String> = { emptySet() },
        includePhotos: suspend (Set<String>) -> Unit = {},
        warn: (String, Exception) -> Unit = { _, _ -> },
    ) = PhoneGalleryViewModel(
        warn = warn,
        scan = ::scan,
        statuses = statuses,
        zone = ZoneId.of("Europe/Amsterdam"),
        locks = locks,
        exclusions = exclusions,
        excludePhotos = excludePhotos,
        includePhotos = includePhotos,
        computeDispatcher = UnconfinedTestDispatcher(),
        setLocked = { key, locked -> locks.value = if (locked) locks.value + key else locks.value - key },
        byFolder = byFolder,
        setByFolder = { byFolder.value = it },
        folderSortDescending = folderSortDesc,
        setFolderSortDescending = { folderSortDesc.value = it },
        hidden = hidden,
        trashed = trashed,
        changes = changes,
        decideDelete = { targets, choice, shownOnNas ->
            shownWithChoice += shownOnNas
            decide(targets, choice)
        },
        scheduleDelete = schedule,
        askManageMedia = askManageMedia,
        hasOriginals = hasOriginals,
        approveOriginal = approveOriginal,
    )

    @Test
    fun `grouped BOTH deletion asks before approving protected originals but not ordinary backups`() = runTest {
        val target = PhoneTarget("a", "content://media/a")
        val plan = BatchPlan(listOf(DeletePlan(phone = listOf(target), nasPath = "/p/a.jpg")))
        val approved = OriginalApproval(OriginalContent("scope", "/p/a.jpg", "sha", 1, 1), emptyList())
        val scheduled = mutableListOf<BatchPlan>()
        val protected = vm(
            decide = { _, _ -> BatchDecision.Delete(plan) },
            schedule = { scheduled += it; true },
            hasOriginals = { true },
            approveOriginal = { it.copy(original = approved) },
        )
        protected.deleteTargets(listOf(target))
        assertTrue(protected.deleteStep.value is PhoneDeleteStep.ConfirmOriginals)
        assertTrue(scheduled.isEmpty())
        protected.confirmOriginals()
        assertEquals(approved, scheduled.single().plans.single().original)

        val ordinary = vm(decide = { _, _ -> BatchDecision.Delete(plan) }, schedule = { scheduled += it; true })
        ordinary.deleteTargets(listOf(target))
        assertEquals(2, scheduled.size)
        assertNull(ordinary.deleteStep.value)
    }

    @Test
    fun `changed protected content stops a grouped BOTH deletion`() = runTest {
        val target = PhoneTarget("a", "content://media/a")
        val plan = BatchPlan(listOf(DeletePlan(phone = listOf(target), nasPath = "/p/a.jpg")))
        var scheduled = false
        val vm = vm(
            decide = { _, _ -> BatchDecision.Delete(plan) },
            schedule = { scheduled = true; true },
            hasOriginals = { true },
            approveOriginal = { null },
        )
        vm.deleteTargets(listOf(target))
        vm.confirmOriginals()
        assertEquals(PhoneDeleteStep.Failed, vm.deleteStep.value)
        assertTrue(!scheduled)
    }

    @Test
    fun `confirmed originals keep the differences guard, also after the Media beheren question`() = runTest {
        val target = PhoneTarget("a", "content://media/a")
        val plan = BatchPlan(listOf(DeletePlan(phone = listOf(target), nasPath = "/p/a.jpg")))
        val approved = OriginalApproval(OriginalContent("scope", "/p/a.jpg", "sha", 1, 1), emptyList())
        var scheduled = 0
        val guarded = mutableListOf<BatchPlan>()
        for (ask in listOf(false, true)) {
            val vm = vm(
                decide = { _, _ -> BatchDecision.Delete(plan) },
                schedule = { scheduled++; true },
                askManageMedia = { ask },
                hasOriginals = { true },
                approveOriginal = { it.copy(original = approved) },
            )
            vm.deleteTargets(listOf(target)) { guarded += it; null }
            vm.confirmOriginals()
            if (ask) {
                assertEquals(approved, (vm.deleteStep.value as PhoneDeleteStep.ManageMedia).plan.plans.single().original)
                vm.deleteWithoutManageMedia()
            }
            assertEquals(PhoneDeleteStep.Changed, vm.deleteStep.value)
        }
        assertEquals(0, scheduled)
        assertEquals(listOf(approved, approved), guarded.map { it.plans.single().original })
    }

    @Test
    fun `a replaced request ignores a late original approval`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"))
        val target = PhoneTarget("a", "content://media/a")
        val plan = BatchPlan(listOf(DeletePlan(phone = listOf(target), nasPath = "/p/a.jpg")))
        val release = CompletableDeferred<Unit>()
        var originals = true
        var guardCalls = 0
        var scheduled = 0
        val vm = vm(
            decide = { _, _ -> BatchDecision.Delete(plan) },
            schedule = { scheduled++; true },
            hasOriginals = { originals },
            approveOriginal = { withContext(NonCancellable) { release.await() }; it },
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        vm.deleteTargets(listOf(target)) { guardCalls++; true }
        vm.confirmOriginals()
        vm.dismissDeleteStep()
        originals = false
        vm.startSelection("media:1")
        vm.deleteSelected()
        assertEquals(1, scheduled)
        release.complete(Unit)
        assertNull(vm.deleteStep.value)
        assertEquals(0, guardCalls)
        assertEquals(1, scheduled)
    }

    private val hidden = MutableStateFlow(setOf<String>())
    private val trashed = kotlinx.coroutines.flow.MutableSharedFlow<Set<String>>(extraBufferCapacity = 1)

    private val byFolder = MutableStateFlow(false)
    private val folderSortDesc = MutableStateFlow(false)

    @Test
    fun `groups media by month, newest first, with live backup status`() = runTest {
        files = listOf(
            file(1, "a.jpg", "2026-11-03T10:00:00Z"),
            file(2, "b.mp4", "2026-12-24T10:00:00Z"),
            file(3, "c.jpg", "2026-11-20T10:00:00Z"),
        )
        statuses.value = listOf(PhoneBackup("media:1", BackupStatus.DONE, inOtherFolder = false))
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }

        val months = vm.state.value.months
        assertEquals(listOf(YearMonth.of(2026, 12), YearMonth.of(2026, 11)), months.map { it.month })
        assertEquals(listOf("media:2"), months[0].items.map { it.key })
        assertEquals(MediaKind.VIDEO, months[0].items[0].kind)
        assertEquals(listOf("media:3", "media:1"), months[1].items.map { it.key })
        assertEquals(listOf(null, BackupStatus.DONE), months[1].items.map { it.status })

        statuses.value = listOf(PhoneBackup("media:1", BackupStatus.DONE, inOtherFolder = false), PhoneBackup("media:3", BackupStatus.FAILED, inOtherFolder = false))
        assertEquals(BackupStatus.FAILED, vm.state.value.months[1].items[0].status)
    }

    @Test
    fun `regression - a copy in another NAS folder than the one set up now is not shown as on the NAS`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"), file(2, "b.jpg", "2026-11-04T10:00:00Z"), file(3, "c.jpg", "2026-11-05T10:00:00Z"))
        val rows = listOf(
            KeyStatus("media:1", BackupStatus.DONE, "/photo/a.jpg"), KeyStatus("media:2", BackupStatus.DONE, "/photoB/b.jpg"),
            KeyStatus("media:3", BackupStatus.PENDING, null),
        )
        val settings = MutableStateFlow(NasSettings(photoBaseDir = "/photo"))
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { phoneBackups("media", flowOf(rows), settings).collect { statuses.value = it } }
        fun shown() = (1..3).map { vm.state.value.nasPresenceOf("media:$it") }

        assertEquals(listOf(NasPresence.PRESENT, NasPresence.OTHER_FOLDER, NasPresence.UNKNOWN), shown())
        assertEquals(listOf("media:2"), vm.state.value.items.filter { it.inOtherFolder }.map { it.key })
        settings.value = NasSettings(photoBaseDir = "/photoB")
        assertEquals(listOf(NasPresence.OTHER_FOLDER, NasPresence.PRESENT, NasPresence.UNKNOWN), shown())
    }

    @Test
    fun `viewer NAS presence follows the live status of each key`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"), file(2, "b.jpg", "2026-11-04T10:00:00Z"))
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        val request = vm.state.value.viewerRequest(vm.state.value.items.first())
        val key = request.items.first().id
        val otherKey = request.items.last().id

        assertEquals(NasPresence.UNKNOWN, vm.state.value.nasPresenceOf(key))
        for (status in BackupStatus.entries) {
            statuses.value = listOf(PhoneBackup(key, status, inOtherFolder = false), PhoneBackup(otherKey, BackupStatus.DONE, inOtherFolder = false))
            val expected = when (status) {
                BackupStatus.DONE, BackupStatus.PHONE_GONE -> NasPresence.PRESENT
                BackupStatus.NAS_GONE, BackupStatus.BOTH_GONE -> NasPresence.ABSENT
                BackupStatus.PENDING, BackupStatus.FAILED, BackupStatus.EXCLUDED -> NasPresence.UNKNOWN
            }
            assertEquals(expected, vm.state.value.nasPresenceOf(key))
            assertEquals(NasPresence.PRESENT, vm.state.value.nasPresenceOf(otherKey))
        }
        assertEquals(NasPresence.UNKNOWN, vm.state.value.nasPresenceOf("missing"))
    }

    @Test
    fun `a month boundary uses the phone's time zone`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-30T23:30:00Z"))
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        assertEquals(YearMonth.of(2026, 12), vm.state.value.months.single().month)
    }

    @Test
    fun `missing media access is reported and a refresh after granting it loads the media`() = runTest {
        permission = false
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"))
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        assertTrue(vm.state.value.noPermission)

        permission = true
        vm.refresh()
        assertEquals(1, vm.state.value.months.single().items.size)
    }

    @Test
    fun `a tap scans again and shows a new photo, and the refresh flag goes on and off around the scan`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"))
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        assertFalse(vm.state.value.refreshing)

        val slow = CompletableDeferred<Unit>()
        pauseNextScan = slow
        files = files + file(2, "new.jpg", "2026-11-04T10:00:00Z")
        vm.refresh()
        assertTrue(vm.state.value.refreshing)
        assertEquals(listOf("media:1"), vm.state.value.items.map { it.key })

        slow.complete(Unit)
        assertFalse(vm.state.value.refreshing)
        assertEquals(listOf("media:2", "media:1"), vm.state.value.items.map { it.key })
    }

    @Test
    fun `showing the gallery again rescans without the refresh flag and shows new photos`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"))
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        val scansBefore = scans

        val slow = CompletableDeferred<Unit>()
        pauseNextScan = slow
        files = files + file(2, "new.jpg", "2026-11-04T10:00:00Z")
        vm.onShown()
        assertFalse(vm.state.value.refreshing)
        assertEquals(listOf("media:1"), vm.state.value.items.map { it.key })

        slow.complete(Unit)
        assertEquals(scansBefore + 1, scans)
        assertFalse(vm.state.value.refreshing)
        assertEquals(listOf("media:2", "media:1"), vm.state.value.items.map { it.key })
        assertEquals(0, vm.state.value.refreshCount)
    }

    @Test
    fun `each scan asked for by a tap counts once when it ends, and a shown-again scan does not count`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"))
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }

        vm.refresh()
        assertEquals(1, vm.state.value.refreshCount)
        vm.onShown()
        assertEquals(1, vm.state.value.refreshCount)
    }

    @Test
    fun `a failed scan is logged as a warning with the exception, and the scan stays shown`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"))
        val warnings = mutableListOf<Pair<String, Exception>>()
        val vm = vm(warn = { message, cause -> warnings += message to cause })
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }

        failNextScan = true
        vm.refresh()
        assertEquals(listOf("media:1"), vm.state.value.items.map { it.key })

        permission = false
        vm.refresh()

        assertEquals(2, warnings.size)
        assertTrue(warnings[0].second is IOException)
        assertTrue(warnings[1].second is SecurityException)
        assertTrue(warnings.none { it.first.contains("a.jpg") || it.first.contains("content://") })
        assertTrue(vm.state.value.noPermission)
    }

    @Test
    fun `a failed tap scan ends the refresh and keeps the last scan shown`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"))
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }

        failNextScan = true
        files = files + file(2, "new.jpg", "2026-11-04T10:00:00Z")
        vm.refresh()

        assertFalse(vm.state.value.refreshing)
        assertFalse(vm.state.value.loading)
        assertEquals(listOf("media:1"), vm.state.value.items.map { it.key })
    }

    @Test
    fun `a denied tap scan ends the refresh and reports the missing access`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"))
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }

        permission = false
        vm.refresh()

        assertFalse(vm.state.value.refreshing)
        assertTrue(vm.state.value.noPermission)
    }

    @Test
    fun `taps during a slow scan keep the refresh flag until the last queued scan ends`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"))
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }

        val slow = CompletableDeferred<Unit>()
        pauseNextScan = slow
        vm.refresh()
        vm.refresh()
        assertTrue(vm.state.value.refreshing)

        slow.complete(Unit)
        assertFalse(vm.state.value.refreshing)
        assertEquals(1, maxScansRunning)
    }

    @Test
    fun `a scan that is not asked for by a tap does not show the refresh flag`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"))
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }

        val slow = CompletableDeferred<Unit>()
        pauseNextScan = slow
        files = files + file(2, "restored.jpg", "2026-11-04T10:00:00Z")
        changes.emit(Unit)
        advanceTimeBy(1_000)
        assertFalse(vm.state.value.refreshing)
        slow.complete(Unit)
        assertEquals(listOf("media:2", "media:1"), vm.state.value.items.map { it.key })
    }

    @Test
    fun `locking and unlocking a photo shows on its item`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"))
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        val item = vm.state.value.months.single().items.single()

        vm.toggleLock(item)
        assertTrue(vm.state.value.months.single().items.single().locked)
        vm.toggleLock(vm.state.value.months.single().items.single())
        assertEquals(false, vm.state.value.months.single().items.single().locked)
    }

    @Test
    fun `folder view groups photos per app folder and opens one`() = runTest {
        files = listOf(
            file(1, "a.jpg", "2026-11-03T10:00:00Z"),
            file(2, "w.jpg", "2026-12-03T10:00:00Z", folder = "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images"),
            file(3, "b.jpg", "2026-12-04T10:00:00Z"),
            file(4, "root.jpg", "2026-12-05T10:00:00Z", folder = ""),
        )
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }

        vm.showByFolder(true)
        assertTrue(byFolder.value)
        val folders = vm.state.value.folders
        assertEquals(listOf("Camera", "WhatsApp", ""), folders.map { it.name })
        assertEquals(listOf("media:3", "media:1"), folders[0].items.map { it.key })

        vm.openFolder("Camera")
        assertEquals(listOf("media:3", "media:1"), vm.state.value.shownItems.map { it.key })
        vm.closeFolder()
        assertEquals(null, vm.state.value.openFolder)
        assertEquals(4, vm.state.value.shownItems.size)
    }

    @Test
    fun `folders are listed 0-9, a-z or z-a with the items outside a folder last, and the order toggles`() = runTest {
        files = listOf(
            file(1, "a.jpg", "2026-11-03T10:00:00Z", folder = "DCIM/whatsApp"),
            file(2, "b.jpg", "2026-11-03T10:00:00Z", folder = "DCIM/Camera"),
            file(3, "c.jpg", "2026-11-03T10:00:00Z", folder = "DCIM/2026"),
            file(4, "d.jpg", "2026-11-03T10:00:00Z", folder = "DCIM/9"),
            file(5, "e.jpg", "2026-11-03T10:00:00Z", folder = ""),
        )
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        vm.showByFolder(true)
        assertEquals(listOf("9", "2026", "Camera", "whatsApp", ""), vm.state.value.folders.map { it.name })

        vm.toggleFolderSort()
        assertTrue(folderSortDesc.value)
        assertEquals(listOf("whatsApp", "Camera", "2026", "9", ""), vm.state.value.folders.map { it.name })
    }

    @Test
    fun `regression - no state shows the new refresh count with the old items`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"))
        val vm = vm()
        val seen = mutableListOf<PhoneGalleryState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect { seen += it } }

        val slow = CompletableDeferred<Unit>()
        pauseNextScan = slow
        files = files + file(2, "new.jpg", "2026-11-04T10:00:00Z")
        vm.refresh()
        slow.complete(Unit)

        assertEquals(1, vm.state.value.refreshCount)
        val counted = seen.filter { it.refreshCount == 1 }
        assertTrue(counted.isNotEmpty())
        counted.forEach { assertEquals(listOf("media:2", "media:1"), it.items.map { item -> item.key }) }
    }

    @Test
    fun `items being deleted are hidden at once and trashed items stay out until the next scan`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"), file(2, "b.jpg", "2026-11-04T10:00:00Z"))
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }

        hidden.value = setOf("media:1")
        assertEquals(listOf("media:2"), vm.state.value.items.map { it.key })
        hidden.value = emptySet()
        assertEquals(2, vm.state.value.items.size)

        files = files.drop(1)
        trashed.emit(setOf("media:1"))
        assertEquals(listOf("media:2"), vm.state.value.items.map { it.key })
    }

    @Test
    fun `regression - a refresh during a slow scan scans again afterwards, so the older result never replaces the newer one`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"))
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }

        val slow = CompletableDeferred<Unit>()
        pauseNextScan = slow
        vm.refresh()
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"), file(2, "restored.jpg", "2026-11-04T10:00:00Z"))
        vm.refresh()
        slow.complete(Unit)

        assertEquals(listOf("media:2", "media:1"), vm.state.value.items.map { it.key })
        assertEquals(1, maxScansRunning)
    }

    @Test
    fun `regression - changed phone media is scanned again while shown, and once when the gallery is shown again`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"))
        val vm = vm()
        val shown = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }

        files = files + file(2, "restored.jpg", "2026-11-04T10:00:00Z")
        changes.emit(Unit)
        advanceTimeBy(1_000)
        assertEquals(listOf("media:2", "media:1"), vm.state.value.items.map { it.key })

        shown.cancel()
        advanceTimeBy(10_000)
        val scansWhileHidden = scans
        files = files + file(3, "later.jpg", "2026-11-05T10:00:00Z")
        changes.emit(Unit)
        advanceTimeBy(1_000)
        assertEquals(scansWhileHidden, scans)

        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        assertEquals(listOf("media:3", "media:2", "media:1"), vm.state.value.items.map { it.key })
    }

    @Test
    fun `select mode picks and unpicks items, drops deleted ones and ends on cancel or folder change`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"), file(2, "b.mp4", "2026-11-04T10:00:00Z"))
        val vm = vm()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }

        vm.toggleSelected("media:1")
        assertEquals(false, vm.state.value.selection.active)
        vm.startSelection("media:1")
        vm.toggleSelected("media:2")
        assertEquals(listOf("media:2", "media:1"), vm.state.value.selectedItems.map { it.key })
        vm.toggleSelected("media:1")
        assertEquals(listOf("media:2"), vm.state.value.selectedItems.map { it.key })

        hidden.value = setOf("media:2")
        assertEquals(0, vm.state.value.selection.count)
        assertTrue(vm.state.value.selection.active)

        vm.clearSelection()
        assertEquals(false, vm.state.value.selection.active)
        vm.startSelection("media:1")
        vm.openFolder("Camera")
        assertEquals(false, vm.state.value.selection.active)
    }

    @Test
    fun `a grouped delete asks one question for the whole selection and ends the selection once scheduled`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"), file(2, "b.jpg", "2026-11-04T10:00:00Z"))
        val summary = BatchSummary(1, 0, emptyMap(), emptyMap())
        val asked = mutableListOf<PhoneChoice?>()
        val plan = BatchPlan(listOf(DeletePlan(phone = listOf(PhoneTarget("media:1", "content://media/1")))))
        val scheduled = mutableListOf<BatchPlan>()
        val vm = vm(
            decide = { targets, choice ->
                asked += choice
                assertEquals(listOf("media:1", "media:2"), targets.map { it.key }.sorted())
                if (choice == null) BatchDecision.NeedsChoice(summary, summary, setOf("media:1")) else BatchDecision.Delete(plan)
            },
            schedule = { scheduled += it; true },
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        vm.startSelection("media:1")
        vm.toggleSelected("media:2")

        vm.deleteSelected()
        assertTrue(vm.deleteStep.value is PhoneDeleteStep.Ask)
        assertEquals(2, vm.state.value.selection.count)
        vm.chooseDelete(PhoneChoice.PHONE_ONLY)

        assertEquals(listOf(null, PhoneChoice.PHONE_ONLY), asked)
        assertEquals(listOf(emptySet(), setOf("media:1")), shownWithChoice)
        assertEquals(listOf(plan), scheduled)
        assertNull(vm.deleteStep.value)
        assertEquals(false, vm.state.value.selection.active)
    }

    @Test
    fun `a grouped delete refused while another runs keeps the selection`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"))
        val plan = BatchPlan(listOf(DeletePlan(phone = listOf(PhoneTarget("media:1", "content://media/1")))))
        val vm = vm(decide = { _, _ -> BatchDecision.Delete(plan) }, schedule = { false })
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        vm.startSelection("media:1")

        vm.deleteSelected()

        assertEquals(PhoneDeleteStep.Busy, vm.deleteStep.value)
        assertEquals(1, vm.state.value.selection.count)
        vm.dismissDeleteStep()
        assertNull(vm.deleteStep.value)
    }

    @Test
    fun `a delete from the differences asks the usual way and keeps the gallery selection`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"), file(2, "b.jpg", "2026-11-04T10:00:00Z"))
        val target = PhoneTarget("media:2", "content://media/2")
        val plan = BatchPlan(listOf(DeletePlan(phone = listOf(target))))
        val scheduled = mutableListOf<BatchPlan>()
        val vm = vm(
            decide = { targets, _ ->
                assertEquals(listOf(target), targets)
                BatchDecision.Delete(plan)
            },
            schedule = { scheduled += it; true },
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        vm.startSelection("media:1")

        vm.deleteTargets(listOf(target))

        assertEquals(listOf(plan), scheduled)
        assertNull(vm.deleteStep.value)
        assertEquals(1, vm.state.value.selection.count)
    }

    @Test
    fun `differences authorization is rechecked after both questions before scheduling`() = runTest {
        val target = PhoneTarget("media:1", "content://media/1")
        val plan = BatchPlan(listOf(DeletePlan(phone = listOf(target))))
        val summary = BatchSummary(1, 0, emptyMap(), emptyMap())
        var allowed = true
        var scheduled = 0
        val vm = vm(
            decide = { _, choice -> if (choice == null) BatchDecision.NeedsChoice(summary, summary) else BatchDecision.Delete(plan) },
            askManageMedia = { true },
            schedule = { scheduled++; true },
        )

        vm.deleteTargets(listOf(target)) { p -> if (allowed) { assertEquals(plan, p); scheduled++; true } else null }
        assertTrue(vm.deleteStep.value is PhoneDeleteStep.Ask)
        vm.chooseDelete(PhoneChoice.PHONE_ONLY)
        assertTrue(vm.deleteStep.value is PhoneDeleteStep.ManageMedia)
        allowed = false
        vm.deleteWithoutManageMedia()

        assertEquals(PhoneDeleteStep.Changed, vm.deleteStep.value)
        assertEquals(0, scheduled)
    }

    @Test
    fun `dismissing a differences question clears its guard for ordinary phone selection`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"))
        val target = PhoneTarget("media:1", "content://media/1")
        val plan = BatchPlan(listOf(DeletePlan(phone = listOf(target))))
        var scheduled = 0
        val vm = vm(decide = { _, _ -> BatchDecision.Delete(plan) }, schedule = { scheduled++; true }, askManageMedia = { true })
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }

        vm.deleteTargets(listOf(target)) { null }
        vm.dismissDeleteStep()
        vm.startSelection("media:1")
        vm.deleteSelected()
        vm.deleteWithoutManageMedia()
        assertEquals(1, scheduled)
        assertNull(vm.deleteStep.value)
    }

    @Test
    fun `continuing twice while the differences guard waits never schedules without it`() = runTest {
        val target = PhoneTarget("media:1", "content://media/1")
        val plan = BatchPlan(listOf(DeletePlan(phone = listOf(target))))
        val release = CompletableDeferred<Unit>()
        var calls = 0
        var scheduled = 0
        val vm = vm(decide = { _, _ -> BatchDecision.Delete(plan) }, schedule = { scheduled++; true }, askManageMedia = { true })
        vm.deleteTargets(listOf(target)) {
            calls++
            release.await()
            null
        }

        vm.deleteWithoutManageMedia()
        vm.deleteWithoutManageMedia()
        assertEquals(1, calls)
        assertEquals(0, scheduled)
        release.complete(Unit)
        assertEquals(PhoneDeleteStep.Changed, vm.deleteStep.value)
        assertEquals(0, scheduled)
    }

    @Test
    fun `dismissed guard cannot replace or schedule a later phone request`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-11-03T10:00:00Z"))
        val target = PhoneTarget("media:1", "content://media/1")
        val plan = BatchPlan(listOf(DeletePlan(phone = listOf(target))))
        val release = CompletableDeferred<Unit>()
        var scheduled = 0
        val vm = vm(decide = { _, _ -> BatchDecision.Delete(plan) }, schedule = { scheduled++; true }, askManageMedia = { true })
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
        vm.deleteTargets(listOf(target)) {
            withContext(NonCancellable) { release.await() }
            null
        }
        vm.deleteWithoutManageMedia()
        vm.dismissDeleteStep()
        vm.startSelection("media:1")
        vm.deleteSelected()
        assertTrue(vm.deleteStep.value is PhoneDeleteStep.ManageMedia)
        release.complete(Unit)
        assertTrue(vm.deleteStep.value is PhoneDeleteStep.ManageMedia)
        assertEquals(0, scheduled)
        vm.deleteWithoutManageMedia()
        assertEquals(1, scheduled)
    }

    private fun TestScope.excludedVm(
        rules: Flow<MediaExclusions>,
        excludePhotos: suspend (Collection<ScannedFile>) -> Set<String> = { emptySet() },
        includePhotos: suspend (Set<String>) -> Unit = {},
    ) = vm(exclusions = rules, excludePhotos = excludePhotos, includePhotos = includePhotos).also { vm ->
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect {} }
    }

    @Test
    fun `excluded folder, app and single photos are hidden from the timeline, folders and the viewer`() = runTest {
        val single = file(3, "c.jpg", "2026-12-03T10:00:00Z")
        files = listOf(
            file(1, "a.jpg", "2026-12-01T10:00:00Z"),
            file(2, "b.jpg", "2026-12-02T10:00:00Z", folder = "Pictures"),
            single,
            file(4, "d.jpg", "2026-12-04T10:00:00Z", folder = "WhatsApp/Media"),
        )
        val rules = MutableStateFlow(MediaExclusions(folders = setOf("Pictures"), apps = setOf("WhatsApp"), photos = setOf(ExcludedPhoto.of(single))))
        val vm = excludedVm(rules)

        assertEquals(listOf("media:1"), vm.state.value.items.map { it.key })
        assertEquals(3, vm.state.value.hiddenCount)
        assertEquals(listOf("media:1"), vm.state.value.viewerRequest(vm.state.value.items.single()).items.map { it.id })

        vm.showByFolder(true)
        assertEquals(listOf("Camera"), vm.state.value.folders.map { it.name })
        vm.openFolder("Camera")
        assertEquals(listOf("media:1"), vm.state.value.shownItems.map { it.key })
    }

    @Test
    fun `an app rule alone hides the files of that app folder`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-12-01T10:00:00Z", folder = "WhatsApp/Media"), file(2, "b.jpg", "2026-12-02T10:00:00Z"))
        val vm = excludedVm(MutableStateFlow(MediaExclusions(apps = setOf("WhatsApp"))))

        assertEquals(listOf("media:2"), vm.state.value.items.map { it.key })
        assertEquals(1, vm.state.value.hiddenCount)
    }

    @Test
    fun `removing the rule shows the photos again`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-12-01T10:00:00Z"), file(2, "b.jpg", "2026-12-02T10:00:00Z", folder = "Pictures"))
        val rules = MutableStateFlow(MediaExclusions(folders = setOf("Pictures")))
        val vm = excludedVm(rules)
        assertEquals(listOf("media:1"), vm.state.value.items.map { it.key })

        rules.value = MediaExclusions()
        assertEquals(listOf("media:2", "media:1"), vm.state.value.items.map { it.key })
        assertEquals(0, vm.state.value.hiddenCount)
    }

    @Test
    fun `unreadable exclusions show every photo and change no status`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-12-01T10:00:00Z"), file(2, "b.jpg", "2026-12-02T10:00:00Z", folder = "Pictures"))
        statuses.value = listOf(PhoneBackup("media:2", BackupStatus.DONE, inOtherFolder = false))
        val vm = excludedVm(flow<MediaExclusions> { throw IOException("unreadable") })

        assertEquals(listOf("media:2", "media:1"), vm.state.value.items.map { it.key })
        assertEquals(0, vm.state.value.hiddenCount)
        assertEquals(BackupStatus.DONE, vm.state.value.items.first().status)
    }

    @Test
    fun `hidden photos keep their NAS presence for the NAS tab`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-12-01T10:00:00Z"), file(2, "b.jpg", "2026-12-02T10:00:00Z", folder = "Pictures"))
        statuses.value = listOf(PhoneBackup("media:2", BackupStatus.DONE, inOtherFolder = false))
        val vm = excludedVm(MutableStateFlow(MediaExclusions(folders = setOf("Pictures"))))

        assertTrue(vm.state.value.items.none { it.key == "media:2" })
        assertEquals(NasPresence.PRESENT, vm.state.value.nasPresenceOf("media:2"))
        statuses.value = listOf(PhoneBackup("media:2", BackupStatus.DONE, inOtherFolder = true))
        assertEquals(NasPresence.OTHER_FOLDER, vm.state.value.nasPresenceOf("media:2"))
    }

    @Test
    fun `selection drops hidden photos and does not pick them again when they are shown`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-12-01T10:00:00Z"), file(2, "b.jpg", "2026-12-02T10:00:00Z", folder = "Pictures"))
        val rules = MutableStateFlow(MediaExclusions())
        val vm = excludedVm(rules)
        vm.startSelection("media:1")
        vm.toggleSelected("media:2")
        assertEquals(2, vm.state.value.selection.count)

        rules.value = MediaExclusions(folders = setOf("Pictures"))
        assertEquals(1, vm.state.value.selection.count)
        assertEquals(listOf("media:1"), vm.state.value.selectedItems.map { it.key })

        rules.value = MediaExclusions()
        assertEquals(listOf("media:1"), vm.state.value.selectedItems.map { it.key })
    }

    @Test
    fun `exclude selected leaves exactly those photos out, ends the selection and undo takes them back`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-12-01T10:00:00Z"), file(2, "b.jpg", "2026-12-02T10:00:00Z"), file(3, "c.jpg", "2026-12-03T10:00:00Z"))
        val rules = MutableStateFlow(MediaExclusions())
        val excludedKeys = mutableListOf<Set<String>>()
        val includedKeys = mutableListOf<Set<String>>()
        val vm = excludedVm(
            rules,
            excludePhotos = { picked ->
                val added = picked.map { it.key }.filter { key -> rules.value.photos.none { it.key == key } }.toSet()
                excludedKeys += picked.mapTo(HashSet()) { it.key }
                rules.value = MediaExclusions(photos = picked.mapTo(HashSet()) { ExcludedPhoto.of(it) })
                added
            },
            includePhotos = { keys ->
                includedKeys += keys
                rules.value = MediaExclusions(photos = rules.value.photos.filterTo(HashSet()) { it.key !in keys })
            },
        )
        val notices = mutableListOf<ExcludeNotice>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.excludeNotices.collect { notices += it } }

        vm.startSelection("media:1")
        vm.toggleSelected("media:2")
        vm.excludeSelected()

        assertEquals(listOf(setOf("media:1", "media:2")), excludedKeys)
        assertEquals(listOf(ExcludeNotice.Excluded(setOf("media:1", "media:2"))), notices)
        assertEquals(listOf("media:3"), vm.state.value.items.map { it.key })
        assertEquals(false, vm.state.value.selection.active)

        vm.undoExclude(notices.filterIsInstance<ExcludeNotice.Excluded>().single().keys)
        assertEquals(listOf(setOf("media:1", "media:2")), includedKeys)
        assertEquals(listOf("media:3", "media:2", "media:1"), vm.state.value.items.map { it.key })
    }

    @Test
    fun `a failed exclude hides nothing, keeps the selection and reports it`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-12-01T10:00:00Z"), file(2, "b.jpg", "2026-12-02T10:00:00Z"))
        val vm = excludedVm(MutableStateFlow(MediaExclusions()), excludePhotos = { throw IOException("disk full") })
        val notices = mutableListOf<ExcludeNotice>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.excludeNotices.collect { notices += it } }

        vm.startSelection("media:1")
        vm.excludeSelected()

        assertEquals(listOf(ExcludeNotice.Failed), notices)
        assertEquals(listOf("media:2", "media:1"), vm.state.value.items.map { it.key })
        assertEquals(listOf("media:1"), vm.state.value.selectedItems.map { it.key })
    }

    @Test
    fun `a failed undo reports it and keeps the photos excluded`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-12-01T10:00:00Z"))
        val vm = excludedVm(MutableStateFlow(MediaExclusions(photos = setOf(ExcludedPhoto.of(files.single())))), includePhotos = { throw IOException("disk full") })
        val notices = mutableListOf<ExcludeNotice>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.excludeNotices.collect { notices += it } }

        vm.undoExclude(setOf("media:1"))

        assertEquals(listOf(ExcludeNotice.UndoFailed), notices)
    }

    @Test
    fun `undo keeps an exclusion that existed before, also when the read failed for a moment`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-12-01T10:00:00Z"), file(2, "b.jpg", "2026-12-02T10:00:00Z"))
        val store = ExclusionStore(PreferenceDataStoreFactory.create(scope = backgroundScope) { tmp.root.resolve("s.preferences_pb") })
        store.excludePhotos(listOf(files[0]))
        // The read fails, so the gallery shows media:1 again while the store still excludes it.
        val vm = excludedVm(
            flow<MediaExclusions> { throw IOException("temporary read failure") },
            excludePhotos = { store.excludePhotos(it) },
            includePhotos = { store.includePhotos(it) },
        )
        vm.startSelection("media:1")
        vm.toggleSelected("media:2")
        vm.excludeSelected()
        // The store writes on its own IO, so wait for the notice and then for the undo to be written.
        val excluded = vm.excludeNotices.first() as ExcludeNotice.Excluded
        assertEquals(setOf("media:2"), excluded.keys)

        vm.undoExclude(excluded.keys)
        assertEquals(setOf(ExcludedPhoto.of(files[0])), store.exclusions.first { it.photos.size != 2 }.photos)
    }

    @Test
    fun `excluding only photos that were already excluded reports nothing to undo`() = runTest {
        files = listOf(file(1, "a.jpg", "2026-12-01T10:00:00Z"))
        val vm = excludedVm(
            flow<MediaExclusions> { throw IOException("temporary read failure") },
            excludePhotos = { emptySet() },
            includePhotos = { throw AssertionError("nothing to undo") },
        )
        val notices = mutableListOf<ExcludeNotice>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.excludeNotices.collect { notices += it } }

        vm.startSelection("media:1")
        vm.excludeSelected()

        assertEquals(emptyList<ExcludeNotice>(), notices)
    }
}
