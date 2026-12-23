// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.data.local

import android.content.Context
import android.util.Log
import com.ferlagod.mis2fa.security.CryptoManager
import com.ferlagod.mis2fa.security.KeystoreCipher
import com.ferlagod.mis2fa.security.VaultLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import javax.crypto.SecretKey

/** Credenciales de Nextcloud. */
data class NextcloudCredentials(
    val serverUrl: String,
    val username: String,
    val appPassword: String,
    /** ID interno de Nextcloud para la ruta WebDAV (null: se usa [username]). */
    val userId: String? = null,
    /** La contraseña la creó el inicio de sesión en el navegador solo para esta app: se revoca al desconectar. */
    val ownPassword: Boolean = false
)

/** Todo lo secreto de la sincronización. */
data class SyncConfig(
    val credentials: NextcloudCredentials,
    /** Clave derivada de la contraseña maestra (nunca se guarda la contraseña). */
    val key: SecretKey?,
    val salt: ByteArray?,
    val iterations: Int,
    val lastSync: Long,
    /** La clave está protegida con la contraseña de la app y la app está bloqueada. */
    val keyLocked: Boolean = false,
    /** Versión más alta de la bóveda del servidor vista por este dispositivo. */
    val lastRevision: Long = 0,
    /** ETag del fichero del servidor tras la última sincronización (null: desconocido). */
    val remoteEtag: String? = null
)

/**
 * Bóveda ya cifrada con la clave de sincronización, lista para subir con la app bloqueada.
 * [baseEtag] es la versión del servidor sobre la que se hizo el cambio: solo se puede sustituir esa.
 */
data class Outbox(val content: String, val baseEtag: String?, val revision: Long)

/**
 * Credenciales de Nextcloud y clave de sincronización, en un fichero cifrado con el Keystore.
 */
class SecureSettings private constructor(context: Context) {

    private val vaultLock = VaultLock.getInstance(context)

    private val file = EncryptedFile(
        File(context.filesDir, "secure/sync.bin"),
        KeystoreCipher(context.applicationContext, LOCAL_KEY_ALIAS),
        "mis2fa:sync-config"
    )

    private val outboxFile = EncryptedFile(
        File(context.filesDir, "secure/outbox.bin"),
        KeystoreCipher(context.applicationContext, LOCAL_KEY_ALIAS),
        "mis2fa:sync-outbox"
    )

    @Volatile
    private var cache: JSONObject = read()

    private fun read(): JSONObject = try {
        file.read()?.let { JSONObject(String(it, Charsets.UTF_8)) } ?: JSONObject()
    } catch (e: Exception) {
        // Sin las credenciales solo hay que volver a conectar: los códigos no dependen de este fichero.
        Log.w(TAG, "Configuración de sincronización ilegible; se reinicia", e)
        JSONObject()
    }

    /**
     * Cifrar con el Keystore puede tardar cientos de milisegundos con StrongBox: nunca en el hilo
     * principal (provocaría tirones o un "La app no responde").
     */
    private suspend fun edit(block: JSONObject.() -> Unit) = withContext(Dispatchers.IO) {
        synchronized(this@SecureSettings) {
            val next = JSONObject(cache.toString()).apply(block)
            file.write(next.toString().toByteArray(Charsets.UTF_8))
            cache = next
        }
    }

    fun get(): SyncConfig? {
        val json = cache
        val server = json.optString(KEY_SERVER).takeIf { it.isNotBlank() } ?: return null
        val user = json.optString(KEY_USER).takeIf { it.isNotBlank() } ?: return null
        val pass = json.optString(KEY_APP_PASSWORD).takeIf { it.isNotBlank() } ?: return null
        val sealed = json.optString(KEY_SYNC_KEY_SEALED).takeIf { it.isNotBlank() }
        val key = json.optString(KEY_SYNC_KEY).takeIf { it.isNotBlank() }?.let { CryptoManager.keyFromBytes(CryptoManager.unb64(it)) }
            ?: sealed?.takeIf { vaultLock.isUnlocked }?.let { openKey(it) }
        return SyncConfig(
            credentials = NextcloudCredentials(server, user, pass, json.optString(KEY_USER_ID).takeIf { it.isNotBlank() }, json.optBoolean(KEY_OWN_PASSWORD)),
            key = key,
            // Sin contraseña de la app no hay nada que desbloquear: la clave se ha perdido y hay
            // que volver a pedir la contraseña maestra (en vez de esperar para siempre).
            keyLocked = key == null && sealed != null && vaultLock.isEnabled && !vaultLock.isUnlocked,
            lastRevision = json.optLong(KEY_LAST_REVISION, 0L),
            remoteEtag = json.optString(KEY_REMOTE_ETAG).takeIf { it.isNotBlank() },
            salt = json.optString(KEY_SALT).takeIf { it.isNotBlank() }?.let { CryptoManager.unb64(it) },
            iterations = json.optInt(KEY_ITERATIONS, CryptoManager.DEFAULT_PBKDF2_ITERATIONS),
            lastSync = json.optLong(KEY_LAST_SYNC, 0L)
        )
    }

