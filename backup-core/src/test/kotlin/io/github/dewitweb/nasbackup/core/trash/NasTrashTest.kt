// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.core.trash

import io.github.dewitweb.nasbackup.core.backup.Sha256
import io.github.dewitweb.nasbackup.core.remote.ChangeFailedException
import io.github.dewitweb.nasbackup.core.remote.ChangeRefusedException
import io.github.dewitweb.nasbackup.core.remote.RemoteFs
import io.github.dewitweb.nasbackup.core.remote.RemoteFsException
import io.github.dewitweb.nasbackup.core.remote.RemoteNode
import io.github.dewitweb.nasbackup.core.remote.RemoteNodeType
import io.github.dewitweb.nasbackup.core.testing.FakeNas
import io.github.dewitweb.nasbackup.core.testing.FakeNas.Change
import io.github.dewitweb.nasbackup.core.testing.FakeNas.Fault
import io.github.dewitweb.nasbackup.core.trash.TrashResult.Done
import io.github.dewitweb.nasbackup.core.trash.TrashResult.Kept
import io.github.dewitweb.nasbackup.core.trash.TrashResult.Unknown
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.InputStream
import java.time.Instant

class NasTrashTest {
    private val id = "0a1b2c3d-0000-4000-8000-123456789abc"
    private val root = "/home/photos"
    private val original = "$root/2026/a.jpg"
    private val trashDir = "$root/.photo-manager-trash"
    private val folder = "$trashDir/$id"
    private val trashed = "$folder/a.jpg"
    private val bytes = byteArrayOf(1, 2, 3)
    private val taken = Instant.ofEpochSecond(1_000)
    private val movedAt = Instant.ofEpochSecond(2_000)

    private fun record(state: TrashState = TrashState.TRASHED, sha: String? = Sha256.of(bytes)) =
        TrashRecord(id, root, original, "a.jpg", bytes.size.toLong(), taken, sha, state)

    private fun withOriginal() = FakeNas().apply {
        now = taken
        put(original, bytes)
        now = movedAt
    }

    /** A file in the trash, next to files that are not ours. */
    private fun inTrash() = FakeNas().apply {
        now = taken
        put(trashed, bytes)
        put("$trashDir/foreign.jpg", bytes)
        put("$root/.recycle/a.jpg", bytes)
        put("$root/#recycle/a.jpg", bytes)
        put("$root/2026/other.jpg", bytes)
        now = movedAt
    }

    private fun trash(nas: FakeNas, roots: List<String> = listOf(root)) = NasTrash(nas.connect(), roots)

    private fun reason(result: TrashResult<*>) = (result as Kept).reason

    private fun verified(nas: FakeNas, record: TrashRecord = record()) = (trash(nas).verify(record) as Done).value

    private fun content(nas: FakeNas) = nas.files.mapValues { it.value.toList() }

    /** Counts every request and loses the connection at request [loseAt], before or after the NAS did it. */
    private class Losing(private val base: RemoteFs, private val loseAt: Int, private val after: Boolean) : RemoteFs by base {
        var count = 0
        var removes = 0
        var moves = 0

        private fun <T> request(block: () -> T): T {
            count++
            if (count > loseAt || count == loseAt && !after) throw RemoteFsException("connection lost")
            val result = runCatching(block)
            if (count == loseAt) throw RemoteFsException("connection lost")
            return result.getOrThrow()
        }

        override fun stat(path: String) = request { base.stat(path) }
        override fun lstat(path: String) = request { base.lstat(path) }
        override fun openRead(path: String, offset: Long): InputStream = request { base.openRead(path, offset) }
        override fun moveFile(from: String, to: String) = request { moves++; base.moveFile(from, to) }
        override fun makeDir(path: String) = request { base.makeDir(path) }
        override fun removeEmptyDir(path: String) = request { base.removeEmptyDir(path) }
        override fun removeFile(path: String) = request { removes++; base.removeFile(path) }
        override fun list(path: String) = throw AssertionError("the trash is never listed")
        override fun mkdirs(path: String) = throw AssertionError("mkdirs can make the backup folder")
        override fun delete(path: String) = throw AssertionError("delete")
        override fun rename(from: String, to: String) = throw AssertionError("rename")
    }

