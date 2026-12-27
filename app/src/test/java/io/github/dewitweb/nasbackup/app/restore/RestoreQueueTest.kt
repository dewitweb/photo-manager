// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.restore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RestoreQueueTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `keeps long path lists until the restore is done`() {
        val queue = RestoreQueue(tmp.root.resolve("restore"))
        val paths = (1..5_000).map { "/photo/Camera/2026/03/IMG_$it.jpg" }
        val id = queue.add(paths)
        assertEquals(paths, queue.load(id))

        queue.replace(id, paths.takeLast(2))
        assertEquals(paths.takeLast(2), queue.load(id))

        queue.remove(id)
        assertNull(queue.load(id))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `regression - an id cannot point outside the queue folder`() {
        RestoreQueue(tmp.root).load("../../settings")
    }
}
