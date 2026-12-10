// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrustedClockTest {

    @Test
    fun offsetDiscountsLatencyAndTruncation() {
        // Petición enviada en t=10.000 y respondida en t=10.400 (reloj del móvil); el servidor
        // dice 40 s más tarde (truncado al segundo).
        val offset = TrustedClock.offsetFromHttpDate(serverDateMs = 50_000, sentAtMs = 10_000, receivedAtMs = 10_400)
        assertEquals(50_500 - 10_200L, offset)
    }

    @Test
    fun smallDifferencesAreIgnored() {
        assertFalse(TrustedClock.isSignificant(3_000))
        assertFalse(TrustedClock.isSignificant(-14_999))
        assertTrue(TrustedClock.isSignificant(-15_000))
        assertTrue(TrustedClock.isSignificant(40_000))
    }
}
