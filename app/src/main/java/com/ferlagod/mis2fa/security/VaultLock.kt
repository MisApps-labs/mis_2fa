// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.security

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Log
import androidx.annotation.RequiresApi
import com.ferlagod.mis2fa.data.local.EncryptedFile
import com.ferlagod.mis2fa.data.local.LOCAL_KEY_ALIAS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** La bóveda está cifrada con la contraseña de la app y todavía no se ha desbloqueado. */
class VaultLockedException : Exception("Vault locked")

/**
 * Contraseña propia de Mis 2FA (opcional).
 *
 * Sin ella, la bóveda solo está cifrada con la clave del Keystore, que la app puede usar en
 * cualquier momento: el bloqueo con huella/PIN protege la interfaz, pero quien consiga ejecutar
 * código como la app (root, malware) podría leer las cuentas.
 *
 * Con ella, la bóveda (y la clave de sincronización) llevan además una capa cifrada con una
 * **clave de bóveda** aleatoria de 256 bits que solo existe en memoria tras desbloquear:
 * - Envuelta con la contraseña (PBKDF2-HMAC-SHA256, 600.000 iteraciones, AES-256-GCM).
 * - Opcionalmente, envuelta también con una clave del Keystore que exige huella o cara fuerte
 *   (clase 3) en cada uso y que se invalida si se registra una huella nueva.
 *
 * Todo esto se guarda en `files/secure/vault-lock.bin`, cifrado a su vez con la clave del Keystore.
 * Al bloquear, la clave de bóveda se borra de la memoria. Contrapartida: con la app bloqueada no
 * se puede sincronizar en segundo plano (se sincroniza al desbloquear).
 */
class VaultLock private constructor(context: Context) {

    private val file = EncryptedFile(
        File(context.filesDir, "secure/vault-lock.bin"),
        KeystoreCipher(context.applicationContext, LOCAL_KEY_ALIAS),
        "mis2fa:vault-lock"
    )

    @Volatile
    private var config: JSONObject? = runCatching { file.read()?.let { JSONObject(String(it, Charsets.UTF_8)) } }
        .onFailure { Log.e(TAG, "No se puede leer la configuración de la contraseña", it) }
        .getOrNull()

    /** Clave de bóveda en claro; solo mientras la app está desbloqueada. */
    @Volatile
    private var vaultKey: ByteArray? = null

    private val _enabled = MutableStateFlow(config != null)
    /** La contraseña de la app está activada. */
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _biometric = MutableStateFlow(config?.has(KEY_BIO) == true)
    /** Se puede desbloquear con huella o cara (además de con la contraseña). */
    val biometric: StateFlow<Boolean> = _biometric.asStateFlow()

    val isEnabled: Boolean get() = config != null
    val isUnlocked: Boolean get() = vaultKey != null

    /** Clave de bóveda para cifrar/descifrar; lanza [VaultLockedException] si está bloqueada. */
    fun key(): SecretKey = vaultKey?.let(CryptoManager::keyFromBytes) ?: throw VaultLockedException()

    private fun saveConfig(json: JSONObject?) {
        if (json == null) file.delete() else file.write(json.toString().toByteArray(Charsets.UTF_8))
        config = json
        _enabled.value = json != null
        _biometric.value = json?.has(KEY_BIO) == true
    }

    private fun wrapWithPassword(json: JSONObject, password: String, key: ByteArray) {
        val salt = CryptoManager.generateSalt()
        val iterations = CryptoManager.DEFAULT_PBKDF2_ITERATIONS
        val pwKey = CryptoManager.deriveKey(CryptoManager.canonicalPassword(password), salt, iterations)
        json.put(KEY_SALT, CryptoManager.b64(salt))
        json.put(KEY_ITERATIONS, iterations)
        json.put(KEY_WRAPPED, CryptoManager.b64(CryptoManager.encryptBytes(key, pwKey, AAD_PASSWORD)))
    }

    /** Activa la contraseña con una clave de bóveda nueva y deja la bóveda desbloqueada. */
    suspend fun enable(password: String) = withContext(Dispatchers.Default) {
        val key = CryptoManager.randomBytes(32)
        val json = JSONObject().apply { put(KEY_VERSION, 1) }
        wrapWithPassword(json, password, key)
        withContext(Dispatchers.IO) { saveConfig(json) }
        vaultKey = key
    }

    /** Desactiva la contraseña. La bóveda debe haberse reescrito antes sin la capa extra. */
    suspend fun disable() = withContext(Dispatchers.IO) {
        saveConfig(null)
        deleteBiometricKey()
        lock()
    }

    /** Desbloquea con la contraseña. */
    suspend fun unlock(password: String): Boolean = withContext(Dispatchers.Default) {
        val key = unwrap(password) ?: return@withContext false
        vaultKey = key
        true
    }

    /** Comprueba la contraseña sin cambiar el estado (para confirmar una acción delicada). */
    suspend fun verify(password: String): Boolean = withContext(Dispatchers.Default) { unwrap(password) != null }

