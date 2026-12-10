// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class VaultLockSealTest {

    private val key = CryptoManager.keyFromBytes(ByteArray(32) { it.toByte() })

    @Test
    fun sealedDataRoundTripsAndIsRecognised() {
        val plain = """{"tokens":[]}""".toByteArray()
        val sealed = VaultLock.seal(plain, key, "aad")
        assertTrue(VaultLock.isSealed(sealed))
        assertFalse(VaultLock.isSealed(plain))
        assertArrayEquals(plain, VaultLock.open(sealed, key, "aad"))
    }

    @Test
    fun wrongAadOrKeyIsRejected() {
        val sealed = VaultLock.seal("x".toByteArray(), key, "aad")
        try {
            VaultLock.open(sealed, key, "other")
            fail()
        } catch (_: Exception) {
        }
        try {
            VaultLock.open(sealed, CryptoManager.keyFromBytes(ByteArray(32)), "aad")
            fail()
        } catch (_: Exception) {
        }
    }
}
