// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.data.sync

import android.content.Context
import android.util.Log
import com.ferlagod.mis2fa.data.TokenRepository
import com.ferlagod.mis2fa.data.local.AppSettings
import com.ferlagod.mis2fa.data.local.NextcloudCredentials
import com.ferlagod.mis2fa.data.local.Outbox
import com.ferlagod.mis2fa.data.local.SecureSettings
import com.ferlagod.mis2fa.data.local.SyncConfig
import com.ferlagod.mis2fa.data.remote.RemoteFile
import com.ferlagod.mis2fa.data.remote.WebDavAuthException
import com.ferlagod.mis2fa.data.remote.WebDavClient
import com.ferlagod.mis2fa.data.remote.WebDavException
import com.ferlagod.mis2fa.data.remote.WebDavInvalidUrlException
import com.ferlagod.mis2fa.data.remote.WebDavPathNotFoundException
import com.ferlagod.mis2fa.data.remote.WebDavPreconditionFailedException
import com.ferlagod.mis2fa.data.remote.WebDavRedirectException
import com.ferlagod.mis2fa.data.remote.WebDavTooLargeException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.ferlagod.mis2fa.security.CryptoManager
import com.ferlagod.mis2fa.security.VaultLock
import com.ferlagod.mis2fa.security.VaultLockedException
import com.ferlagod.mis2fa.model.VaultData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URLDecoder
import java.security.MessageDigest
import javax.crypto.SecretKey

/** Motivo de un fallo de sincronización (la interfaz lo traduce a un texto). */
enum class SyncError {
    /** Usuario o contraseña de aplicación incorrectos. */
    AUTH,
    /** Sin conexión o el servidor no responde. */
    NETWORK,
    /** La dirección del servidor o el usuario no son correctos. */
    PATH_NOT_FOUND,
    /** Se ha vuelto a iniciar sesión con una cuenta distinta de la conectada. */
    ACCOUNT_MISMATCH,
    /** El servidor redirige a otra dirección. */
    REDIRECT,
    /** La contraseña maestra no abre la bóveda del servidor. */
    WRONG_PASSWORD,
    /** La contraseña maestra se cambió en otro dispositivo: hay que volver a escribirla. */
    PASSWORD_CHANGED,
    /** El fichero del servidor está dañado (no se toca). */
    REMOTE_CORRUPT,
    /** El fichero del servidor es de una versión más nueva de la app (no se toca). */
    REMOTE_NEWER,
    /** Solo se admiten servidores HTTPS. */
    HTTPS_REQUIRED,
    /** La bóveda del dispositivo no se puede leer. */
    LOCAL_UNREADABLE,
    SERVER,
    UNKNOWN
}

class SyncException(val error: SyncError, cause: Throwable? = null) : Exception(error.name, cause)

sealed interface SyncState {
    data object NotConfigured : SyncState
    data object Idle : SyncState
    data object Syncing : SyncState
    data class Success(val timestamp: Long) : SyncState
    data class Failed(val error: SyncError) : SyncState
}

/**
 * Sincronización con Nextcloud: un único fichero cifrado `Mis2FA/vault.json`.
 *
 * Cada sincronización descarga el fichero, lo fusiona con lo local ([SyncMerger]) y sube el
 * resultado con `If-Match`. Si otro dispositivo subió algo entretanto, el servidor responde 412
 * y se repite el ciclo, así que ningún cambio se pisa.
 */
class SyncManager private constructor(context: Context) {

    private val secure = SecureSettings.getInstance(context)
    private val appSettings = AppSettings.getInstance(context)
    private val repository = TokenRepository.getInstance(context)
    private val vaultLock = VaultLock.getInstance(context)
    private val mutex = Mutex()

    private val _rollback = MutableStateFlow(false)
    /** El servidor devolvió una bóveda más antigua que la última vista (ya reparada). */
    val rollbackDetected: StateFlow<Boolean> = _rollback.asStateFlow()

    fun dismissRollbackWarning() {
        _rollback.value = false
    }

    private val _state = MutableStateFlow<SyncState>(initialState())
    val state: StateFlow<SyncState> = _state.asStateFlow()

