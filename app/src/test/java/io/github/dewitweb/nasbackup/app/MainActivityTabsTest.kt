// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app

import io.github.dewitweb.nasbackup.app.MainActivity.Companion.savedTab
import io.github.dewitweb.nasbackup.app.MainActivity.Companion.tabFor
import io.github.dewitweb.nasbackup.app.MainActivity.Tab
import io.github.dewitweb.nasbackup.app.settings.BackupTargetState
import org.junit.Assert.assertEquals
import org.junit.Test

class MainActivityTabsTest {
    @Test
    fun `the start tab is the phone tab without a NAS and the status tab otherwise`() {
        assertEquals(Tab.PHONE, tabFor(null, BackupTargetState.NONE))
        assertEquals(Tab.STATUS, tabFor(null, BackupTargetState.INCOMPLETE))
        assertEquals(Tab.STATUS, tabFor(null, BackupTargetState.READY))
    }

    @Test
    fun `a tab that disappears falls back to the phone tab, other tabs stay`() {
        assertEquals(Tab.PHONE, tabFor(Tab.NAS, BackupTargetState.NONE))
        assertEquals(Tab.SETTINGS, tabFor(Tab.SETTINGS, BackupTargetState.NONE))
        assertEquals(Tab.STATUS, tabFor(Tab.STATUS, BackupTargetState.NONE))
        assertEquals(Tab.NAS, tabFor(Tab.NAS, BackupTargetState.INCOMPLETE))
    }

    @Test
    fun `regression - a saved restore tab from before the update opens the NAS tab, an unknown name none`() {
        assertEquals(Tab.NAS, savedTab("RESTORE"))
        assertEquals(Tab.PHONE, tabFor(savedTab("RESTORE"), BackupTargetState.NONE))
        assertEquals(Tab.SETTINGS, savedTab("SETTINGS"))
        assertEquals(null, savedTab("GONE"))
        assertEquals(null, savedTab(null))
        assertEquals(listOf("PHONE", "NAS", "STATUS", "SETTINGS"), Tab.entries.map { it.name })
    }
}
