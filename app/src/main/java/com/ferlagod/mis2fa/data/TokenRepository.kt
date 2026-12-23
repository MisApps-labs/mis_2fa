// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.data

import android.content.Context
import android.util.Log
import com.ferlagod.mis2fa.data.local.VaultStore
import com.ferlagod.mis2fa.data.sync.SyncMerger
import com.ferlagod.mis2fa.model.OtpType
import com.ferlagod.mis2fa.model.Token
import com.ferlagod.mis2fa.model.VaultData
import com.ferlagod.mis2fa.security.VaultLock
import com.ferlagod.mis2fa.security.VaultLockedException
import com.ferlagod.mis2fa.util.TrustedClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

/** Resultado de añadir varias cuentas a la vez. */
data class AddResult(val added: Int, val duplicates: Int)

/**
 * Fuente única de verdad de las cuentas. Cada cambio se guarda cifrado en el dispositivo antes
 * de publicarse, y avisa a [onLocalChange] para subirlo a Nextcloud.
 */
class TokenRepository private constructor(context: Context) {

    private val store = VaultStore(context.applicationContext)
    private val vaultLock = VaultLock.getInstance(context.applicationContext)
    private val mutex = Mutex()

    private val _vault = MutableStateFlow(VaultData())
    val vault: StateFlow<VaultData> = _vault.asStateFlow()

    /** La bóveda local no se pudo leer. Mientras sea true no se escribe nada (para no perder datos). */
    private val _loadFailed = MutableStateFlow(false)
    val loadFailed: StateFlow<Boolean> = _loadFailed.asStateFlow()

    /**
     * Se llama tras cada cambio hecho por el usuario (no tras aplicar una sincronización), con la
     * bóveda resultante y antes de que se pueda bloquear. No debe modificar la bóveda.
     */
    @Volatile
    var onLocalChange: (suspend (VaultData) -> Unit)? = null

    /** La bóveda está cifrada con la contraseña de la app y aún no se ha desbloqueado. */
    private val _locked = MutableStateFlow(false)
    val locked: StateFlow<Boolean> = _locked.asStateFlow()

    init {
        reload()
    }

    fun reload() {
        try {
            _vault.value = store.load()
            _loadFailed.value = false
            _locked.value = false
        } catch (_: VaultLockedException) {
            _vault.value = VaultData()
            _locked.value = true
        } catch (e: Exception) {
            Log.e(TAG, "No se puede abrir la bóveda local", e)
            _loadFailed.value = true
        }
    }

    fun snapshot(): VaultData = _vault.value

    /**
     * Contenido para subirlo al servidor. A diferencia de [snapshot], nunca devuelve la bóveda
     * vacía que queda en memoria al bloquear: subirla dejaría la copia del servidor sin cuentas.
     *
     * @throws VaultLockedException si la app está bloqueada.
     */
    suspend fun snapshotForSync(): VaultData = withVault { it }

    /** Ejecuta [block] con el contenido actual sin que pueda cambiar ni bloquearse mientras tanto. */
    suspend fun <T> withVault(block: suspend (VaultData) -> T): T = mutex.withLock {
        check(!_loadFailed.value) { "La bóveda local no se puede leer" }
        if (_locked.value) throw VaultLockedException()
        block(_vault.value)
    }

    fun find(id: String): Token? = _vault.value.tokens.firstOrNull { it.id == id }

    /**
     * Momento de modificación estrictamente posterior al anterior, aunque el reloj vaya hacia atrás.
     * Se usa la hora del servidor si se conoce ([TrustedClock]): así un móvil con la fecha mal
     * puesta no gana (ni pierde) todos los conflictos de sincronización.
     */
    private fun stamp(previous: Long) = stamp(TrustedClock.serverTime(), previous)

    private suspend fun mutate(notify: Boolean = true, block: (VaultData) -> VaultData): VaultData = mutex.withLock {
        check(!_loadFailed.value) { "La bóveda local no se puede leer" }
        if (_locked.value) throw VaultLockedException()
        val current = _vault.value
        val next = block(current)
        if (next != current) {
            withContext(Dispatchers.IO) { store.save(next) }
            _vault.value = next
            if (notify) onLocalChange?.invoke(next)
        }
        next
    }