    fun isConfigured(): Boolean = get() != null

    suspend fun save(credentials: NextcloudCredentials, key: SecretKey, salt: ByteArray, iterations: Int) = edit {
        putCredentials(credentials)
        putKey(key)
        put(KEY_SALT, CryptoManager.b64(salt))
        put(KEY_ITERATIONS, iterations)
    }

    /** Cambia solo las credenciales (tras volver a iniciar sesión); la clave de sincronización no cambia. */
    suspend fun saveCredentials(credentials: NextcloudCredentials) = edit { putCredentials(credentials) }

    private fun JSONObject.putCredentials(credentials: NextcloudCredentials) {
        put(KEY_SERVER, credentials.serverUrl.trim().trimEnd('/'))
        put(KEY_USER, credentials.username.trim())
        put(KEY_APP_PASSWORD, credentials.appPassword.trim())
        if (credentials.userId.isNullOrBlank()) remove(KEY_USER_ID) else put(KEY_USER_ID, credentials.userId)
        put(KEY_OWN_PASSWORD, credentials.ownPassword)
    }

    /** La contraseña maestra cambió en otro dispositivo: hay que pedirla de nuevo. */
    suspend fun clearKey() = edit {
        remove(KEY_SYNC_KEY)
        remove(KEY_SYNC_KEY_SEALED)
    }

    /**
     * Guarda la clave de sincronización como corresponda: con la contraseña de la app activada,
     * cifrada además con la clave de bóveda (quien lea los ficheros de la app no podría
     * descargar y abrir la bóveda de Nextcloud); sin ella, solo con el Keystore.
     */
    private fun JSONObject.putKey(key: SecretKey, sealed: Boolean = vaultLock.isEnabled) {
        remove(KEY_SYNC_KEY)
        remove(KEY_SYNC_KEY_SEALED)
        if (sealed) {
            put(KEY_SYNC_KEY_SEALED, CryptoManager.b64(VaultLock.seal(key.encoded, vaultLock.key(), AAD_SEALED_KEY)))
        } else {
            put(KEY_SYNC_KEY, CryptoManager.b64(key.encoded))
        }
    }

    private fun openKey(sealed: String): SecretKey? = try {
        CryptoManager.keyFromBytes(VaultLock.open(CryptoManager.unb64(sealed), vaultLock.key(), AAD_SEALED_KEY))
    } catch (e: Exception) {
        Log.w(TAG, "No se puede abrir la clave de sincronización", e)
        null
    }

    /** Vuelve a guardar [key] tras activar o desactivar la contraseña de la app. */
    suspend fun restoreKey(key: SecretKey?) {
        if (key == null || cache.length() == 0) return
        edit { putKey(key) }
    }

    /**
     * Deja [key] protegida solo con el Keystore. Se hace **antes** de quitar la contraseña de la
     * app: si la app se cierra a medias, la clave de sincronización sigue siendo legible.
     */
    suspend fun unsealKey(key: SecretKey?) {
        if (key == null || cache.length() == 0) return
        edit { putKey(key, sealed = false) }
    }

    suspend fun setLastSync(time: Long) = edit { put(KEY_LAST_SYNC, time) }

    suspend fun setLastRevision(revision: Long) = edit { put(KEY_LAST_REVISION, revision) }

    suspend fun setRemoteEtag(etag: String?) = edit {
        if (etag.isNullOrBlank()) remove(KEY_REMOTE_ETAG) else put(KEY_REMOTE_ETAG, etag)
    }

    suspend fun clear() {
        edit { keys().asSequence().toList().forEach { remove(it) } }
        clearOutbox()
    }

    // ------------------------------------------------------------------
    // Cambios pendientes de subir (con la contraseña de la app)
    // ------------------------------------------------------------------

    suspend fun outbox(): Outbox? = withContext(Dispatchers.IO) { synchronized(outboxFile) { readOutbox() } }

    private fun readOutbox(): Outbox? = try {
        outboxFile.read()?.let { JSONObject(String(it, Charsets.UTF_8)) }?.let { json ->
            Outbox(json.getString("content"), json.optString("etag").takeIf { it.isNotBlank() }, json.getLong("revision"))
        }
    } catch (e: Exception) {
        Log.w(TAG, "Cambios pendientes ilegibles; se subirán al desbloquear", e)
        null
    }

