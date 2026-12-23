// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.data.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupReminderTest {

    private val day = 24L * 60 * 60 * 1000
    private val now = 1_000 * day
    private val settings = AppSettingsState()

    private fun due(s: AppSettingsState, failing: Boolean, lastSync: Long) =
        s.backupReminderDue(now, syncWorking = !s.syncStale(now, failing, lastSync), accounts = 1)

    @Test
    fun workingSyncNeedsNoBackup() {
        assertFalse(due(settings, failing = false, lastSync = now - 60 * day))
        assertFalse(due(settings, failing = true, lastSync = now - 2 * day))
    }

    @Test
    fun syncFailingForDaysNeedsABackup() {
        assertTrue(due(settings, failing = true, lastSync = now - 8 * day))
        assertTrue(due(settings, failing = true, lastSync = 0L))
    }

    @Test
    fun recentBackupOrSnoozeSilencesIt() {
        assertFalse(due(settings.copy(lastBackupAt = now - 3 * day), failing = true, lastSync = now - 8 * day))
        assertFalse(due(settings.copy(backupReminderSnoozedUntil = now + day), failing = true, lastSync = now - 8 * day))
    }
}