    /** Runs [action] once without errors and once for every request that is lost, before and after the NAS did it. */
    private fun eachLoss(nas: () -> FakeNas, action: (FakeNas, Losing, lost: Boolean) -> Unit) {
        val all = nas()
        val counter = Losing(all.connect(), Int.MAX_VALUE, false)
        action(all, counter, false)
        assertTrue(counter.count > 5)
        for (n in 1..counter.count) for (after in listOf(false, true)) {
            val one = nas()
            action(one, Losing(one.connect(), n, after), true)
        }
    }

    private fun moving(base: RemoteFs, move: (from: String, to: String) -> Unit) = object : RemoteFs by base {
        override fun moveFile(from: String, to: String) = move(from, to)
    }

    // --- move ---

    @Test
    fun `a move stores the record first and gives the time of the NAS`() {
        val nas = withOriginal()
        var stored: TrashRecord? = null
        val result = trash(nas).move(original, id, FileFacts(3, taken, "abc")) {
            stored = it
            assertEquals(setOf(original), nas.files.keys)
        }
        assertEquals(record(TrashState.MOVING, "abc"), stored)
        assertEquals(Done(MovedFile(record(sha = "abc"), movedAt)), result)
        assertEquals(mapOf(trashed to bytes.toList()), content(nas))
    }

    @Test
    fun `a move that cannot start changes nothing and stores nothing`() {
        fun kept(expected: KeptReason, nas: FakeNas, path: String = original, id: String = this.id, facts: FileFacts? = null) {
            val before = content(nas) to nas.dirs.toSet()
            assertEquals(expected, reason(trash(nas).move(path, id, facts) { throw AssertionError("stored") }))
            assertEquals(before, content(nas) to nas.dirs.toSet())
        }
        kept(KeptReason.ROOT_MISSING, FakeNas())
        kept(KeptReason.MISSING, FakeNas().apply { dirs += listOf("/home", root) })
        kept(KeptReason.NOT_A_FILE, withOriginal().apply { dirs += "$root/2026/b.jpg" }, "$root/2026/b.jpg")
        kept(KeptReason.NOT_A_FILE, withOriginal().apply { links["$root/2026/b.jpg"] = original }, "$root/2026/b.jpg")
        kept(KeptReason.LINK_IN_PATH, withOriginal().apply { links["$root/alias"] = "$root/2026" }, "$root/alias/a.jpg")
        kept(KeptReason.NOT_MEDIA, withOriginal().apply { put("$root/2026/a.pdf", bytes) }, "$root/2026/a.pdf")
        kept(KeptReason.INVALID_PATH, withOriginal().apply { put("/home/a.jpg", bytes) }, "/home/a.jpg")
        kept(KeptReason.INVALID_PATH, inTrash(), "$root/#recycle/a.jpg")
        kept(KeptReason.INVALID_PATH, inTrash(), "$root/.recycle/a.jpg")
        kept(KeptReason.INVALID_PATH, inTrash(), trashed)
        kept(KeptReason.INVALID_PATH, withOriginal(), id = "..")
        kept(KeptReason.CHANGED, withOriginal(), facts = FileFacts(4, taken))
        kept(KeptReason.CHANGED, withOriginal(), facts = FileFacts(3, movedAt))
        kept(KeptReason.UNREADABLE, withOriginal().apply { statErrors += original })
        kept(KeptReason.LINK_IN_PATH, withOriginal().apply { dirs += "/elsewhere"; links[trashDir] = "/elsewhere" })
        kept(KeptReason.NO_FOLDER, withOriginal().apply { dirs += listOf(trashDir, folder) })
    }

    @Test
    fun `attributes that the NAS does not give are never filled in`() {
        for (node in listOf(
            RemoteNode(RemoteNodeType.UNKNOWN, 3, taken), RemoteNode(RemoteNodeType.FILE, null, taken), RemoteNode(RemoteNodeType.FILE, 3, null),
        )) {
            val nas = withOriginal()
            val base = nas.connect()
            val vague = object : RemoteFs by base {
                override fun lstat(path: String) = if (path == original) node else base.lstat(path)
            }
            assertEquals(KeptReason.UNREADABLE, reason(NasTrash(vague, listOf(root)).move(original, id) { throw AssertionError() }))
        }
    }

    @Test
    fun `the backup folder itself may be a link and the trash is used again`() {
        val nas = FakeNas().apply {
            now = taken
            put("/disk/photos/2026/a.jpg", bytes)
            dirs += listOf("/home", "/disk/photos/.photo-manager-trash")
            links[root] = "/disk/photos"
        }
        assertTrue(trash(nas).move(original, id) {} is Done)
        assertEquals(setOf("/disk/photos/.photo-manager-trash/$id/a.jpg"), nas.files.keys)
    }

