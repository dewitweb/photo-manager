// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OperationGateTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private var now = 1_000_000L
    private val file: File by lazy { tmp.root.resolve("hold") }

    /** This app's install sessions at Android; null when Android cannot be asked. */
    private var sessions: Set<Int>? = emptySet()
    private var deleting = false

    private fun gate() = OperationGate(file, { now }, { sessions }, { deleting })

    /** Takes an install hold and lets Android have [session] for it, as a committed install does. */
    private fun OperationGate.installing(session: Int): UpdateHold {
        val hold = tryHold(UpdateHold.Kind.INSTALL, 2)!!
        sessions = setOf(session)
        attachSession(hold, session)
        handedOver(hold)
        return hold
    }

    @Test
    fun `running work blocks an update hold, and a hold blocks new work without stopping it`() {
        val gate = gate()
        val ticket = gate.tryEnter()!!
        assertTrue(gate.busy)
        assertNull(gate.tryHold(UpdateHold.Kind.INSTALL, 2))
        ticket.close()
        ticket.close()
        assertFalse(gate.busy)

        val hold = gate.tryHold(UpdateHold.Kind.INSTALL, 2)!!
        assertNull("while the session is being created, nothing enters", gate.tryEnter())
        assertNull(gate.tryHold(UpdateHold.Kind.GRANT, 0))
        gate.releaseGrant()
        assertNull("a grant release never ends an install hold", gate.tryEnter())
        gate.handedOver(hold)
        assertNotNull("no session was made: Android reports none, so the hold ends", gate.tryEnter())
    }

    @Test
    fun `deletes waiting for their undo time also block a hold`() {
        deleting = true
        assertNull(gate().tryHold(UpdateHold.Kind.GRANT, 0))
    }

    @Test
    fun `regression - an install hold never ends by age while Android still has the session`() {
        val gate = gate()
        gate.installing(7)
        now += 24 * 60 * 60_000L
        assertNull("backup and restore are refused", gate.tryEnter())
        assertEquals(7, gate.current()?.sessionId)
        sessions = emptySet()
        assertNotNull("the session is gone: work may start", gate.tryEnter())
        assertFalse(file.exists())
    }

    @Test
    fun `when Android cannot be asked, an install hold stays`() {
        val gate = gate()
        gate.installing(7)
        sessions = null
        assertNull(gate.tryEnter())
        assertNull(gate().tryEnter())
        assertNull("no new install without proof that none is open", gate.tryHold(UpdateHold.Kind.INSTALL, 3))
    }

    @Test
    fun `a new process keeps the hold while the session exists and ends it once it is gone`() {
        gate().installing(42)
        val second = gate()
        assertEquals(UpdateHold(UpdateHold.Kind.INSTALL, 2, now, 42), second.current())
        assertNull(second.tryEnter())
        sessions = emptySet()
        assertNotNull("result missed, session gone: recovered", gate().tryEnter())
    }

    @Test
    fun `a session that exists without a saved hold, or behind an unreadable one, blocks work`() {
        // A crash right after Android made the session, before its id was saved.
        val first = gate()
        first.tryHold(UpdateHold.Kind.INSTALL, 2)
        sessions = setOf(9)
        assertNull("new process, session without an id in the hold", gate().tryEnter())

        file.delete()
        val noHold = gate()
        assertNull("no hold saved at all", noHold.tryEnter())
        assertEquals(9, noHold.current()?.sessionId)

        file.writeText("garbage")
        assertNull(gate().tryEnter())
        sessions = emptySet()
        assertNotNull(gate().tryEnter())
    }

    @Test
    fun `a permission hold ends after its time, and an old install session still blocks then`() {
        gate().tryHold(UpdateHold.Kind.GRANT, 0)
        assertNull(gate().tryEnter())
        now += OperationGate.GRANT_MAX_MS + 1
        assertNotNull(gate().tryEnter())

        val gate = gate()
        val ticket = gate.tryEnter()!!
        assertNull("work runs: no permission hold", gate.tryHold(UpdateHold.Kind.GRANT, 0))
        ticket.close()
        val h = gate.tryHold(UpdateHold.Kind.GRANT, 0)!!
        now -= 1
        assertNotNull("a clock set back ends a permission hold", gate.tryEnter())
        assertEquals(UpdateHold.Kind.GRANT, h.kind)
    }

    @Test
    fun `an older hold cannot end or change a newer one`() {
        val gate = gate()
        val old = gate.installing(7)
        sessions = emptySet()
        assertNotNull(gate.tryEnter()?.also { it.close() })
        val new = gate.tryHold(UpdateHold.Kind.INSTALL, 3)!!
        now += 1
        gate.attachSession(old, 7)
        gate.handedOver(old)
        assertNull("the new hold is still being created", gate.tryEnter())
        assertEquals(UpdateHold.NO_SESSION, gate.current()?.sessionId)
        gate.handedOver(new)
        assertNotNull(gate.tryEnter())
    }
}