    private fun unwrap(password: String): ByteArray? {
        val json = config ?: return null
        val salt = CryptoManager.unb64(json.getString(KEY_SALT))
        val iterations = json.getInt(KEY_ITERATIONS)
        val wrapped = CryptoManager.unb64(json.getString(KEY_WRAPPED))
        for (variant in CryptoManager.passwordVariants(password)) {
            val pwKey = CryptoManager.deriveKey(variant, salt, iterations)
            runCatching { return CryptoManager.decryptBytes(wrapped, pwKey, AAD_PASSWORD) }
        }
        return null
    }

    /** Cambia la contraseña (la clave de bóveda no cambia: no hay que reescribir nada más). */
    suspend fun changePassword(current: String, new: String): Boolean = withContext(Dispatchers.Default) {
        val key = unwrap(current) ?: return@withContext false
        val json = JSONObject(config.toString())
        wrapWithPassword(json, new, key)
        withContext(Dispatchers.IO) { saveConfig(json) }
        vaultKey = key
        true
    }

    /** Borra la clave de bóveda de la memoria. */
    fun lock() {
        vaultKey?.fill(0)
        vaultKey = null
    }

    // ------------------------------------------------------------------
    // Huella / cara (Android 11+, biometría fuerte)
    // ------------------------------------------------------------------

    /**
     * Cifrador para envolver la clave de bóveda con la huella. Hay que pasarlo por
     * `BiometricPrompt` (CryptoObject) y después a [finishBiometricEnable].
     */
    @RequiresApi(Build.VERSION_CODES.R)
    fun biometricEnableCipher(): Cipher {
        deleteBiometricKey()
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(BIO_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                .setInvalidatedByBiometricEnrollment(true)
                .build()
        )
        return Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, generator.generateKey()) }
    }

    suspend fun finishBiometricEnable(cipher: Cipher) = withContext(Dispatchers.IO) {
        val key = vaultKey ?: throw VaultLockedException()
        val wrapped = cipher.doFinal(key)
        val json = JSONObject(config.toString())
        json.put(KEY_BIO, CryptoManager.b64(cipher.iv + wrapped))
        saveConfig(json)
    }

    suspend fun disableBiometric() = withContext(Dispatchers.IO) {
        val json = config?.let { JSONObject(it.toString()) } ?: return@withContext
        json.remove(KEY_BIO)
        saveConfig(json)
        deleteBiometricKey()
    }

    /**
     * Cifrador para desbloquear con la huella, o null si ya no sirve (se registró una huella
     * nueva o se quitó el bloqueo de pantalla): entonces se desactiva y queda la contraseña.
     */
    fun biometricUnlockCipher(): Cipher? {
        val blob = config?.optString(KEY_BIO)?.takeIf { it.isNotEmpty() }?.let(CryptoManager::unb64) ?: return null
        return try {
            val keyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }
            val key = keyStore.getKey(BIO_ALIAS, null) as? SecretKey ?: throw KeyPermanentlyInvalidatedException()
            Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 0, IV_LENGTH))
            }
        } catch (e: KeyPermanentlyInvalidatedException) {
            Log.w(TAG, "La clave de la huella ya no es válida; se desactiva", e)
            runCatching {
                val json = JSONObject(config.toString()).apply { remove(KEY_BIO) }
                saveConfig(json)
                deleteBiometricKey()
            }
            null
        }
    }

    /** Termina el desbloqueo con huella. */
    fun finishBiometricUnlock(cipher: Cipher): Boolean {
        val blob = config?.optString(KEY_BIO)?.takeIf { it.isNotEmpty() }?.let(CryptoManager::unb64) ?: return false
        return try {
            vaultKey = cipher.doFinal(blob, IV_LENGTH, blob.size - IV_LENGTH)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Desbloqueo con huella fallido", e)
            false
        }
    }

    private fun deleteBiometricKey() {
        runCatching { KeyStore.getInstance(PROVIDER).apply { load(null) }.deleteEntry(BIO_ALIAS) }
    }

    companion object {
        private const val TAG = "VaultLock"
        private const val PROVIDER = "AndroidKeyStore"
        private const val BIO_ALIAS = "mis2fa_biometric_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH = 12
        private const val AAD_PASSWORD = "mis2fa-lock:password"
        private const val KEY_VERSION = "version"
        private const val KEY_SALT = "salt"
        private const val KEY_ITERATIONS = "iterations"
        private const val KEY_WRAPPED = "wrapped"
        private const val KEY_BIO = "biometric"

        /** Prefijo de los datos cifrados con la clave de bóveda (por dentro de la capa del Keystore). */
        val INNER_MAGIC = "M2FL1".toByteArray(Charsets.US_ASCII)

        /** Cifra [plain] con la clave de bóveda: [INNER_MAGIC | IV | CipherText + Tag]. */
        fun seal(plain: ByteArray, key: SecretKey, aad: String): ByteArray = INNER_MAGIC + CryptoManager.encryptBytes(plain, key, aad)

        fun isSealed(data: ByteArray): Boolean =
            data.size > INNER_MAGIC.size && data.copyOfRange(0, INNER_MAGIC.size).contentEquals(INNER_MAGIC)

        fun open(data: ByteArray, key: SecretKey, aad: String): ByteArray =
            CryptoManager.decryptBytes(data.copyOfRange(INNER_MAGIC.size, data.size), key, aad)

        @Volatile
        private var INSTANCE: VaultLock? = null

        fun getInstance(context: Context): VaultLock =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: VaultLock(context.applicationContext).also { INSTANCE = it }
            }
    }
}
