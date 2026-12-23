// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.data

import com.ferlagod.mis2fa.data.local.NextcloudCredentials
import com.ferlagod.mis2fa.data.local.SecureSettings
import com.ferlagod.mis2fa.data.remote.WebDavClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WebDavUrlTest {

    @Test
    fun usesUsernameWhenUserIdIsUnknown() {
        val creds = NextcloudCredentials("https://cloud.example.org/", "ana", "x")
        assertEquals("https://cloud.example.org/remote.php/dav/files/ana/Mis2FA/", SecureSettings.webDavRootUrl(creds))
    }

    @Test
    fun usesNextcloudUserIdForEmailLogins() {
        val creds = NextcloudCredentials("https://cloud.example.org", "ana@example.org", "x", userId = "a1b2c3")
        assertEquals("https://cloud.example.org/remote.php/dav/files/a1b2c3/Mis2FA/", SecureSettings.webDavRootUrl(creds))
    }

    @Test
    fun encodesSpacesInUserId() {
        val creds = NextcloudCredentials("https://cloud.example.org", "Ana García", "x")
        assertEquals("https://cloud.example.org/remote.php/dav/files/Ana%20Garc%C3%ADa/Mis2FA/", SecureSettings.webDavRootUrl(creds))
    }

    @Test
    fun fullWebDavUrlIsUsedAsIs() {
        val creds = NextcloudCredentials("https://cloud.example.org/remote.php/dav/files/ana/Otra", "ana", "x", userId = "zzz")
        assertEquals("https://cloud.example.org/remote.php/dav/files/ana/Otra/", SecureSettings.webDavRootUrl(creds))
    }

    @Test
    fun personalWebDavRootUsesTheAppFolder() {
        // Es la dirección que muestra Nextcloud en Archivos → Ajustes.
        val pasted = SecureSettings.normalizeServerUrl("https://cloud.example.org/remote.php/dav/files/ana/")!!
        val typed = SecureSettings.normalizeServerUrl("cloud.example.org")!!
        assertEquals(
            SecureSettings.webDavRootUrl(NextcloudCredentials(typed, "ana", "x")),
            SecureSettings.webDavRootUrl(NextcloudCredentials(pasted, "ana", "x"))
        )
    }

    @Test
    fun chosenWebDavSubfolderIsRespected() {
        val url = "https://cloud.example.org/remote.php/dav/files/ana/Otra"
        assertEquals(url, SecureSettings.normalizeServerUrl("$url/"))
    }

    @Test
    fun addressesCopiedFromTheBrowserAreCleaned() {
        for (path in listOf("/index.php/apps/files/?dir=/", "/apps/dashboard/", "/login", "/index.php/login", "/remote.php/webdav/", "/remote.php/dav", "/#x")) {
            assertEquals(path, "https://example.org/nextcloud", SecureSettings.normalizeServerUrl("https://example.org/nextcloud$path"))
        }
        assertEquals("https://login.example.org", SecureSettings.normalizeServerUrl("login.example.org/login"))
        assertEquals("https://example.org:8443", SecureSettings.normalizeServerUrl("https://example.org:8443/index.php/apps/files"))
    }

    @Test
    fun etagSuffixesAddedByCompressionAreRemoved() {
        for (raw in listOf("\"abc123\"", "W/\"abc123\"", "\"abc123-gzip\"", "\"abc123-br\"")) {
            assertEquals(raw, "abc123", WebDavClient.normalizeEtag(raw))
        }
        assertNull(WebDavClient.normalizeEtag("\"\""))
    }

    @Test
    fun onlyHttpsIsAccepted() {
        assertNull(SecureSettings.normalizeServerUrl("http://cloud.example.org"))
        assertEquals("https://cloud.example.org", SecureSettings.normalizeServerUrl(" cloud.example.org/ "))
    }
}