    suspend fun saveOutbox(outbox: Outbox) = withContext(Dispatchers.IO) {
        val json = JSONObject().put("content", outbox.content).put("revision", outbox.revision)
        if (outbox.baseEtag != null) json.put("etag", outbox.baseEtag)
        synchronized(outboxFile) { outboxFile.write(json.toString().toByteArray(Charsets.UTF_8)) }
    }

    /** Borra lo pendiente; con [expected], solo si no lo ha sustituido un cambio posterior. */
    suspend fun clearOutbox(expected: Outbox? = null) = withContext(Dispatchers.IO) {
        synchronized(outboxFile) {
            if (outboxFile.exists() && (expected == null || readOutbox() == expected)) outboxFile.delete()
        }
    }

    companion object {
        private const val TAG = "SecureSettings"
        private const val KEY_SERVER = "server"
        private const val KEY_USER = "user"
        private const val KEY_APP_PASSWORD = "app_password"
        private const val KEY_USER_ID = "user_id"
        private const val KEY_OWN_PASSWORD = "own_password"
        private const val KEY_SYNC_KEY = "sync_key"
        private const val KEY_SYNC_KEY_SEALED = "sync_key_sealed"
        private const val AAD_SEALED_KEY = "mis2fa:sync-key"
        private const val KEY_SALT = "salt"
        private const val KEY_ITERATIONS = "iterations"
        private const val KEY_LAST_SYNC = "last_sync"
        private const val KEY_LAST_REVISION = "last_revision"
        private const val KEY_REMOTE_ETAG = "remote_etag"

        /** Carpeta de la app dentro de Nextcloud. */
        const val REMOTE_FOLDER = "Mis2FA"

        @Volatile
        private var INSTANCE: SecureSettings? = null

        fun getInstance(context: Context): SecureSettings =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: SecureSettings(context.applicationContext).also { INSTANCE = it }
            }

        /**
         * URL WebDAV de la carpeta de la app: https://servidor/remote.php/dav/files/<usuario>/Mis2FA/
         * Si el usuario pega una URL WebDAV completa, se usa tal cual.
         */
        fun webDavRootUrl(creds: NextcloudCredentials): String {
            val server = creds.serverUrl.trim().trimEnd('/')
            if (server.contains("/remote.php/dav/files/")) return "$server/"
            val id = creds.userId?.takeIf { it.isNotBlank() } ?: creds.username.trim()
            val user = URLEncoder.encode(id, "UTF-8").replace("+", "%20")
            return "$server/remote.php/dav/files/$user/$REMOTE_FOLDER/"
        }

        private const val DAV_FILES = "/remote.php/dav/files/"

        /** Partes de una dirección de Nextcloud que no son la del servidor. */
        private val SERVER_PATH_ENDS = listOf("/remote.php", "/index.php", "/status.php", "/apps/")

        /**
         * Normaliza la dirección del servidor. Solo se admite HTTPS: devuelve null si es HTTP.
         *
         * - Copiada del navegador (`…/index.php/apps/files`, `…/login`): queda la del servidor.
         * - La dirección WebDAV que muestra Nextcloud (`…/dav/files/<usuario>/`) es la raíz de los
         *   ficheros del usuario: se le añade [REMOTE_FOLDER]. Si no, la bóveda quedaría fuera de
         *   la carpeta y no se vería desde un dispositivo conectado con la dirección normal.
         * - Una subcarpeta WebDAV (`…/dav/files/<usuario>/Otra`) se respeta: la eligió el usuario.
         */
        fun normalizeServerUrl(input: String): String? {
            val trimmed = input.trim().trimEnd('/')
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith("http://", ignoreCase = true)) return null
            val url = (if (trimmed.startsWith("https://", ignoreCase = true)) trimmed else "https://$trimmed")
                .substringBefore('?').substringBefore('#').trimEnd('/')
            val filesAt = url.indexOf(DAV_FILES)
            if (filesAt >= 0) {
                val folders = url.substring(filesAt + DAV_FILES.length).split('/').filter { it.isNotBlank() }
                return if (folders.size == 1) "$url/$REMOTE_FOLDER" else url
            }
            // La ruta empieza tras "https://servidor".
            val pathAt = url.indexOf('/', "https://".length).takeIf { it >= 0 } ?: return url
            val end = SERVER_PATH_ENDS.map { url.indexOf(it, pathAt) }.filter { it >= 0 }.minOrNull() ?: url.length
            return url.substring(0, end).removeSuffix("/login").trimEnd('/')
        }
    }
}