    private fun initialState(): SyncState {
        val config = secure.get() ?: return SyncState.NotConfigured
        return if (config.key == null && !config.keyLocked) SyncState.Failed(SyncError.PASSWORD_CHANGED) else SyncState.Idle
    }

    fun config(): SyncConfig? = secure.get()

    fun isConfigured(): Boolean = secure.isConfigured()

    private fun client(creds: NextcloudCredentials) =
        WebDavClient(SecureSettings.webDavRootUrl(creds), creds.username.trim(), creds.appPassword.trim())

    /**
     * Conecta una cuenta (o vuelve a escribir la contraseña maestra si cambió en otro dispositivo).
     * Si el servidor ya tiene una bóveda, la contraseña debe abrirla; si no, se crea una nueva.
     * Las cuentas del dispositivo se suben y se unen a las del servidor.
     *
     * @throws SyncException
     */
    suspend fun connect(
        serverUrl: String,
        username: String,
        appPassword: String,
        masterPassword: String,
        ownPassword: Boolean = false
    ) {
        val typed = SecureSettings.normalizeServerUrl(serverUrl) ?: throw SyncException(SyncError.HTTPS_REQUIRED)
        mutex.withLock {
            _state.value = SyncState.Syncing
            try {
                val server = WebDavClient.resolveServerUrl(typed)
                val user = username.trim()
                val pass = appPassword.trim()
                val userId = if (server.contains("/remote.php/dav/files/")) null
                else WebDavClient.fetchUserId(server, user, pass)?.takeIf { it != user }
                val creds = NextcloudCredentials(server, user, pass, userId, ownPassword)
                val client = client(creds)
                client.ensureRootFolder()
                val remote = client.download(FILE_NAME)
                if (remote != null) {
                    val envelope = VaultCodec.parse(String(remote.bytes, Charsets.UTF_8))
                    val key = VaultCodec.unlock(envelope, masterPassword)
                    secure.save(creds, key, envelope.salt, envelope.iterations)
                } else {
                    val (key, salt, iterations) = VaultCodec.newKey(masterPassword)
                    secure.save(creds, key, salt, iterations)
                }
                // Copia interna antes de mezclar con el servidor por primera vez.
                repository.snapshotNow()
            } catch (e: CancellationException) {
                _state.value = initialState()
                throw e
            } catch (e: Exception) {
                // Si sigue faltando la contraseña maestra, se vuelve a ese estado: es el que
                // ofrece el botón para escribirla.
                _state.value = initialState().let { if (it is SyncState.Idle) SyncState.Failed(map(e)) else it }
                throw SyncException(map(e), e)
            }
        }
        sync()
    }

    /** Sincroniza ahora. Nunca lanza excepciones: el resultado queda en [state]. */
    suspend fun sync(): SyncState = mutex.withLock {
        val config = secure.get() ?: return@withLock SyncState.NotConfigured.also { _state.value = it }
        // Con la contraseña de la app y la app bloqueada no se puede fusionar (se hará al
        // desbloquear), pero sí subir los cambios que ya se dejaron cifrados.
        if (config.keyLocked || repository.locked.value) return@withLock uploadOutbox(config).also { _state.value = it }
        val key = config.key ?: return@withLock SyncState.Failed(SyncError.PASSWORD_CHANGED).also { _state.value = it }
        if (repository.loadFailed.value) return@withLock SyncState.Failed(SyncError.LOCAL_UNREADABLE).also { _state.value = it }
        val previous = _state.value.takeIf { it !is SyncState.Syncing } ?: SyncState.Idle
        _state.value = SyncState.Syncing
        val result = try {
            syncOnce(client(config.credentials), config, key)
            val now = System.currentTimeMillis()
            secure.setLastSync(now)
            SyncState.Success(now)
        } catch (_: VaultLockedException) {
            // La app se bloqueó a mitad: no es un error, se sincroniza al desbloquear.
            previous
        } catch (e: CancellationException) {
            // Un cambio posterior la sustituye por otra (o el sistema la ha parado): no es un error.
            _state.value = previous
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Sincronización fallida", e)
            val error = map(e)
            if (error == SyncError.PASSWORD_CHANGED) secure.clearKey()
            SyncState.Failed(error)
        }
        _state.value = result
        result
    }