    @Test
    fun `a record that cannot be stored stops the move`() {
        val nas = withOriginal()
        val error = IllegalStateException("database")
        assertSame(error, assertThrows<IllegalStateException> { trash(nas).move(original, id) { throw error } })
        assertEquals(setOf(original), nas.files.keys)
        assertFalse(folder in nas.dirs)
    }

    @Test
    fun `a failed move keeps the file, says so and never removes it`() {
        val failures = listOf<(FakeNas) -> RemoteFs>(
            { nas -> nas.faults[Change.MOVE_FILE] = Fault.REFUSED; nas.connect() },
            // Like both tested servers: another disk, no space or a target that exists gives only FAILURE.
            { nas -> moving(nas.connect()) { _, _ -> throw ChangeFailedException("FAILURE") } },
        )
        for (failure in failures) {
            val nas = withOriginal()
            val remote = Losing(failure(nas), Int.MAX_VALUE, false)
            assertEquals(KeptReason.REFUSED, reason(NasTrash(remote, listOf(root)).move(original, id) {}))
            assertEquals(mapOf(original to bytes.toList()), content(nas))
            assertEquals(0, remote.removes)
            assertEquals(1, remote.moves)
            assertFalse(folder in nas.dirs)
        }
    }

    @Test
    fun `regression - a target that appears during the move is a refusal only after a look at both places`() {
        val nas = withOriginal()
        val base = nas.connect()
        val remote = moving(base) { _, to ->
            nas.put(to, byteArrayOf(9))
            throw ChangeFailedException("FAILURE")
        }
        assertEquals(KeptReason.REFUSED, reason(NasTrash(remote, listOf(root)).move(original, id) {}))
        assertEquals(mapOf(original to bytes.toList(), trashed to listOf<Byte>(9)), content(nas))
    }

    @Test
    fun `an answer that is not proven by both places stays unknown`() {
        fun seen(answer: Exception?, change: (FakeNas) -> Unit): MoveCheck? {
            val nas = withOriginal()
            val remote = moving(nas.connect()) { _, _ ->
                change(nas)
                answer?.let { throw it }
            }
            return (NasTrash(remote, listOf(root)).move(original, id) {} as Unknown).seen
        }
        val failed = ChangeFailedException("FAILURE")
        val timeout = RemoteFsException("timeout")
        val both: (FakeNas) -> Unit = { it.files[trashed] = bytes; it.times[trashed] = taken }
        // No answer: the move can still come, although nothing is moved yet.
        assertEquals(MoveCheck.NOT_MOVED, seen(timeout) {})
        assertEquals(MoveCheck.NOT_MOVED, seen(null) {})
        for (answer in listOf(failed, timeout, null)) {
            assertEquals(MoveCheck.BOTH, seen(answer, both))
            assertEquals(MoveCheck.LOST, seen(answer) { it.files -= original })
            assertEquals(MoveCheck.WAIT, seen(answer) { it.statErrors += original })
        }
    }

    @Test
    fun `a move without an answer that is done counts as done`() {
        val nas = withOriginal()
        val base = nas.connect()
        val remote = moving(base) { from, to ->
            base.moveFile(from, to)
            throw RemoteFsException("timeout")
        }
        assertTrue(NasTrash(remote, listOf(root)).move(original, id) {} is Done)
    }

    @Test
    fun `a lost connection at any request of a move loses nothing and gives no wrong result`() {
        eachLoss(::withOriginal) { nas, remote, lost ->
            var stored = false
            val result = NasTrash(remote, listOf(root)).move(original, id) { stored = true }
            val moved = trashed in nas.files
            assertEquals(listOf(bytes.toList()), content(nas).values.toList())
            assertEquals(0, remote.removes)
            assertTrue(remote.moves <= 1)
            when (result) {
                is Done -> assertTrue(moved)
                is Kept -> assertTrue(lost && !moved && !stored)
                is Unknown -> assertTrue(lost && stored)
            }
            if (stored) assertEquals(if (moved) MoveCheck.MOVED else MoveCheck.NOT_MOVED, trash(nas).checkMove(record(TrashState.MOVING)))
        }
    }

    // --- what a later look tells ---