    /** Añade cuentas (ver [addTokens]). */
    suspend fun add(tokens: List<Token>): AddResult {
        var result = AddResult(0, 0)
        if (tokens.size > 1) withContext(Dispatchers.IO) { store.snapshotNow() }
        mutate { current ->
            val (next, r) = addTokens(current, tokens, TrustedClock.serverTime())
            result = r
            next
        }
        return result
    }

    /**
     * Guarda una edición aplicando solo los campos que el usuario cambió ([original] es la cuenta
     * tal como se abrió en el editor) sobre la versión actual. Así no se deshace lo que llegó por
     * sincronización mientras se editaba (fijada, icono, contador HOTP…).
     */
    suspend fun applyEdit(original: Token, edited: Token) = mutate { current ->
        current.copy(tokens = current.tokens.map { if (it.id == original.id) mergeEdit(it, original, edited).copy(updatedAt = stamp(it.updatedAt)) else it })
    }

    suspend fun update(token: Token) = mutate { current ->
        current.copy(tokens = current.tokens.map { if (it.id == token.id) token.copy(updatedAt = stamp(it.updatedAt)) else it })
    }

    private suspend fun modify(ids: Collection<String>, change: (Token) -> Token) = mutate { current ->
        current.copy(tokens = current.tokens.map { if (it.id in ids) change(it).copy(updatedAt = stamp(it.updatedAt)) else it })
    }

    /** Pone los iconos descargados (id → icono) de una vez, para guardar y sincronizar una sola vez. */
    suspend fun setIcons(icons: Map<String, String>) = modify(icons.keys) { it.copy(icon = icons[it.id]) }

    /**
     * Orden manual: coloca las cuentas en el orden de [orderedIds] (las demás no cambian).
     * Solo se modifican las que cambian de posición, para no sincronizar cambios de más.
     */
    suspend fun setOrder(orderedIds: List<String>) {
        val positions = orderedIds.withIndex().associate { (i, id) -> id to (i + 1L) * 1024 }
        modify(positions.filter { (id, pos) -> find(id)?.position != pos }.keys) { it.copy(position = positions.getValue(it.id)) }
    }

    suspend fun setPinned(id: String, pinned: Boolean) = modify(listOf(id)) { it.copy(pinned = pinned) }

    suspend fun trash(ids: Collection<String>) = modify(ids) { it.copy(trashedAt = TrustedClock.serverTime()) }

    suspend fun restore(ids: Collection<String>) = modify(ids) { it.copy(trashedAt = null) }

    /** HOTP: avanza el contador para obtener el siguiente código. */
    suspend fun incrementCounter(id: String) = modify(listOf(id)) {
        if (it.type == OtpType.HOTP) it.copy(counter = it.counter + 1) else it
    }

    /** Borra definitivamente (solo desde la papelera) y deja una lápida para el resto de dispositivos. */
    suspend fun deletePermanently(ids: Collection<String>) {
        var deleted = emptySet<String>()
        mutate { current ->
            val now = TrustedClock.serverTime()
            val targets = current.tokens.filter { it.id in ids && it.isTrashed }.map { it.id }.toSet()
            deleted = targets
            current.copy(
                tokens = current.tokens.filterNot { it.id in targets },
                tombstones = current.tombstones + targets.associateWith { now }
            )
        }
        // Borrado definitivo de verdad: tampoco quedan en las copias internas.
        withContext(Dispatchers.IO) { store.purgeFromSnapshots(deleted) }
    }

    suspend fun emptyTrash() = deletePermanently(_vault.value.trashed.map { it.id })

    /**
     * Integra lo que llega del servidor. Se vuelve a fusionar con el estado actual por si el usuario
     * cambió algo mientras se sincronizaba.
     *
     * @return el estado local resultante.
     */
    suspend fun mergeFromRemote(remote: VaultData): VaultData = mutate(notify = false) { current ->
        val now = TrustedClock.serverTime()
        // Fechas imposibles (de un dispositivo con el reloj adelantado) se corrigen en los dos
        // lados antes de fusionar, para que no ganen todos los conflictos durante meses.
        val limit = now + SyncMerger.MAX_FUTURE_MS
        val merged = SyncMerger.purgeTombstones(
            SyncMerger.merge(SyncMerger.clampFuture(current, limit, now), SyncMerger.clampFuture(remote, limit, now)),
            now
        )
        if (SyncMerger.sameContent(merged, current)) current else merged
    }

