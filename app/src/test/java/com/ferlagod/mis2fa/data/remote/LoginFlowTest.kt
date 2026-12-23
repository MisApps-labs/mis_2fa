// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LoginFlowTest {

    @Test
    fun httpsAddressesAreKept() {
        val url = "https://login.example.org/index.php/login/v2/flow/abc"
        assertEquals(url, LoginFlow.secureUrl(url, "https://cloud.example.org"))
    }

    @Test
    fun httpFromAMisconfiguredProxyIsUpgraded() {
        assertEquals(
            "https://cloud.example.org/login/v2/poll",
            LoginFlow.secureUrl("http://cloud.example.org/login/v2/poll", "https://cloud.example.org")
        )
        assertEquals(
            "https://cloud.example.org:8443/login/v2/poll",
            LoginFlow.secureUrl("http://cloud.example.org/login/v2/poll", "https://cloud.example.org:8443/nextcloud")
        )
    }

    @Test
    fun httpToAnotherServerIsRejected() {
        assertThrows(LoginFlow.InsecureException::class.java) {
            LoginFlow.secureUrl("http://otro.example.org/login/v2/poll", "https://cloud.example.org")
        }
    }
}