    @Test
    fun `the look at both places follows the table of the design`() {
        fun check(old: ByteArray?, oldTime: Instant = taken, new: ByteArray? = null, newTime: Instant = taken, other: FakeNas.() -> Unit = {}): MoveCheck {
            val nas = FakeNas().apply { dirs += listOf("/home", root) }
            old?.let { nas.put(original, it); nas.times[original] = oldTime }
            new?.let { nas.put(trashed, it); nas.times[trashed] = newTime }
            nas.other()
            return trash(nas).checkMove(record(TrashState.MOVING))
        }
        val changed = byteArrayOf(3, 2, 1)
        assertEquals(MoveCheck.MOVED, check(null, new = bytes))
        assertEquals(MoveCheck.NOT_MOVED, check(bytes))
        assertEquals(MoveCheck.BOTH, check(bytes, new = bytes))
        assertEquals(MoveCheck.BOTH, check(bytes, movedAt, bytes))
        assertEquals(MoveCheck.BOTH, check(bytes, taken, bytes, movedAt))
        assertEquals(MoveCheck.MOVED, check(changed, movedAt, bytes))
        assertEquals(MoveCheck.MOVED, check(byteArrayOf(1), taken, bytes))
        assertEquals(MoveCheck.NOT_MOVED, check(bytes, taken, changed, movedAt))
        assertEquals(MoveCheck.LOST, check(null))
        assertEquals(MoveCheck.LOST, check(null, new = bytes, newTime = movedAt))
        assertEquals(MoveCheck.LOST, check(bytes, movedAt))
        assertEquals(MoveCheck.WAIT, check(bytes) { statErrors += trashDir })
        assertEquals(MoveCheck.WAIT, check(null, new = bytes) { dirs += "$root/2026"; statErrors += original })
        assertEquals(MoveCheck.WAIT, check(null) { dirs -= root })
        assertEquals(MoveCheck.WAIT, check(null, new = bytes) { links["$root/2026"] = "/home" })
    }

    @Test
    fun `a record of another backup folder rests`() {
        val nas = inTrash()
        val before = content(nas)
        val other = trash(nas, listOf("/home/other"))
        assertEquals(MoveCheck.WAIT, other.checkMove(record()))
        assertEquals(RemoveCheck.WAIT, other.checkRemove(record()))
        assertEquals(MoveCheck.WAIT, other.checkRestore(record(), original))
        assertEquals(KeptReason.INVALID_PATH, reason(other.verify(record())))
        assertEquals(KeptReason.INVALID_PATH, reason(other.restore(record()) { throw AssertionError() }))
        assertEquals(KeptReason.INVALID_PATH, reason(other.remove(verified(nas), record()) { throw AssertionError() }))
        assertFalse(other.removeFolder(record()))
        assertNull(other.folderTime(record()))
        assertEquals(before, content(nas))
    }

    // --- permanent remove ---

    @Test
    fun `only the recorded file is removed, once, and only its own empty folder after it`() {
        val nas = inTrash()
        val others = content(nas) - trashed
        val proof = verified(nas)
        val trash = trash(nas)
        assertFalse(trash.removeFolder(record()))
        var stored = false
        assertEquals(Done(Unit), trash.remove(proof, record()) { stored = trashed in nas.files })
        assertTrue(stored)
        assertEquals(others, content(nas))
        assertEquals(RemoveCheck.REMOVED, trash.checkRemove(record(TrashState.REMOVING)))
        assertTrue(trash.removeFolder(record()))
        assertTrue(trash.removeFolder(record()))
        assertTrue(trashDir in nas.dirs && folder !in nas.dirs)
        assertEquals(others, content(nas))
        nas.put(trashed, bytes)
        assertEquals(KeptReason.RECORD_CHANGED, reason(trash.remove(proof, record()) { throw AssertionError("twice") }))
    }

