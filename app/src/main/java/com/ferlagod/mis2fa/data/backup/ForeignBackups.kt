// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.data.backup

import com.ferlagod.mis2fa.data.sync.WrongPasswordException
import com.ferlagod.mis2fa.security.Scrypt
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Copias cifradas de otras apps. Se descifran en memoria con la contraseña del usuario y el
 * resultado se pasa por los mismos lectores que las copias sin cifrar ([ImportParser]).
 */
object ForeignBackups {

    /**
     * Aegis: el fichero tiene "ranuras" (slots) que envuelven la clave maestra. La de tipo 1 es la
     * de contraseña: scrypt(contraseña, salt, n, r, p) → AES-256-GCM sobre la clave maestra; con
     * ella se descifra `db` (AES-256-GCM, nonce y etiqueta en `header.params`).
     *
     * @return el JSON de Aegis sin cifrar (con `db` como objeto).
     * @throws WrongPasswordException si ninguna ranura de contraseña se abre.
     */
    fun decryptAegis(json: JSONObject, password: String): JSONObject {
        val header = json.getJSONObject("header")
        val slots = header.getJSONArray("slots")
        val passwordBytes = password.toByteArray(Charsets.UTF_8)
        var masterKey: ByteArray? = null
        for (i in 0 until slots.length()) {
            val slot = slots.getJSONObject(i)
            if (slot.optInt("type") != 1) continue
            val derived = Scrypt.derive(
                passwordBytes, hex(slot.getString("salt")),
                slot.getInt("n"), slot.getInt("r"), slot.getInt("p"), 32
            )
            val params = slot.getJSONObject("key_params")
            masterKey = try {
                gcm(derived, hex(params.getString("nonce")), hex(slot.getString("key")) + hex(params.getString("tag")))
            } catch (_: AEADBadTagException) {
                null
            }
            if (masterKey != null) break
        }
        masterKey ?: throw WrongPasswordException()
        val params = header.getJSONObject("params")
        val db = gcm(masterKey, hex(params.getString("nonce")), Base64.getDecoder().decode(json.getString("db")) + hex(params.getString("tag")))
        return JSONObject(json.toString()).put("db", JSONObject(String(db, Charsets.UTF_8)))
    }

    /**
     * 2FAS: `servicesEncrypted` = "datos:salt:iv" en Base64. Clave PBKDF2-HMAC-SHA256
     * (10.000 iteraciones, 256 bits) y AES-GCM; dentro va la lista `services` sin cifrar.
     *
     * @return el JSON de 2FAS sin cifrar.
     * @throws WrongPasswordException si la contraseña no lo abre.
     */
    fun decryptTwoFas(json: JSONObject, password: String): JSONObject {
        val parts = json.getString("servicesEncrypted").split(':')
        require(parts.size >= 3) { "Formato de 2FAS no reconocido" }
        val b64 = Base64.getDecoder()
        val data = b64.decode(parts[0])
        val salt = b64.decode(parts[1])
        val iv = b64.decode(parts[2])
        val key = Scrypt.pbkdf2Sha256(password.toByteArray(Charsets.UTF_8), salt, TWOFAS_ITERATIONS, 32)
        val plain = try {
            gcm(key, iv, data)
        } catch (_: AEADBadTagException) {
            throw WrongPasswordException()
        }
        return JSONObject(json.toString()).put("services", JSONArray(String(plain, Charsets.UTF_8))).apply { remove("servicesEncrypted") }
    }

    private const val TWOFAS_ITERATIONS = 10_000

    private fun gcm(key: ByteArray, nonce: ByteArray, cipherTextAndTag: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            doFinal(cipherTextAndTag)
        }

    private fun hex(text: String): ByteArray {
        val clean = text.trim()
        require(clean.length % 2 == 0) { "Hexadecimal no válido" }
        return ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }
}
