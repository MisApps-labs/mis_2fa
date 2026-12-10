// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.data.local

import android.content.Context
import android.util.Log
import com.ferlagod.mis2fa.model.VaultData
import com.ferlagod.mis2fa.security.KeystoreCipher
import com.ferlagod.mis2fa.security.VaultLock
import com.ferlagod.mis2fa.security.VaultLockedException
import java.io.File

/** La bóveda del dispositivo existe pero no se puede leer (y no hay instantánea legible). */
class VaultUnreadableException(cause: Throwable?) : Exception("Vault unreadable", cause)

/**
 * Bóveda del dispositivo: todas las cuentas en un único fichero cifrado con la clave del Keystore.
 *
 * Para no perder nunca un código:
 * - Escritura atómica (ver [EncryptedFile]).
 * - Antes de sobrescribir se guarda una instantánea cifrada de la versión anterior
 *   (como mucho una por hora, se conservan las [MAX_SNAPSHOTS] más recientes).
 * - Si el fichero principal no se puede leer, se recupera la instantánea legible más reciente.
 */
class VaultStore(context: Context) {

    private val lock = VaultLock.getInstance(context)

    private companion object {
        const val TAG = "VaultStore"
        const val AAD = "mis2fa:local-vault"
        /** AAD de la capa interior (contraseña de la app). */
        const val INNER_AAD = "mis2fa:local-vault-inner"
        const val MAX_SNAPSHOTS = 15
        const val SNAPSHOT_INTERVAL_MS = 60 * 60 * 1000L
        const val SNAPSHOT_PREFIX = "vault-"
        const val SNAPSHOT_SUFFIX = ".bin"
        const val DAMAGED_PREFIX = "vault.bin.damaged-"
        const val MAX_DAMAGED = 2
    }

    private val dir = File(context.filesDir, "vault")
    private val snapshotsDir = File(dir, "snapshots")
    private val cipher = KeystoreCipher(context, LOCAL_KEY_ALIAS)
    private val main = EncryptedFile(File(dir, "vault.bin"), cipher, AAD)