    private suspend fun syncOnce(client: WebDavClient, config: SyncConfig, key: SecretKey) {
        client.ensureRootFolder()
        repeat(MAX_ATTEMPTS) {
            val remote: RemoteFile? = client.download(FILE_NAME)
            remote?.clockOffsetMs?.let(appSettings::setClockOffset)
            try {
                if (remote == null) {
                    // Primera subida, o el fichero desapareció del servidor: se recrea con lo local.
                    val salt = config.salt ?: throw SyncException(SyncError.PASSWORD_CHANGED)
                    val local = repository.snapshotForSync()
                    val revision = maxOf(local.revision, config.lastRevision) + 1
                    val content = VaultCodec.encode(VaultCodec.FORMAT_SYNC, local.copy(revision = revision), key, salt, config.iterations)
                    val etag = client.upload(FILE_NAME, content, ifNoneMatch = true)
                    secure.setLastRevision(revision)
                    finishSync(local, etag)
                    return
                }
                val envelope = VaultCodec.parse(String(remote.bytes, Charsets.UTF_8))
                if (envelope.format != VaultCodec.FORMAT_SYNC) throw SyncException(SyncError.REMOTE_CORRUPT)
                if (!envelope.sameParams(config.salt, config.iterations) || !envelope.verify(key)) {
                    throw SyncException(SyncError.PASSWORD_CHANGED)
                }
                val remoteData = envelope.decrypt(key)
                // Versión más antigua que la última vista: el servidor restauró una copia vieja o
                // alguien la ha sustituido. La fusión por unión no pierde nada; se vuelve a subir
                // lo de este dispositivo con una versión nueva y se avisa.
                val rolledBack = remoteData.revision < config.lastRevision
                if (rolledBack) {
                    Log.w(TAG, "Bóveda del servidor más antigua (${remoteData.revision} < ${config.lastRevision})")
                    _rollback.value = true
                }
                val local = repository.mergeFromRemote(remoteData)
                if (rolledBack || !SyncMerger.sameContent(local, remoteData)) {
                    val revision = maxOf(local.revision, remoteData.revision, config.lastRevision) + 1
                    val content = VaultCodec.encode(VaultCodec.FORMAT_SYNC, local.copy(revision = revision), key, envelope.salt, envelope.iterations)
                    val etag = replace(client, remote, content)
                    secure.setLastRevision(revision)
                    finishSync(local, etag)
                } else {
                    if (remoteData.revision > config.lastRevision) secure.setLastRevision(remoteData.revision)
                    finishSync(local, remote.etag)
                }
                return
            } catch (_: WebDavPreconditionFailedException) {
                // Otro dispositivo subió cambios mientras tanto: se vuelve a descargar y fusionar.
            }
        }
        throw SyncException(SyncError.SERVER)
    }