    @Test
    fun `everything that does not fit the record is left alone`() {
        fun left(expected: KeptReason, record: TrashRecord = record(), change: FakeNas.() -> Unit = {}) {
            val nas = inTrash().apply(change)
            val before = content(nas) to nas.dirs.toSet()
            assertEquals(expected, reason(trash(nas).verify(record)))
            assertEquals(before, content(nas) to nas.dirs.toSet())
        }
        left(KeptReason.CHANGED) { files[trashed] = byteArrayOf(1, 2) }
        left(KeptReason.CHANGED) { times[trashed] = movedAt }
        left(KeptReason.CHANGED) { files[trashed] = byteArrayOf(1, 2, 4) }
        left(KeptReason.NO_HASH, record(sha = null))
        left(KeptReason.MISSING) { files -= trashed }
        left(KeptReason.ROOT_MISSING) { dirs -= root }
        left(KeptReason.NOT_A_FILE) { files -= trashed; links[trashed] = "$root/2026/other.jpg" }
        left(KeptReason.NOT_A_FILE) { files -= trashed; dirs += trashed }
        left(KeptReason.LINK_IN_PATH) { dirs -= folder; links[folder] = "$root/2026" }
        left(KeptReason.LINK_IN_PATH) { dirs -= trashDir; links[trashDir] = "$root/2026" }
        left(KeptReason.UNREADABLE) { statErrors += trashed }
        left(KeptReason.NOT_MEDIA, record().copy(originalPath = "$root/2026/a.pdf", name = "a.pdf")) { put("$folder/a.pdf", bytes) }
        left(KeptReason.INVALID_PATH, record().copy(name = "../../2026/other.jpg"))
        left(KeptReason.INVALID_PATH, record().copy(id = "../2026"))
        left(KeptReason.INVALID_PATH, record().copy(originalPath = "$root/#recycle/a.jpg"))
        for (state in TrashState.entries - TrashState.TRASHED) left(KeptReason.NOT_IN_TRASH, record(state))
    }

    @Test
    fun `a file that changes while it is read is not verified`() {
        val nas = inTrash()
        val trash = trash(nas)
        assertEquals(KeptReason.CHANGED, reason(trash.verify(record()) { nas.times[trashed] = movedAt }))
        val stop = IllegalStateException("stopped")
        nas.times[trashed] = taken
        assertSame(stop, assertThrows<IllegalStateException> { trash.verify(record()) { throw stop } })
    }

    @Test
    fun `a change after the full read stops the remove`() {
        fun left(expected: KeptReason, current: TrashRecord? = record(), change: FakeNas.() -> Unit = {}) {
            val nas = inTrash()
            val proof = verified(nas)
            nas.change()
            val before = content(nas)
            assertEquals(expected, reason(trash(nas).remove(proof, current) { throw AssertionError("stored") }))
            assertEquals(before, content(nas))
        }
        left(KeptReason.RECORD_CHANGED, null)
        left(KeptReason.RECORD_CHANGED, record(TrashState.RESTORING))
        left(KeptReason.RECORD_CHANGED, record(sha = "other"))
        left(KeptReason.CHANGED) { files[trashed] = byteArrayOf(1) }
        left(KeptReason.CHANGED) { times[trashed] = movedAt }
        left(KeptReason.MISSING) { files -= trashed }
        left(KeptReason.LINK_IN_PATH) { dirs -= folder; links[folder] = "$root/2026" }
        left(KeptReason.ROOT_MISSING) { dirs -= root }
    }

    @Test
    fun `a remove that cannot be stored is not sent, and a refused one keeps the file`() {
        val nas = inTrash()
        val before = content(nas)
        val error = IllegalStateException("database")
        assertSame(error, assertThrows<IllegalStateException> { trash(nas).remove(verified(nas), record()) { throw error } })
        nas.faults[Change.REMOVE_FILE] = Fault.REFUSED
        assertEquals(KeptReason.REFUSED, reason(trash(nas).remove(verified(nas), record()) {}))
        assertEquals(before, content(nas))
    }

    @Test
    fun `a lost connection at any request of a remove gives no wrong result`() {
        eachLoss(::inTrash) { nas, remote, lost ->
            val others = content(nas) - trashed
            val trash = NasTrash(remote, listOf(root))
            var stored = false
            val verified = trash.verify(record())
            val result = if (verified is Done) trash.remove(verified.value, record()) { stored = true } else verified
            val gone = trashed !in nas.files
            when (result) {
                is Done -> assertTrue(gone)
                is Kept -> assertTrue(lost && !gone && !stored)
                is Unknown -> assertTrue(lost && stored)
            }
            assertEquals(others, content(nas) - trashed)
            assertTrue(remote.removes <= 1)
            assertEquals(if (gone) RemoveCheck.REMOVED else RemoveCheck.STILL_THERE, trash(nas).checkRemove(record(TrashState.REMOVING)))
        }
    }