    /**
     * Cierra la bóveda (contraseña de la app): borra de la memoria la clave y las cuentas.
     * Sin contraseña de la app no hace nada (el bloqueo es solo de la interfaz).
     */
    suspend fun lock() = mutex.withLock {
        if (!vaultLock.isEnabled) return@withLock
        vaultLock.lock()
        _vault.value = VaultData()
        _locked.value = true
    }

    /** Vuelve a leer la bóveda tras desbloquear [VaultLock]. */
    suspend fun unlock() = mutex.withLock { withContext(Dispatchers.IO) { reload() } }

    /** Activa la contraseña de la app y vuelve a cifrar la bóveda y sus instantáneas. */
    suspend fun enablePassword(password: String) = mutex.withLock {
        check(!_loadFailed.value && !_locked.value)
        vaultLock.enable(password)
        withContext(Dispatchers.IO) { store.reencryptAll(_vault.value, previousKey = null, newKey = vaultLock.key()) }
    }

    /** Desactiva la contraseña de la app: la bóveda vuelve a cifrarse solo con el Keystore. */
    suspend fun disablePassword() = mutex.withLock {
        check(!_loadFailed.value && !_locked.value)
        // Primero se reescribe todo sin la capa interior y después se borra la configuración: si
        // la app se cerrara entre medias, los datos seguirían siendo legibles.
        withContext(Dispatchers.IO) { store.reencryptAll(_vault.value, previousKey = vaultLock.key(), newKey = null) }
        vaultLock.disable()
    }

    /** Copia de seguridad interna antes de una operación arriesgada. */
    suspend fun snapshotNow() = withContext(Dispatchers.IO) { store.snapshotNow() }

    companion object {
        private const val TAG = "TokenRepository"

        private fun stamp(now: Long, previous: Long) = maxOf(now, previous + 1)

        /** Lo que cambió entre [original] y [edited], aplicado sobre [current]. */
        internal fun mergeEdit(current: Token, original: Token, edited: Token): Token {
            fun <T> pick(get: (Token) -> T): T = if (get(edited) != get(original)) get(edited) else get(current)
            return current.copy(
                issuer = pick { it.issuer },
                account = pick { it.account },
                secret = pick { it.secret },
                type = pick { it.type },
                algorithm = pick { it.algorithm },
                digits = pick { it.digits },
                period = pick { it.period },
                counter = pick { it.counter },
                icon = pick { it.icon },
                pinned = pick { it.pinned },
                tags = pick { it.tags }
            )
        }

        /**
         * Añade [tokens] a [current] evitando duplicados (mismo secreto, emisor y cuenta). Si el
         * duplicado estaba en la papelera, se restaura.
         *
         * Cada cuenta nueva recibe un id nuevo: una copia de seguridad trae los ids originales y,
         * si la cuenta se editó después, coincidiría el id pero no la identidad. Dos cuentas con el
         * mismo id romperían la lista y la sincronización se quedaría solo con una.
         */
        internal fun addTokens(current: VaultData, tokens: List<Token>, now: Long): Pair<VaultData, AddResult> {
            var added = 0
            var duplicates = 0
            val list = current.tokens.toMutableList()
            val seen = list.associateBy { it.identityKey }.toMutableMap()
            for (incoming in tokens) {
                val existing = seen[incoming.identityKey]
                if (existing != null) {
                    if (existing.isTrashed) {
                        val restored = existing.copy(trashedAt = null, updatedAt = stamp(now, existing.updatedAt))
                        list[list.indexOfFirst { it.id == existing.id }] = restored
                        seen[incoming.identityKey] = restored
                        added++
                    } else {
                        duplicates++
                    }
                    continue
                }
                val token = incoming.copy(id = UUID.randomUUID().toString(), createdAt = now, updatedAt = now, trashedAt = null)
                list += token
                seen[token.identityKey] = token
                added++
            }
            return current.copy(tokens = list) to AddResult(added, duplicates)
        }

        @Volatile
        private var INSTANCE: TokenRepository? = null

        fun getInstance(context: Context): TokenRepository =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: TokenRepository(context.applicationContext).also { INSTANCE = it }
            }
    }
}
