// Copyright (C) 2026 Wouter de Wit
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.dewitweb.nasbackup.app.delete

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeleteClaimsTest {
    private val claims = DeleteClaims()

    @Test
    fun `a phone claim and a NAS claim exclude each other by key and by path, in both orders`() {
        val sides = listOf<Pair<() -> DeleteClaims.Claim, () -> DeleteClaims.Claim>>(claims::phone to claims::nas, claims::nas to claims::phone)
        for ((first, second) in sides) {
            first().use { a ->
                assertTrue(a.key("media:1") && a.path("/photo/a.jpg"))
                second().use { b ->
                    assertFalse(b.key("media:1"))
                    assertFalse(b.path("/photo/a.jpg"))
                    assertTrue(b.key("media:2") && b.path("/photo/b.jpg"))
                }
            }
            assertTrue(claims.isEmpty)
        }
    }

    @Test
    fun `phone claims on one NAS file coexist, and the file is free only when the last one ended`() {
        val first = claims.phone()
        val second = claims.phone()
        assertTrue(first.path("/photo/a.jpg") && second.path("/photo/a.jpg"))
        val nas = claims.nas()
        first.close()
        first.close()
        assertFalse(nas.path("/photo/a.jpg"))
        second.close()
        assertTrue(nas.path("/photo/a.jpg"))
        nas.close()
        assertTrue(claims.isEmpty)
    }
}