    @Test
    fun `a file that is gone together with its folder proves no remove`() {
        fun check(change: FakeNas.() -> Unit) = trash(inTrash().apply(change)).checkRemove(record(TrashState.REMOVING))
        assertEquals(RemoveCheck.NOT_FOUND, check { files -= trashed; dirs -= folder })
        assertEquals(RemoveCheck.NOT_FOUND, check { files.clear(); dirs.removeIf { it.startsWith("$root/") } })
        assertEquals(RemoveCheck.WAIT, check { files.clear(); dirs -= root })
        assertEquals(RemoveCheck.WAIT, check { statErrors += trashed })
        assertEquals(RemoveCheck.WAIT, check { files -= trashed; dirs -= folder; links[folder] = "$root/2026" })
        assertEquals(RemoveCheck.STILL_THERE, check { files -= trashed; links[trashed] = original })
        assertEquals(RemoveCheck.STILL_THERE, check { files[trashed] = byteArrayOf(9) })
    }

    @Test
    fun `the folder stays when anything is in it or when it is not certain that it is gone`() {
        fun remove(change: FakeNas.() -> Unit): Pair<Boolean, FakeNas> {
            val nas = inTrash().apply { files -= trashed }.apply(change)
            val before = content(nas)
            return (trash(nas).removeFolder(record()) to nas).also { assertEquals(before, content(nas)) }
        }
        for (inside in listOf("$folder/b.jpg", "$folder/@eaDir/a.jpg/SYNOPHOTO_THUMB_M.jpg")) {
            val (removed, nas) = remove { put(inside, bytes) }
            assertFalse(removed)
            assertTrue(folder in nas.dirs)
        }
        val (removed, nas) = remove { dirs -= folder; links[folder] = "/home/empty"; dirs += "/home/empty" }
        assertTrue(!removed && folder in nas.links && "/home/empty" in nas.dirs)
        assertFalse(remove { dirs -= root }.first)
        assertFalse(remove { dirs -= folder; dirs -= trashDir }.first)
        assertFalse(remove { faults[Change.REMOVE_EMPTY_DIR] = Fault.LOST_AFTER }.first)
        assertTrue(remove { dirs -= folder }.first)
    }

    // --- hash ---

    @Test
    fun `the first hash is of the file that is there and only when it fits the record`() {
        val nas = inTrash()
        assertEquals(Done(Sha256.of(bytes)), trash(nas).hash(record(sha = null)))
        assertEquals(KeptReason.NOT_IN_TRASH, reason(trash(nas).hash(record(TrashState.MOVING, null))))
        nas.times[trashed] = movedAt
        assertEquals(KeptReason.CHANGED, reason(trash(nas).hash(record(sha = null))))
    }

    @Test
    fun `a read that stops early gives no hash`() {
        val nas = inTrash()
        val base = nas.connect()
        val short = object : RemoteFs by base {
            override fun openRead(path: String, offset: Long) = bytes.copyOf(2).inputStream()
        }
        assertEquals(KeptReason.CHANGED, reason(NasTrash(short, listOf(root)).hash(record(sha = null))))
    }

    // --- restore ---

    @Test
    fun `a restore makes the missing folders and puts the file back`() {
        val nas = inTrash().apply {
            files -= "$root/2026/other.jpg"
            dirs -= "$root/2026"
        }
        val targets = mutableListOf<String>()
        assertEquals(Done(original), trash(nas).restore(record(sha = null)) { targets += it })
        assertEquals(listOf(original), targets)
        assertEquals(bytes.toList(), nas.files[original]!!.toList())
        assertEquals(taken, nas.times[original])
        assertFalse(trashed in nas.files)
        assertTrue(trash(nas).removeFolder(record()))
    }

    @Test
    fun `a restore never overwrites`() {
        val nas = inTrash().apply {
            put(original, byteArrayOf(7))
            links["$root/2026/a (1).jpg"] = "/none"
        }
        assertEquals(Done("$root/2026/a (2).jpg"), trash(nas).restore(record()) {})
        assertEquals(listOf<Byte>(7), nas.files[original]!!.toList())
        assertTrue("$root/2026/a (1).jpg" in nas.links)
    }