    /**
     * Con la contraseña de la app activada, deja [vault] cifrada con la clave de sincronización
     * para poder subirla aunque la app se bloquee (o el sistema la cierre) antes de sincronizar.
     * Nunca lanza excepciones: si no se puede, el cambio se sube al desbloquear.
     */
    suspend fun prepareOutbox(vault: VaultData) {
        if (!vaultLock.isEnabled) return
        try {
            val config = secure.get() ?: return
            val key = config.key ?: return
            val salt = config.salt ?: return
            val revision = maxOf(vault.revision, config.lastRevision) + 1
            val content = withContext(Dispatchers.Default) {
                VaultCodec.encode(VaultCodec.FORMAT_SYNC, vault.copy(revision = revision), key, salt, config.iterations)
            }
            secure.saveOutbox(Outbox(content, config.remoteEtag, revision))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "No se pudieron preparar los cambios para subirlos con la app bloqueada", e)
        }
    }

    /**
     * Sube los cambios preparados por [prepareOutbox] sin necesidad de abrir la bóveda. Solo si el
     * fichero del servidor sigue siendo el que este dispositivo vio al hacer el cambio: si otro
     * dispositivo lo ha modificado, hay que fusionar y se espera al desbloqueo.
     */
    private suspend fun uploadOutbox(config: SyncConfig): SyncState {
        val previous = _state.value.takeIf { it !is SyncState.Syncing } ?: SyncState.Idle
        val outbox = secure.outbox() ?: return previous
        return try {
            val etag = client(config.credentials)
                .upload(FILE_NAME, outbox.content, ifMatch = outbox.baseEtag, ifNoneMatch = outbox.baseEtag == null)
            secure.setLastRevision(outbox.revision)
            secure.setRemoteEtag(etag)
            secure.clearOutbox(outbox)
            val now = System.currentTimeMillis()
            secure.setLastSync(now)
            SyncState.Success(now)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 404/409: falta la carpeta; 412: el fichero cambió. Lo resuelve la sincronización completa.
            if (e is WebDavException && e.code in listOf(404, 409, 412)) return previous
            Log.w(TAG, "No se pudieron subir los cambios pendientes", e)
            SyncState.Failed(map(e))
        }
    }

    /**
     * Anota la versión del servidor recién sincronizada ([synced]). Si entretanto hubo otro
     * cambio en el dispositivo, vuelve a prepararlo sobre esa versión.
     */
    private suspend fun finishSync(synced: VaultData, etag: String?) {
        secure.setRemoteEtag(etag)
        try {
            repository.withVault { current ->
                if (SyncMerger.sameContent(current, synced)) secure.clearOutbox() else prepareOutbox(current)
            }
        } catch (_: VaultLockedException) {
            // Bloqueada justo al terminar: lo pendiente, si lo hay, se resuelve al desbloquear.
        }
    }

    /**
     * Cambia la contraseña maestra: vuelve a cifrar la bóveda del servidor con una clave nueva.
     * El resto de dispositivos pedirán la contraseña nueva en su próxima sincronización.
     *
     * @throws SyncException
     */
    suspend fun changePassword(currentPassword: String, newPassword: String) {
        if (!verifyCurrentPassword(currentPassword)) throw SyncException(SyncError.WRONG_PASSWORD)
        val first = sync()
        if (first !is SyncState.Success) throw SyncException((first as? SyncState.Failed)?.error ?: SyncError.UNKNOWN)
        mutex.withLock {
            val config = secure.get() ?: throw SyncException(SyncError.UNKNOWN)
            val key = config.key ?: throw SyncException(SyncError.PASSWORD_CHANGED)
            try {
                val client = client(config.credentials)
                val remote = client.download(FILE_NAME) ?: throw SyncException(SyncError.SERVER)
                val envelope = VaultCodec.parse(String(remote.bytes, Charsets.UTF_8))
                if (!envelope.verify(key)) throw SyncException(SyncError.PASSWORD_CHANGED)
                val merged = repository.mergeFromRemote(envelope.decrypt(key))
                val (newKey, salt, iterations) = VaultCodec.newKey(newPassword)
                val revision = maxOf(merged.revision, config.lastRevision) + 1
                val content = VaultCodec.encode(VaultCodec.FORMAT_SYNC, merged.copy(revision = revision), newKey, salt, iterations)
                // Una vez subida hay que guardar la clave nueva aunque se cierre la pantalla.
                withContext(NonCancellable) {
                    val etag = replace(client, remote, content)
                    secure.setLastRevision(revision)
                    secure.save(config.credentials, newKey, salt, iterations)
                    finishSync(merged, etag)
                }
                secure.setLastSync(System.currentTimeMillis())
                _state.value = SyncState.Success(System.currentTimeMillis())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw SyncException(map(e), e)
            }
        }
    }

    /**
     * Comprueba la contraseña maestra actual sin tocar la red: deriva la clave con el salt y las
     * iteraciones guardados y la compara (en tiempo constante) con la clave guardada.
     */
    suspend fun verifyCurrentPassword(password: String): Boolean {
        val config = secure.get() ?: return false
        val stored = config.key?.encoded ?: return false
        val salt = config.salt ?: return false
        return withContext(Dispatchers.Default) {
            CryptoManager.passwordVariants(password).any { variant ->
                MessageDigest.isEqual(CryptoManager.deriveKey(variant, salt, config.iterations).encoded, stored)
            }
        }
    }

    /**
     * Sustituye el fichero remoto solo si sigue siendo [remote].
     *
     * Con ETag se usa `If-Match`. Algunos servidores o proxies no lo envían: antes se mandaba
     * `If-None-Match: *` sobre un fichero que ya existe, que siempre da 412, y la sincronización
     * no terminaba nunca. Sin ETag se vuelve a descargar justo antes y se compara el contenido
     * (queda una ventana mínima, inevitable sin ayuda del servidor).
     *
     * @return el ETag nuevo, si el servidor lo envía.
     * @throws WebDavPreconditionFailedException si el fichero cambió entretanto.
     */
    private suspend fun replace(client: WebDavClient, remote: RemoteFile, content: String): String? {
        if (remote.etag != null) return client.upload(FILE_NAME, content, ifMatch = remote.etag)
        Log.w(TAG, "El servidor no envía ETag: se comprueba el contenido antes de subir")
        val current = client.download(FILE_NAME)
        if (current == null || !current.bytes.contentEquals(remote.bytes)) throw WebDavPreconditionFailedException()
        return client.upload(FILE_NAME, content)
    }

    /**
     * Sustituye las credenciales tras volver a iniciar sesión en el navegador (la contraseña de
     * aplicación anterior se revocó o caducó). Tiene que ser la misma cuenta: con otra, la bóveda
     * acabaría en la carpeta de otro usuario.
     *
     * @throws SyncException
     */
    suspend fun renewLogin(username: String, appPassword: String) = mutex.withLock {
        val current = secure.get()?.credentials ?: throw SyncException(SyncError.UNKNOWN)
        try {
            val base = current.serverUrl.substringBefore("/remote.php").trimEnd('/')
            val newId = WebDavClient.fetchUserId(base, username, appPassword) ?: username
            val inPath = current.serverUrl.substringAfter("/remote.php/dav/files/", "").substringBefore('/')
                .takeIf { it.isNotEmpty() }?.let { URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }
            val currentId = inPath ?: current.userId ?: current.username
            if (!newId.equals(currentId, ignoreCase = true)) throw SyncException(SyncError.ACCOUNT_MISMATCH)
            secure.saveCredentials(
                current.copy(username = username, appPassword = appPassword, userId = currentId.takeIf { it != username }, ownPassword = true)
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw SyncException(map(e), e)
        }
    }

    /**
     * Desconecta la cuenta. Las cuentas del dispositivo y las del servidor no se tocan.
     *
     * @return las credenciales que se usaban, para revocarlas si eran solo de esta app.
     */
    suspend fun disconnect(): NextcloudCredentials? = mutex.withLock {
        val credentials = secure.get()?.credentials
        secure.clear()
        _state.value = SyncState.NotConfigured
        credentials
    }

    internal fun map(e: Throwable): SyncError = when (e) {
        is SyncException -> e.error
        is WrongPasswordException -> SyncError.WRONG_PASSWORD
        is NewerVaultVersionException -> SyncError.REMOTE_NEWER
        is InvalidVaultFileException -> SyncError.REMOTE_CORRUPT
        is WebDavAuthException -> SyncError.AUTH
        is WebDavRedirectException -> SyncError.REDIRECT
        is WebDavPathNotFoundException -> SyncError.PATH_NOT_FOUND
        is WebDavInvalidUrlException -> SyncError.PATH_NOT_FOUND
        is WebDavPreconditionFailedException -> SyncError.SERVER
        is WebDavTooLargeException -> SyncError.REMOTE_CORRUPT
        is WebDavException -> if (e.code == 404) SyncError.PATH_NOT_FOUND else SyncError.SERVER
        is IOException -> SyncError.NETWORK
        // El check() de TokenRepository cuando la bóveda local no se puede leer.
        is IllegalStateException -> if (repository.loadFailed.value) SyncError.LOCAL_UNREADABLE else SyncError.UNKNOWN
        else -> SyncError.UNKNOWN
    }

    companion object {
        private const val TAG = "SyncManager"
        const val FILE_NAME = "vault.json"
        private const val MAX_ATTEMPTS = 4

        @Volatile
        private var INSTANCE: SyncManager? = null

        fun getInstance(context: Context): SyncManager =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: SyncManager(context.applicationContext).also { INSTANCE = it }
            }
    }
}
