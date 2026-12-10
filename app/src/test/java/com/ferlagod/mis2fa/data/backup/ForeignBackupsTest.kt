// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.data.backup

import com.ferlagod.mis2fa.data.sync.WrongPasswordException
import com.ferlagod.mis2fa.security.Scrypt
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class ForeignBackupsTest {

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    @Test
    fun scryptMatchesRfc7914Vectors() {
        assertArrayEquals(
            hex("77d6576238657b203b19ca42c18a0497f16b4844e3074ae8dfdffa3fede21442fcd0069ded0948f8326a753a0fc81f17e8d3e0fb2e0d3628cf35e20c38d18906"),
            Scrypt.derive(ByteArray(0), ByteArray(0), 16, 1, 1, 64)
        )
        assertArrayEquals(
            hex("fdbabe1c9d3472007856e7190d01e9fe7c6ad7cbc8237830e77376634b3731622eaf30d92e22a3886ff109279d9830dac727afb94a83ee6d8360cbdfa2cc0640"),
            Scrypt.derive("password".toByteArray(), "NaCl".toByteArray(), 1024, 8, 16, 64)
        )
    }

    @Test
    fun pbkdf2MatchesJca() {
        val salt = "salt-salt-salt-1".toByteArray()
        val jca = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec("contraseña".toCharArray(), salt, 1000, 256)).encoded
        assertArrayEquals(jca, Scrypt.pbkdf2Sha256("contraseña".toByteArray(), salt, 1000, 32))
    }

    private fun gcmEncrypt(key: ByteArray, nonce: ByteArray, plain: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            doFinal(plain)
        }

    @Test
    fun decryptsAegisVault() {
        val master = ByteArray(32) { (it * 7).toByte() }
        val salt = ByteArray(32) { it.toByte() }
        val derived = Scrypt.derive("secreto".toByteArray(), salt, 1024, 8, 1, 32)
        val keyNonce = ByteArray(12) { 1 }
        val wrapped = gcmEncrypt(derived, keyNonce, master)
        val db = JSONObject().put("version", 2).put(
            "entries", JSONArray().put(
                JSONObject().put("type", "totp").put("name", "me").put("issuer", "GitHub")
                    .put("info", JSONObject().put("secret", "JBSWY3DPEHPK3PXP").put("algo", "SHA1").put("digits", 6).put("period", 30))
            )
        )
        val dbNonce = ByteArray(12) { 2 }
        val dbCt = gcmEncrypt(master, dbNonce, db.toString().toByteArray())
        val file = JSONObject()
            .put("version", 1)
            .put(
                "header", JSONObject()
                    .put(
                        "slots", JSONArray().put(
                            JSONObject().put("type", 1).put("salt", salt.hex()).put("n", 1024).put("r", 8).put("p", 1)
                                .put("key", wrapped.copyOfRange(0, 32).hex())
                                .put("key_params", JSONObject().put("nonce", keyNonce.hex()).put("tag", wrapped.copyOfRange(32, 48).hex()))
                        )
                    )
                    .put("params", JSONObject().put("nonce", dbNonce.hex()).put("tag", dbCt.copyOfRange(dbCt.size - 16, dbCt.size).hex()))
            )
            .put("db", Base64.getEncoder().encodeToString(dbCt.copyOfRange(0, dbCt.size - 16)))

        val parsed = ImportParser.parse(file.toString())
        assertTrue(parsed is ImportContent.ForeignEncrypted)
        val tokens = ImportParser.parseDecrypted(ForeignBackups.decryptAegis(file, "secreto")).tokens
        assertEquals("GitHub", tokens.single().issuer)
        try {
            ForeignBackups.decryptAegis(file, "otra")
            org.junit.Assert.fail()
        } catch (_: WrongPasswordException) {
        }
    }

    @Test
    fun decryptsTwoFasBackup() {
        val salt = ByteArray(16) { 3 }
        val iv = ByteArray(12) { 4 }
        val key = Scrypt.pbkdf2Sha256("clave2fas".toByteArray(), salt, 10_000, 32)
        val services = JSONArray().put(
            JSONObject().put("name", "GitLab").put("secret", "JBSWY3DPEHPK3PXP")
                .put("otp", JSONObject().put("account", "me").put("tokenType", "TOTP").put("digits", 6).put("period", 30))
        )
        val ct = gcmEncrypt(key, iv, services.toString().toByteArray())
        val b64 = Base64.getEncoder()
        val file = JSONObject().put("services", JSONArray()).put("schemaVersion", 4)
            .put("servicesEncrypted", "${b64.encodeToString(ct)}:${b64.encodeToString(salt)}:${b64.encodeToString(iv)}")

        assertTrue(ImportParser.parse(file.toString()) is ImportContent.ForeignEncrypted)
        val tokens = ImportParser.parseDecrypted(ForeignBackups.decryptTwoFas(file, "clave2fas")).tokens
        assertEquals("GitLab", tokens.single().issuer)
    }
}
