// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.settings

import io.github.dewitweb.nasbackup.app.source.ExcludedPhoto
import io.github.dewitweb.nasbackup.app.source.MediaExclusions
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class ExclusionsSummaryTest {
    @Test
    fun `rules count folders, apps and single photos`() = runTest {
        val rules = MediaExclusions(
            folders = setOf("DCIM/Camera"),
            apps = setOf("WhatsApp"),
            photos = setOf(ExcludedPhoto("MediaStore:1", "Pictures/a.jpg", 1, 1, 1)),
        )

        assertEquals(ExclusionsSummary.Counts(rules = 3, damaged = 0), exclusionsSummary(flowOf(rules), flowOf(0)).first())
    }

    @Test
    fun `damaged entries are counted even without any rule`() = runTest {
        assertEquals(ExclusionsSummary.Counts(rules = 0, damaged = 1), exclusionsSummary(flowOf(MediaExclusions()), flowOf(1)).first())
    }

    @Test
    fun `exclusions that cannot be read are unreadable, not zero`() = runTest {
        val broken = flow<MediaExclusions> { throw IOException("cannot read") }

        assertEquals(ExclusionsSummary.Unreadable, exclusionsSummary(broken, flowOf(0)).first())
    }
}
