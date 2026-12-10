// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.data.backup

import com.ferlagod.mis2fa.data.backup.ImportCandidate.Status
import com.ferlagod.mis2fa.model.Token
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportPreviewTest {

    private val secret = "JBSWY3DPEHPK3PXP"

    @Test
    fun classifiesIncomingAccounts() {
        val existing = listOf(
            Token(issuer = "GitHub", account = "me", secret = secret),
            Token(issuer = "Old", account = "x", secret = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ")
        )
        val incoming = listOf(
            Token(issuer = "GitHub", account = "me", secret = secret),
            Token(issuer = "Renamed", account = "x", secret = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"),
            Token(issuer = "New", account = "y", secret = "JBSWY3DP"),
            Token(issuer = "New", account = "y", secret = "JBSWY3DP")
        )
        val preview = ImportPreview.build(existing, incoming, skipped = 1)
        assertEquals(listOf(Status.EXISTS, Status.SAME_SECRET, Status.NEW), preview.candidates.map { it.status })
        assertEquals("Old (x)", preview.candidates[1].existingName)
        assertTrue(preview.candidates[2].weakSecret)
        assertEquals(listOf(false, false, true), preview.candidates.map { it.selectedByDefault })
        assertEquals(2, preview.skipped)
    }
}
