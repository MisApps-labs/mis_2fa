// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.security

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * scrypt (RFC 7914) y PBKDF2-HMAC-SHA256 sobre bytes, sin dependencias.
 *
 * Solo se usan para abrir copias cifradas de otras apps (Aegis usa scrypt; 2FAS, PBKDF2). Las
 * copias de Mis 2FA siguen usando [CryptoManager].
 */
object Scrypt {

    /** Límite de memoria (128·r·N bytes) para no cerrar la app con parámetros absurdos de un fichero. */
    private const val MAX_MEMORY_BYTES = 256L * 1024 * 1024

    fun derive(password: ByteArray, salt: ByteArray, n: Int, r: Int, p: Int, dkLen: Int): ByteArray {
        require(n > 1 && n and (n - 1) == 0) { "N debe ser potencia de 2" }
        require(r in 1..64 && p in 1..64 && dkLen in 1..1024) { "Parámetros de scrypt fuera de rango" }
        require(128L * r * n <= MAX_MEMORY_BYTES) { "scrypt pide demasiada memoria" }
        val blockSize = 128 * r
        val b = pbkdf2Sha256(password, salt, 1, p * blockSize)
        val xy = IntArray(64 * r)
        val v = IntArray(32 * r * n)
        for (i in 0 until p) smix(b, i * blockSize, r, n, v, xy)
        return pbkdf2Sha256(password, b, 1, dkLen)
    }

    private fun smix(b: ByteArray, offset: Int, r: Int, n: Int, v: IntArray, xy: IntArray) {
        val words = 32 * r
        val x = IntArray(words)
        for (k in 0 until words) {
            val j = offset + k * 4
            x[k] = (b[j].toInt() and 0xFF) or ((b[j + 1].toInt() and 0xFF) shl 8) or
                ((b[j + 2].toInt() and 0xFF) shl 16) or ((b[j + 3].toInt() and 0xFF) shl 24)
        }
        for (i in 0 until n) {
            System.arraycopy(x, 0, v, i * words, words)
            blockMix(x, r, xy)
        }
        for (i in 0 until n) {
            val j = x[(2 * r - 1) * 16] and (n - 1)
            for (k in 0 until words) x[k] = x[k] xor v[j * words + k]
            blockMix(x, r, xy)
        }
        for (k in 0 until words) {
            val j = offset + k * 4
            b[j] = x[k].toByte(); b[j + 1] = (x[k] ushr 8).toByte()
            b[j + 2] = (x[k] ushr 16).toByte(); b[j + 3] = (x[k] ushr 24).toByte()
        }
    }

    private fun blockMix(b: IntArray, r: Int, y: IntArray) {
        val t = IntArray(16)
        System.arraycopy(b, (2 * r - 1) * 16, t, 0, 16)
        for (i in 0 until 2 * r) {
            for (k in 0 until 16) t[k] = t[k] xor b[i * 16 + k]
            salsa208(t)
            System.arraycopy(t, 0, y, i * 16, 16)
        }
        for (i in 0 until r) System.arraycopy(y, (2 * i) * 16, b, i * 16, 16)
        for (i in 0 until r) System.arraycopy(y, (2 * i + 1) * 16, b, (r + i) * 16, 16)
    }

    private fun salsa208(b: IntArray) {
        val x = b.copyOf()
        fun r(a: Int, s: Int) = (a shl s) or (a ushr (32 - s))
        repeat(4) {
            x[4] = x[4] xor r(x[0] + x[12], 7); x[8] = x[8] xor r(x[4] + x[0], 9)
            x[12] = x[12] xor r(x[8] + x[4], 13); x[0] = x[0] xor r(x[12] + x[8], 18)
            x[9] = x[9] xor r(x[5] + x[1], 7); x[13] = x[13] xor r(x[9] + x[5], 9)
            x[1] = x[1] xor r(x[13] + x[9], 13); x[5] = x[5] xor r(x[1] + x[13], 18)
            x[14] = x[14] xor r(x[10] + x[6], 7); x[2] = x[2] xor r(x[14] + x[10], 9)
            x[6] = x[6] xor r(x[2] + x[14], 13); x[10] = x[10] xor r(x[6] + x[2], 18)
            x[3] = x[3] xor r(x[15] + x[11], 7); x[7] = x[7] xor r(x[3] + x[15], 9)
            x[11] = x[11] xor r(x[7] + x[3], 13); x[15] = x[15] xor r(x[11] + x[7], 18)
            x[1] = x[1] xor r(x[0] + x[3], 7); x[2] = x[2] xor r(x[1] + x[0], 9)
            x[3] = x[3] xor r(x[2] + x[1], 13); x[0] = x[0] xor r(x[3] + x[2], 18)
            x[6] = x[6] xor r(x[5] + x[4], 7); x[7] = x[7] xor r(x[6] + x[5], 9)
            x[4] = x[4] xor r(x[7] + x[6], 13); x[5] = x[5] xor r(x[4] + x[7], 18)
            x[11] = x[11] xor r(x[10] + x[9], 7); x[8] = x[8] xor r(x[11] + x[10], 9)
            x[9] = x[9] xor r(x[8] + x[11], 13); x[10] = x[10] xor r(x[9] + x[8], 18)
            x[12] = x[12] xor r(x[15] + x[14], 7); x[13] = x[13] xor r(x[12] + x[15], 9)
            x[14] = x[14] xor r(x[13] + x[12], 13); x[15] = x[15] xor r(x[14] + x[13], 18)
        }
        for (i in 0 until 16) b[i] += x[i]
    }

    /** PBKDF2-HMAC-SHA256 con la contraseña en bytes (RFC 8018). */
    fun pbkdf2Sha256(password: ByteArray, salt: ByteArray, iterations: Int, dkLen: Int): ByteArray {
        require(iterations >= 1)
        val mac = Mac.getInstance("HmacSHA256")
        // HMAC admite claves vacías, pero SecretKeySpec no: un byte 0 da el mismo resultado
        // porque HMAC rellena la clave con ceros hasta el tamaño de bloque.
        mac.init(SecretKeySpec(if (password.isEmpty()) ByteArray(1) else password, "HmacSHA256"))
        val out = ByteArray(dkLen)
        var block = 1
        var pos = 0
        while (pos < dkLen) {
            mac.update(salt)
            mac.update(byteArrayOf((block ushr 24).toByte(), (block ushr 16).toByte(), (block ushr 8).toByte(), block.toByte()))
            var u = mac.doFinal()
            val t = u.copyOf()
            for (i in 1 until iterations) {
                u = mac.doFinal(u)
                for (k in t.indices) t[k] = (t[k].toInt() xor u[k].toInt()).toByte()
            }
            val len = minOf(t.size, dkLen - pos)
            System.arraycopy(t, 0, out, pos, len)
            pos += len
            block++
        }
        return out
    }
}