    @Test
    fun `a name that is taken at the last moment gives a new name, not too often`() {
        for (always in listOf(false, true)) for (error in listOf(ChangeFailedException("FAILURE"), ChangeRefusedException("exists"))) {
            val nas = inTrash()
            val base = nas.connect()
            var first = true
            val remote = moving(base) { from, to ->
                if (!first && !always) return@moving base.moveFile(from, to)
                first = false
                nas.put(to, byteArrayOf(7))
                throw error
            }
            val targets = mutableListOf<String>()
            val result = NasTrash(remote, listOf(root)).restore(record()) { targets += it }
            if (always) {
                assertEquals(KeptReason.REFUSED, reason(result))
                assertEquals(3, targets.size)
                assertTrue(trashed in nas.files)
            } else {
                assertEquals(Done("$root/2026/a (1).jpg"), result)
                assertEquals(listOf(original, "$root/2026/a (1).jpg"), targets)
            }
            assertEquals(listOf<Byte>(7), nas.files[original]!!.toList())
        }
    }

    @Test
    fun `a restore that cannot be done keeps the file in the trash`() {
        fun kept(expected: KeptReason, record: TrashRecord = record(), change: FakeNas.() -> Unit = {}) {
            val nas = inTrash().apply(change)
            val before = content(nas)
            assertEquals(expected, reason(trash(nas).restore(record) { throw AssertionError("stored") }))
            assertEquals(before, content(nas))
        }
        kept(KeptReason.CHANGED) { times[trashed] = movedAt }
        kept(KeptReason.MISSING) { files -= trashed }
        kept(KeptReason.ROOT_MISSING) { dirs -= root }
        kept(KeptReason.LINK_IN_PATH) { dirs -= "$root/2026"; links["$root/2026"] = "/home" }
        kept(KeptReason.NO_FOLDER, record().copy(originalPath = "$root/new/a.jpg")) { faults[Change.MAKE_DIR] = Fault.REFUSED }
        kept(KeptReason.INVALID_PATH, record().copy(originalPath = "$root/.recycle/a.jpg"))
        kept(KeptReason.NOT_IN_TRASH, record(TrashState.REMOVING))
    }

    @Test
    fun `a lost connection at any request of a restore loses nothing and gives no wrong result`() {
        val start = { inTrash().apply { dirs -= "$root/2026"; files -= "$root/2026/other.jpg" } }
        eachLoss(start) { nas, remote, lost ->
            val others = content(nas) - trashed
            var target: String? = null
            val result = NasTrash(remote, listOf(root)).restore(record()) { target = it }
            val restored = original in nas.files
            assertEquals(others + ((if (restored) original else trashed) to bytes.toList()), content(nas))
            assertTrue(remote.removes == 0 && remote.moves <= 1)
            when (result) {
                is Done -> assertTrue(restored)
                is Kept -> assertTrue(lost && !restored && target == null)
                is Unknown -> assertTrue(lost && target != null)
            }
            target?.let {
                val expected = if (restored) MoveCheck.MOVED else MoveCheck.NOT_MOVED
                assertEquals(expected, trash(nas).checkRestore(record(TrashState.RESTORING), it))
            }
        }
    }

    @Test
    fun `a restore is only looked up at a name that it can have given`() {
        val nas = inTrash()
        for (path in listOf("$root/2026/other.jpg", "$root/b/a.jpg", "$root/2026/../a.jpg")) {
            assertEquals(MoveCheck.WAIT, trash(nas).checkRestore(record(), path))
        }
        assertEquals(MoveCheck.NOT_MOVED, trash(nas).checkRestore(record(), "$root/2026/a (1).jpg"))
    }

    // --- clock of the NAS ---

    @Test
    fun `the clock is read from a folder that is removed again`() {
        val nas = inTrash()
        val before = content(nas) to nas.dirs.toSet()
        assertEquals(movedAt, trash(nas).readClock(root))
        assertEquals(before, content(nas) to nas.dirs.toSet())
    }

    @Test
    fun `no clock without a trash, a real folder or a time`() {
        assertNull(trash(withOriginal()).readClock(root))
        assertNull(trash(inTrash()).readClock("/home"))
        assertNull(trash(inTrash().apply { dirs -= trashDir; links[trashDir] = "/home" }).readClock(root))
        assertNull(trash(inTrash().apply { now = null }).readClock(root))
        assertNull(trash(inTrash().apply { faults[Change.MAKE_DIR] = Fault.LOST_AFTER }).readClock(root))
        assertNotNull(trash(inTrash().apply { faults[Change.REMOVE_EMPTY_DIR] = Fault.REFUSED }).readClock(root))
    }
}
