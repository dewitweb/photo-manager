// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.status

import io.github.dewitweb.nasbackup.app.data.BackupFileEntity
import io.github.dewitweb.nasbackup.app.data.BackupStatus
import io.github.dewitweb.nasbackup.app.data.ContentIndexEntity
import io.github.dewitweb.nasbackup.app.data.DELETED_IN_APP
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
}
