// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.ContentIndexEntity
import io.github.dewitweb.nasbackup.app.data.DELETED_IN_APP
import io.github.dewitweb.nasbackup.app.data.DELETED_IN_APP_ACKNOWLEDGED
import io.github.dewitweb.nasbackup.app.data.IMPORTED_PREFIX
import io.github.dewitweb.nasbackup.app.data.IMPORT_UNSETTLED
import io.github.dewitweb.nasbackup.app.data.IntentOrigin
import io.github.dewitweb.nasbackup.app.data.IntentState
import io.github.dewitweb.nasbackup.app.delete.PendingNasDelete
import io.github.dewitweb.nasbackup.app.gallery.PhonePresenceIndex
import io.github.dewitweb.nasbackup.app.source.MediaExclusions
import io.github.dewitweb.nasbackup.app.source.ExcludedPhoto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DifferencesIndexTest {
    @Test
    fun `indexed physical paths are view only and do not duplicate tracked paths`() {
        val row = row("a", BackupStatus.DONE)
        val snapshot = DifferencesIndex.build(
            listOf(row), listOf(ContentIndexEntity("s", "/p/other.jpg", 1)), null, null, SCOPE, emptyList(),
            listOf("/p/a.jpg", "/p/other.jpg", "/p/third.jpg", "/p/third.jpg"),
        )
        assertEquals(3, snapshot.entries.size)
        assertEquals(DiffSide.UNKNOWN, snapshot.entries.single { it.nasPath == "/p/third.jpg" }.side)
        assertNull(snapshot.entries.single { it.nasPath == "/p/third.jpg" }.row)
    }

    private fun row(key: String, status: BackupStatus, lastError: String? = null) = BackupFileEntity(
        key = key, source = "media", uri = "content://$key", name = "$key.jpg", relativePath = "DCIM", size = 1, modifiedAt = 1,
        capturedAt = 1, status = status, sha256 = "s-$key", remotePath = "/p/$key.jpg", lastError = lastError,
    )

    @Test
    fun `OK on an own delete that is gone from both does not change what a refresh saw`() {
        fun seen(marker: String) = RowFingerprint.of(row("c", BackupStatus.BOTH_GONE, marker))
        assertEquals(seen(DELETED_IN_APP), seen(DELETED_IN_APP_ACKNOWLEDGED))
    }

    private val rows = listOf(
        row("a", BackupStatus.DONE),
        row("b", BackupStatus.NAS_GONE),
        row("c", BackupStatus.PHONE_GONE, DELETED_IN_APP),
        row("d", BackupStatus.PENDING),
        row("e", BackupStatus.BOTH_GONE),
    )
    private val onNas = setOf("/p/a.jpg", "/p/c.jpg")

    private fun phone(rows: List<BackupFileEntity>) = PhoneEvidence(
        generation = 1, at = 5, presence = PhonePresenceIndex(setOf("/p/a.jpg", "/p/b.jpg"), setOf("/p/c.jpg", "/p/e.jpg")),
        rows = rows.associate { it.key to RowFingerprint.of(it) },
    )

    private fun nas(rows: List<BackupFileEntity>, scope: String = SCOPE) = NasEvidence(
        scope, at = 7, facts = rows.filter { it.remotePath != null }.associate { it.key to NasFact(it.key, it.remotePath!!, it.sha256, it.status, it.remotePath in onNas) },
    )

    private fun build(
        rows: List<BackupFileEntity> = this.rows,
        phone: PhoneEvidence? = phone(this.rows),
        nas: NasEvidence? = nas(this.rows),
        scope: String? = SCOPE,
        index: List<ContentIndexEntity> = emptyList(),
        intents: List<PendingNasDelete> = emptyList(),
    ) = DifferencesIndex.build(rows, index, phone, nas, scope, intents)

    private fun DiffSnapshot.of(id: String) = entries.single { it.id == id }

    @Test
    fun `one refresh classifies what its own NAS check moved, and nothing else that moved`() {
        val scanned = listOf(row("a", BackupStatus.DONE), row("e", BackupStatus.BOTH_GONE), row("f", BackupStatus.DONE), row("g", BackupStatus.DONE))
        val checked = listOf(
            row("a", BackupStatus.NAS_GONE),
            row("e", BackupStatus.PHONE_GONE),
            // Same move, but the phone file changed meanwhile: not the file the scan saw.
            row("f", BackupStatus.NAS_GONE).copy(size = 2),
            // A phone-side move is never the NAS check's.
            row("g", BackupStatus.PHONE_GONE),
        )
        val presence = PhonePresenceIndex(setOf("/p/a.jpg", "/p/f.jpg", "/p/g.jpg"), setOf("/p/e.jpg"))
        val phone = PhoneEvidence(generation = 1, at = 5, presence = presence, rows = scanned.associate { it.key to RowFingerprint.of(it) })
        val nas = NasEvidence(
            SCOPE, at = 7, facts = checked.associate { it.key to NasFact(it.key, it.remotePath!!, it.sha256, it.status, it.key in setOf("e", "g")) },
        )

        val snap = build(rows = checked, phone = phone.afterNasCheck(scanned, checked, nas), nas = nas)
        assertEquals(DiffSide.PHONE_ONLY, snap.of("a").side)
        assertEquals(DiffSide.NAS_ONLY, snap.of("e").side)
        assertEquals(DiffReason.PHONE_UNKNOWN, snap.of("f").reason)
        assertEquals(DiffReason.PHONE_UNKNOWN, snap.of("g").reason)
        // The scan alone does not prove the moved rows.
        assertEquals(DiffReason.PHONE_UNKNOWN, build(rows = checked, phone = phone, nas = nas).of("a").reason)
    }

    @Test
    fun `sides need fresh proof from both NAS and phone for the same row`() {
        val snap = build(index = listOf(ContentIndexEntity("x", "/p/x.jpg", 1, 1)))
        assertEquals(DiffSide.BOTH, snap.of("a").side)
        assertEquals(DiffSide.PHONE_ONLY, snap.of("b").side)
        assertEquals(DiffSide.NAS_ONLY, snap.of("c").side)
        assertTrue(snap.of("c").deletedInApp)
        assertEquals(1, snap.intentionalNasOnly)
        assertEquals(DiffReason.NOT_BACKED_UP, snap.of("d").reason)
        assertEquals(DiffReason.BOTH_MISSING, snap.of("e").reason)
        assertEquals(DiffSide.UNKNOWN, snap.of("e").side)
        assertEquals(DiffReason.NO_PHONE_RECORD, snap.of("nas:/p/x.jpg").reason)
        assertEquals(7L, snap.checkedAt)
        assertEquals(false, snap.nasInventoryComplete)
        assertEquals(SCOPE, snap.scope)
    }

    @Test
    fun `without current evidence everything is unknown, never phone-only or NAS-only`() {
        val none = build(phone = null, nas = null)
        assertEquals(rows.size, none.count(DiffSide.UNKNOWN))
        assertNull(none.checkedAt)

        val otherNas = build(scope = "other")
        assertNull(otherNas.scope)
        assertEquals(DiffReason.NOT_VERIFIED, otherNas.of("a").reason)
        assertEquals(0, otherNas.count(DiffSide.NAS_ONLY))

        val changed = rows.map { if (it.key == "c") it.copy(sha256 = "new") else it }
        assertEquals(DiffSide.UNKNOWN, build(rows = changed).of("c").side)

        val rescanned = rows.map { if (it.key == "b") it.copy(status = BackupStatus.DONE) else it }
        assertEquals(DiffSide.UNKNOWN, build(rows = rescanned, nas = nas(rows)).of("b").side)
    }

    @Test
    fun `a queued NAS delete is a badge, not a reason`() {
        val intent = PendingNasDelete(
            "i", listOf("c"), "/p/c.jpg", "c.jpg", 1, IntentOrigin.NAS_ONLY, IntentState.WAITING, null, null, false, 1, 1,
        )
        val entry = build(intents = listOf(intent)).of("c")
        assertEquals("i", entry.intentId)
        assertEquals(DiffReason.PHONE_MISSING, entry.reason)
        assertNull(build(intents = listOf(intent.copy(state = IntentState.DONE))).of("c").intentId)
    }

    @Test
    fun `a saved comparison shows indexed physical paths once as unknown and never saves them`() {
        val saved = requireNotNull(DifferencesIndex.comparison(rows, emptyList(), phone(rows), nas(rows), SCOPE))
        val physical = listOf("/p/a.jpg", "/p/x.jpg", "/p/x.jpg")
        val shown = DifferencesIndex.saved(rows, emptyList(), SCOPE, emptyList(), saved, physical)

        assertTrue(shown.cached)
        assertEquals(rows.size + 1, shown.entries.size)
        assertEquals(build().of("a").side, shown.of("a").side)
        val extra = shown.of("nas:/p/x.jpg")
        assertEquals(DiffSide.UNKNOWN, extra.side)
        assertNull(extra.row)
        assertEquals(saved.rows.keys, SavedComparison.of(shown).rows.keys)
        assertNull(DifferenceGroup.of(DiffSide.UNKNOWN, shown.entries, "nas:/p/x.jpg")?.items?.firstOrNull { it.id == "nas:/p/x.jpg" })

        val otherNas = DifferencesIndex.saved(rows, emptyList(), "other", emptyList(), saved, listOf("/p/x.jpg"))
        assertEquals(DiffCacheProblem.SCOPE_CHANGED, otherNas.cacheProblem)
        assertEquals(false, otherNas.cached)
        assertTrue(otherNas.entries.all { it.side == DiffSide.UNKNOWN })
    }

    @Test
    fun `a partial NAS check must not replace the saved comparison`() {
        val checked = nas(rows)
        assertTrue(DifferencesIndex.completeNasCheck(rows, checked))
        assertEquals(false, DifferencesIndex.completeNasCheck(rows, checked.copy(facts = checked.facts - "a")))
        assertEquals(false, DifferencesIndex.completeNasCheck(rows.map { if (it.key == "c") it.copy(sha256 = "new") else it }, checked))
    }

    @Test
    fun `authoritative proof checks raw evidence current rows scope and the latest phone scan`() {
        val original = rows.first()
        val checked = nas(rows)
        val scanned = phone(rows)
        val fingerprints = rows.associate { it.key to RowFingerprint.of(it) }
        fun valid(
            scope: String? = SCOPE, current: List<BackupFileEntity> = rows,
            evidence: NasEvidence? = checked, latest: PhoneEvidence? = scanned,
        ) = DifferencesIndex.currentProof(scope, 7, 5, DiffSide.BOTH, original, scanned, evidence, fingerprints, current, latest)

        assertTrue(valid())
        assertEquals(false, valid(scope = "other"))
        assertEquals(false, valid(evidence = null))
        assertEquals(false, valid(current = rows.map { if (it.key == "a") it.copy(uri = "content://changed") else it }))
        assertEquals(false, valid(latest = scanned.copy(generation = 2, presence = PhonePresenceIndex(emptySet(), setOf("/p/a.jpg")))))
    }

    @Test
    fun `scan proof accepts verified NAS status moves but not other row changes`() {
        val original = row("a", BackupStatus.DONE)
        val moved = original.copy(status = BackupStatus.NAS_GONE)
        val fact = NasEvidence(SCOPE, 7, mapOf("a" to NasFact("a", "/p/a.jpg", original.sha256, BackupStatus.NAS_GONE, false)))
        val scan = phone(listOf(original))
        val adjusted = scan.afterNasCheck(listOf(original), listOf(moved), fact)
        assertTrue(DifferencesIndex.completePhoneScan(listOf(moved), adjusted))
        assertTrue(DifferencesIndex.comparison(listOf(moved), emptyList(), adjusted, fact, SCOPE) != null)
        val changed = moved.copy(relativePath = "changed")
        val notAdjusted = scan.afterNasCheck(listOf(original), listOf(changed), fact)
        assertEquals(false, DifferencesIndex.completePhoneScan(listOf(changed), notAdjusted))
    }

    private fun fresh(key: String, status: BackupStatus = BackupStatus.PENDING, lastError: String? = null) =
        row(key, status, lastError).copy(sha256 = null, remotePath = null, size = 50)

    private fun seen(vararg rows: BackupFileEntity) = rows.associate { it.key to RowFingerprint.of(it) }

    private fun side(row: BackupFileEntity, seen: Map<String, RowFingerprint>, vararg others: BackupFileEntity) =
        DifferencesIndex.build(listOf(row, *others), emptyList(), null, null, SCOPE, emptyList(), seen = seen).of(row.key).side

    @Test
    fun `a file the last scan saw and without a known backup is not backed up, also without other proof`() {
        val pending = fresh("n")
        val failed = fresh("f", BackupStatus.FAILED, "disk full")
        val snap = DifferencesIndex.build(listOf(pending, failed), emptyList(), null, null, null, emptyList(), seen = seen(pending, failed))
        assertEquals(DiffSide.NOT_BACKED_UP, snap.of("n").side)
        assertNull(snap.of("n").reason)
        assertEquals(DiffSide.NOT_BACKED_UP, snap.of("f").side)
        assertEquals(DiffReason.BACKUP_FAILED, snap.of("f").reason)
        assertEquals(2, snap.count(DiffSide.NOT_BACKED_UP))
        assertNull(snap.scannedAt)
    }

    @Test
    fun `a file not surely on the phone or not surely without backup stays unknown`() {
        val pending = fresh("n")
        assertEquals(DiffSide.NOT_BACKED_UP, side(pending, seen(pending)))
        // Its row stayed for a new backup, but the scan did not see the file.
        val again = pending.copy(sha256 = "s")
        assertEquals(DiffSide.UNKNOWN, side(again, seen(fresh("other"))))
        assertEquals(DiffSide.UNKNOWN, side(pending.copy(modifiedAt = 2), seen(pending)))
        val withPath = pending.copy(remotePath = "/p/n.jpg")
        assertEquals(DiffSide.UNKNOWN, side(withPath, seen(withPath)))
        val excluded = fresh("n", BackupStatus.EXCLUDED)
        assertEquals(DiffSide.UNKNOWN, side(excluded, seen(excluded)))
        val folder = pending.copy(source = "folder")
        assertEquals(DiffSide.UNKNOWN, side(folder, seen(folder)))
        val marked = fresh("n", BackupStatus.FAILED, DELETED_IN_APP)
        assertEquals(DiffSide.UNKNOWN, side(marked, seen(marked)))
    }

    @Test
    fun `a file that can be a moved or restored backed-up file stays unknown`() {
        val pending = fresh("n")
        val unsettled = row(IMPORTED_PREFIX + "media:9", BackupStatus.PHONE_GONE, IMPORT_UNSETTLED).copy(size = pending.size)
        assertEquals(DiffSide.UNKNOWN, side(pending, seen(pending), unsettled))
        assertEquals(DiffSide.NOT_BACKED_UP, side(pending, seen(pending), unsettled.copy(size = 51)))
        assertEquals(DiffSide.UNKNOWN, side(pending, seen(pending), unsettled.copy(remotePath = null, status = BackupStatus.BOTH_GONE)))
        // Its backed-up file is gone from the phone; under a new id it can be back.
        assertEquals(DiffSide.UNKNOWN, side(pending, seen(pending), row("gone", BackupStatus.PHONE_GONE).copy(size = pending.size)))
        listOf(BackupStatus.DONE, BackupStatus.NAS_GONE).forEach { status ->
            val old = row("old", status).copy(size = pending.size)
            assertEquals(DiffSide.UNKNOWN, side(pending, seen(pending), old))
            assertEquals(DiffSide.NOT_BACKED_UP, side(pending, seen(pending, old), old))
        }
    }

    @Test
    fun `a file with the size of a known NAS file without a row stays unknown`() {
        val pending = fresh("n")
        fun side(index: Long, physical: Long) = DifferencesIndex.build(
            listOf(pending), listOf(ContentIndexEntity("s", "/p/x.jpg", index)), null, null, SCOPE, emptyList(),
            seen = seen(pending), physicalSizes = setOf(physical),
        ).of("n").side
        assertEquals(DiffSide.UNKNOWN, side(index = pending.size, physical = 1))
        assertEquals(DiffSide.UNKNOWN, side(index = 1, physical = pending.size))
        assertEquals(DiffSide.NOT_BACKED_UP, side(index = 1, physical = 1))

        val saved = requireNotNull(DifferencesIndex.comparison(rows, emptyList(), phone(rows), nas(rows), SCOPE))
        val shown = DifferencesIndex.saved(
            rows + pending, emptyList(), SCOPE, emptyList(), saved, seen = seen(pending), physicalSizes = setOf(pending.size),
        )
        assertEquals(DiffSide.UNKNOWN, shown.of("n").side)
    }

    @Test
    fun `a failed upload or a retry after the scan keeps the side, any other change does not`() {
        val pending = fresh("n")
        val failed = fresh("n", BackupStatus.FAILED, "disk full")
        assertEquals(DiffSide.NOT_BACKED_UP, side(failed, seen(pending)))
        assertEquals(DiffSide.NOT_BACKED_UP, side(pending, seen(failed)))
        assertEquals(DiffSide.UNKNOWN, side(failed.copy(modifiedAt = 2), seen(pending)))
        assertEquals(DiffSide.UNKNOWN, side(pending.copy(status = BackupStatus.EXCLUDED), seen(pending)))
        assertEquals(DiffSide.UNKNOWN, side(pending.copy(status = BackupStatus.DONE), seen(pending)))
        assertEquals(DiffSide.UNKNOWN, side(pending, seen(pending.copy(status = BackupStatus.EXCLUDED))))
    }

    @Test
    fun `next to a saved comparison the live side wins and is gone without a scan`() {
        val pending = fresh("n")
        val all = rows + pending
        val saved = requireNotNull(DifferencesIndex.comparison(all, emptyList(), phone(all), nas(all), SCOPE))
        // The comparison itself never has the live side.
        assertEquals(DiffSide.UNKNOWN, saved.rows.getValue("n").side)
        assertTrue(saved.rows.values.none { it.side == DiffSide.NOT_BACKED_UP })

        fun shown(seen: Map<String, RowFingerprint>) = DifferencesIndex.saved(all, emptyList(), SCOPE, emptyList(), saved, seen = seen)
        val live = shown(seen(*all.toTypedArray()))
        assertTrue(live.cached)
        assertEquals(DiffSide.NOT_BACKED_UP, live.of("n").side)
        assertEquals(DiffSide.BOTH, live.of("a").side)
        assertEquals(DiffSide.UNKNOWN, shown(emptyMap()).of("n").side)
        assertEquals(DiffReason.NOT_BACKED_UP, shown(emptyMap()).of("n").reason)
    }

    @Test
    fun `not backed up is never proof for an action`() {
        val pending = fresh("n")
        val all = rows + pending
        val fingerprints = all.associate { it.key to RowFingerprint.of(it) }
        listOf(pending, pending.copy(remotePath = "/p/a.jpg")).forEach { row ->
            assertEquals(
                false,
                DifferencesIndex.currentProof(SCOPE, 7, 5, DiffSide.NOT_BACKED_UP, row, phone(all), nas(all), fingerprints, all, phone(all)),
            )
        }
    }

    private companion object {
        const val SCOPE = "nas"
    }

    @Test
    fun `an excluded file is only marked and keeps its side, reason and proof`() {
        val snap = build()
        val marked = snap.marked(MediaExclusions(photos = rows.filter { it.key != "a" }.mapTo(HashSet(), ExcludedPhoto::of)))
        assertEquals(snap, marked.copy(entries = marked.entries.map { it.copy(excluded = false) }))
        assertEquals(setOf("b", "c", "d", "e"), marked.entries.filter { it.excluded }.map { it.id }.toSet())
        // Missing or not backed up is the user's own choice now; a file lost on both sides is still told.
        assertNull(marked.of("b").shownReason)
        assertNull(marked.of("d").shownReason)
        assertEquals(DiffReason.BOTH_MISSING, marked.of("e").shownReason)
        assertEquals(DiffReason.NAS_MISSING, snap.of("b").shownReason)
        assertEquals(SavedComparison.of(snap), SavedComparison.of(marked))
    }

    @Test
    fun `an excluded file is not listed as still to be backed up`() {
        val pending = fresh("n")
        val snap = DifferencesIndex.build(listOf(pending), emptyList(), null, null, SCOPE, emptyList(), emptyList(), seen(pending))
        assertEquals(1, snap.count(DiffSide.NOT_BACKED_UP))
        val marked = snap.marked(MediaExclusions(photos = setOf(ExcludedPhoto.of(pending))))
        assertEquals(0, marked.count(DiffSide.NOT_BACKED_UP))
        assertEquals(Triple(DiffSide.UNKNOWN, true, null), marked.of("n").let { Triple(it.side, it.excluded, it.shownReason) })
    }

    @Test
    fun `regression - a row with its copy in an earlier NAS folder stays unknown and does not make the check incomplete`() {
        val checked = nas(rows)
        val outside = checked.copy(facts = checked.facts - "a", outside = mapOf("a" to "/p/a.jpg"))
        assertTrue(DifferencesIndex.completeNasCheck(rows, outside))
        val saved = requireNotNull(DifferencesIndex.comparison(rows, emptyList(), phone(rows), outside, SCOPE))
        assertEquals(DiffSide.UNKNOWN to DiffReason.NOT_VERIFIED, saved.rows.getValue("a").let { it.side to it.reason })
        assertEquals(DiffSide.NAS_ONLY, saved.rows.getValue("c").side)

        // Copied to the folder set now meanwhile: that copy was not checked.
        assertEquals(false, DifferencesIndex.completeNasCheck(rows.map { if (it.key == "a") it.copy(remotePath = "/q/a.jpg") else it }, outside))
        assertEquals(false, DifferencesIndex.completeNasCheck(rows, outside.copy(facts = outside.facts - "c")))
    }

    @Test
    fun `a changed file from a chosen folder does not hide a photo of its size that is not backed up`() {
        val pending = fresh("n")
        val doc = fresh("d").copy(source = "folder", sha256 = "old", remotePath = "/f/a.pdf")
        assertEquals(DiffSide.NOT_BACKED_UP, side(pending, seen(pending), doc))
        assertEquals(DiffSide.UNKNOWN, side(pending, seen(pending), doc.copy(status = BackupStatus.DONE)))
    }
}