    /** Datos guardados; bóveda vacía si es el primer arranque. */
    fun load(): VaultData {
        val primaryError = try {
            return main.read()?.let(::decode) ?: VaultData()
        } catch (e: VaultLockedException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "No se puede leer la bóveda; se buscan instantáneas", e)
            e
        }
        for (snapshot in snapshots()) {
            try {
                val data = decode(main.decryptRaw(snapshot.readBytes()))
                Log.w(TAG, "Bóveda recuperada de ${snapshot.name}")
                // El fichero dañado no se pierde: se aparta por si algún día se puede analizar.
                runCatching {
                    main.file.copyTo(File(dir, "$DAMAGED_PREFIX${System.currentTimeMillis()}"), overwrite = false)
                    // Solo se conservan los más recientes: también contienen cuentas (cifradas).
                    dir.listFiles { f -> f.name.startsWith(DAMAGED_PREFIX) }
                        ?.sortedByDescending { it.name.removePrefix(DAMAGED_PREFIX).toLongOrNull() ?: 0L }
                        ?.drop(MAX_DAMAGED)?.forEach { it.delete() }
                }
                save(data, snapshotPrevious = false)
                return data
            } catch (e: Exception) {
                Log.w(TAG, "Instantánea ilegible: ${snapshot.name}", e)
            }
        }
        throw VaultUnreadableException(primaryError)
    }

    fun save(data: VaultData, snapshotPrevious: Boolean = true) {
        if (snapshotPrevious) snapshotIfDue()
        main.write(encode(data))
    }

    /**
     * Contenido descifrado con el Keystore → cuentas. Si lleva la capa de la contraseña de la app,
     * hace falta la clave de bóveda (si no, [VaultLockedException]).
     */
    private fun decode(bytes: ByteArray): VaultData {
        val plain = if (VaultLock.isSealed(bytes)) VaultLock.open(bytes, lock.key(), INNER_AAD) else bytes
        return VaultData.parse(String(plain, Charsets.UTF_8))
    }

    private fun encode(data: VaultData): ByteArray = encodeWith(data, if (lock.isEnabled) lock.key() else null)

    private fun encodeWith(data: VaultData, key: javax.crypto.SecretKey?): ByteArray {
        val plain = data.serialize().toByteArray(Charsets.UTF_8)
        return if (key != null) VaultLock.seal(plain, key, INNER_AAD) else plain
    }

    /**
     * Vuelve a cifrar la bóveda y todas las instantáneas con el modo actual (con o sin la capa de
     * la contraseña) al activarla o desactivarla: [previousKey] es la clave de bóveda con la que
     * se guardó lo anterior y [newKey] la nueva (null = sin capa interior).
     * Las instantáneas que no se pueden leer se borran, para que no quede ninguna copia con la
     * protección antigua.
     */
    fun reencryptAll(data: VaultData, previousKey: javax.crypto.SecretKey?, newKey: javax.crypto.SecretKey?) {
        for (snapshot in snapshots()) {
            try {
                val old = decodeWith(main.decryptRaw(snapshot.readBytes()), previousKey)
                writeRaw(snapshot, encodeWith(old, newKey))
            } catch (e: Exception) {
                Log.w(TAG, "Instantánea ilegible al cambiar el cifrado; se borra: ${snapshot.name}", e)
                snapshot.delete()
            }
        }
        main.write(encodeWith(data, newKey))
    }

    /**
     * Quita de las instantáneas las cuentas borradas definitivamente: si no, su clave secreta
     * seguiría en el dispositivo (cifrada) durante días. Las instantáneas ilegibles se borran.
     */
    fun purgeFromSnapshots(ids: Set<String>) {
        if (ids.isEmpty()) return
        for (snapshot in snapshots()) {
            try {
                val old = decode(main.decryptRaw(snapshot.readBytes()))
                if (old.tokens.none { it.id in ids }) continue
                writeRaw(snapshot, encode(old.copy(tokens = old.tokens.filterNot { it.id in ids })))
            } catch (e: Exception) {
                Log.w(TAG, "Instantánea ilegible al purgar; se borra: ${snapshot.name}", e)
                snapshot.delete()
            }
        }
    }

    /** Descifra con el Keystore y la capa interior actual (para [reencryptAll]). */
    fun decodeWith(bytes: ByteArray, key: javax.crypto.SecretKey?): VaultData {
        val plain = if (VaultLock.isSealed(bytes)) VaultLock.open(bytes, key ?: throw VaultLockedException(), INNER_AAD) else bytes
        return VaultData.parse(String(plain, Charsets.UTF_8))
    }

    private fun writeRaw(target: File, plain: ByteArray) {
        val tmp = EncryptedFile(File(target.path + ".tmp"), cipher, AAD)
        tmp.write(plain)
        if (!tmp.file.renameTo(target)) throw java.io.IOException("No se pudo reemplazar ${target.name}")
    }

    /** Fuerza una instantánea (antes de operaciones masivas como importar o sincronizar por primera vez). */
    fun snapshotNow() = takeSnapshot()

    private fun snapshotIfDue() {
        val latest = snapshots().firstOrNull()
        if (latest == null || System.currentTimeMillis() - latest.lastModified() > SNAPSHOT_INTERVAL_MS) takeSnapshot()
    }

    private fun takeSnapshot() {
        try {
            if (!main.file.exists()) return
            snapshotsDir.mkdirs()
            main.file.copyTo(File(snapshotsDir, "$SNAPSHOT_PREFIX${System.currentTimeMillis()}$SNAPSHOT_SUFFIX"), overwrite = true)
            snapshots().drop(MAX_SNAPSHOTS).forEach { it.delete() }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo crear la instantánea", e)
        }
    }

    /** Instantáneas de la más reciente a la más antigua. */
    private fun snapshots(): List<File> =
        snapshotsDir.listFiles { f -> f.name.startsWith(SNAPSHOT_PREFIX) && f.name.endsWith(SNAPSHOT_SUFFIX) }
            ?.sortedByDescending { it.name.removePrefix(SNAPSHOT_PREFIX).removeSuffix(SNAPSHOT_SUFFIX).toLongOrNull() ?: 0L }
            .orEmpty()
}

/** Alias de la clave del Keystore que cifra todo lo guardado en el dispositivo. */
const val LOCAL_KEY_ALIAS = "mis2fa_local_key"
