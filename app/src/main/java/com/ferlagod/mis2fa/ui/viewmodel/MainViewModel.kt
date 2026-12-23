// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.ui.viewmodel

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.ferlagod.mis2fa.R
import com.ferlagod.mis2fa.data.AddResult
import com.ferlagod.mis2fa.data.TokenRepository
import com.ferlagod.mis2fa.data.backup.ImportContent
import com.ferlagod.mis2fa.data.backup.ForeignBackups
import com.ferlagod.mis2fa.data.backup.ImportParser
import com.ferlagod.mis2fa.data.backup.ImportPreview
import com.ferlagod.mis2fa.data.local.AppSettings
import com.ferlagod.mis2fa.data.local.SecureSettings
import com.ferlagod.mis2fa.security.VaultLock
import com.ferlagod.mis2fa.data.local.LockTimeout
import com.ferlagod.mis2fa.data.local.SortOrder
import com.ferlagod.mis2fa.data.local.ThemeMode
import com.ferlagod.mis2fa.data.remote.LoginFlow
import com.ferlagod.mis2fa.data.remote.ServiceIcons
import com.ferlagod.mis2fa.data.remote.WebDavClient
import com.ferlagod.mis2fa.data.sync.SyncError
import com.ferlagod.mis2fa.data.sync.SyncException
import com.ferlagod.mis2fa.data.sync.SyncManager
import com.ferlagod.mis2fa.data.sync.SyncState
import com.ferlagod.mis2fa.data.sync.SyncWorker
import com.ferlagod.mis2fa.data.sync.VaultCodec
import com.ferlagod.mis2fa.data.sync.NewerVaultVersionException
import com.ferlagod.mis2fa.data.sync.WrongPasswordException
import com.ferlagod.mis2fa.model.Token
import com.ferlagod.mis2fa.otp.GoogleMigration
import com.ferlagod.mis2fa.otp.OtpAuthUri
import com.ferlagod.mis2fa.ui.components.syncErrorRes
import com.ferlagod.mis2fa.util.QrCodes
import com.ferlagod.mis2fa.util.TextSearch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Avisos puntuales para la interfaz (se muestran como snackbar). */
sealed interface UiEvent {
    data class Text(@param:StringRes val res: Int, val args: List<Any> = emptyList()) : UiEvent
    data class Plural(@param:PluralsRes val res: Int, val count: Int) : UiEvent
    /** Cuentas enviadas a la papelera (con "Deshacer"). */
    data class Trashed(val ids: List<String>) : UiEvent
}

/** Resultado de leer un QR o un enlace. */
sealed interface ScanOutcome {
    data class Added(val name: String) : ScanOutcome
    data class Duplicate(val name: String) : ScanOutcome
    /** Un QR de un lote de Google Authenticator (index empieza en 0). */
    data class Batch(val result: AddResult, val index: Int, val size: Int, val id: Long = 0, val skipped: Int = 0) : ScanOutcome
    data object NotOtp : ScanOutcome
}

/** Inicio de sesión de Nextcloud en el navegador. */
sealed interface LoginFlowState {
    data object Idle : LoginFlowState
    data object Starting : LoginFlowState
    /** Esperando a que el usuario autorice la app en [loginUrl]. */
    class Waiting(val loginUrl: String) : LoginFlowState
    /** Autorizada: falta la contraseña maestra para conectar. */
    class Done(val server: String, val username: String, val appPassword: String) : LoginFlowState
    class Error(@param:StringRes val res: Int) : LoginFlowState
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application
    private val repository = TokenRepository.getInstance(application)
    private val syncManager = SyncManager.getInstance(application)
    private val appSettings = AppSettings.getInstance(application)
    private val secure = SecureSettings.getInstance(application)
    val vaultLock = VaultLock.getInstance(application)

    val settings = appSettings.state
    val syncState: StateFlow<SyncState> = syncManager.state
    val syncRollback: StateFlow<Boolean> = syncManager.rollbackDetected
    fun dismissRollbackWarning() = syncManager.dismissRollbackWarning()
    val loadFailed: StateFlow<Boolean> = repository.loadFailed
    /** La bóveda está cifrada con la contraseña de la app y bloqueada. */
    val vaultLocked: StateFlow<Boolean> = repository.locked
    val appPasswordEnabled: StateFlow<Boolean> = vaultLock.enabled
    val biometricEnabled: StateFlow<Boolean> = vaultLock.biometric

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    val activeTokens: StateFlow<List<Token>> = combine(repository.vault, settings) { vault, s ->
        sortTokens(vault.active, s.sortOrder)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, sortTokens(repository.snapshot().active, settings.value.sortOrder))

    /** Etiqueta por la que se filtra el inicio (null = todas). */
    private val _tagFilter = MutableStateFlow<String?>(null)
    val tagFilter: StateFlow<String?> = _tagFilter.asStateFlow()

    /** Todas las etiquetas en uso, por orden alfabético. */
    val allTags: StateFlow<List<String>> = activeTokens
        .map { tokens -> tokens.flatMap { it.tags }.distinctBy { it.lowercase() }.sortedBy { TextSearch.fold(it) } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val visibleTokens: StateFlow<List<Token>> = combine(activeTokens, _searchQuery, _tagFilter) { tokens, query, tag ->
        tokens
            .filter { t -> tag == null || t.tags.any { it.equals(tag, ignoreCase = true) } }
            .filter { t -> query.isBlank() || TextSearch.matches(query, t.issuer, t.account, *t.tags.toTypedArray()) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, activeTokens.value)

    fun setTagFilter(tag: String?) {
        _tagFilter.value = tag
    }

    val trashedTokens: StateFlow<List<Token>> = repository.vault
        .map { v -> v.trashed.sortedByDescending { it.trashedAt } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, repository.snapshot().trashed)

    private val _events = MutableSharedFlow<UiEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<UiEvent> = _events.asSharedFlow()

    /** Operación larga en curso (importar, exportar, conectar…). */
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** Cuentas leídas de un fichero, pendientes de que el usuario elija cuáles importar. */
    private val _importPreview = MutableStateFlow<ImportPreview?>(null)
    val importPreview: StateFlow<ImportPreview?> = _importPreview.asStateFlow()

    /** Copia cifrada pendiente de contraseña para importarla. */
    private val _pendingEncryptedImport = MutableStateFlow<ImportContent?>(null)
    /** [ImportContent.Encrypted] (Mis 2FA) o [ImportContent.ForeignEncrypted] (Aegis, 2FAS). */
    val pendingEncryptedImport: StateFlow<ImportContent?> = _pendingEncryptedImport.asStateFlow()

    init {
        // Quien actualiza desde una versión sin tutorial ya tiene cuentas: no se le enseña.
        if (!settings.value.onboardingDone && (repository.loadFailed.value || repository.snapshot().tokens.isNotEmpty())) {
            appSettings.setOnboardingDone()
        }
    }

    private fun emit(event: UiEvent) {
        _events.tryEmit(event)
    }

    private fun sortTokens(tokens: List<Token>, order: SortOrder): List<Token> {
        val byOrder = when (order) {
            SortOrder.ISSUER -> compareBy<Token>({ TextSearch.fold(it.displayName) }, { TextSearch.fold(it.account) })
            SortOrder.ACCOUNT -> compareBy<Token>({ TextSearch.fold(it.account.ifBlank { it.displayName }) }, { TextSearch.fold(it.issuer) })
            SortOrder.NEWEST -> compareByDescending { it.createdAt }
            SortOrder.OLDEST -> compareBy { it.createdAt }
            // Orden manual; las cuentas aún sin colocar van al final, por antigüedad.
            SortOrder.CUSTOM -> compareBy<Token>({ if (it.position == 0L) Long.MAX_VALUE else it.position }, { it.createdAt })
        }
        return tokens.sortedWith(compareByDescending<Token> { it.pinned }.then(byOrder))
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun findToken(id: String): Token? = repository.find(id)

    // ------------------------------------------------------------------
    // Cuentas
    // ------------------------------------------------------------------

    /** [original]: la cuenta tal como se abrió en el editor (null = cuenta nueva). */
    fun saveToken(token: Token, original: Token?, onDone: () -> Unit) = viewModelScope.launch {
        guarded {
            if (original == null) {
                val result = repository.add(listOf(token))
                if (result.added == 0) emit(UiEvent.Text(R.string.account_duplicate, listOf(token.displayName)))
                else emit(UiEvent.Text(R.string.account_added, listOf(token.displayName)))
            } else {
                repository.applyEdit(original, token)
                emit(UiEvent.Text(R.string.account_saved))
            }
            onDone()
        }
    }

    fun trash(ids: List<String>) = viewModelScope.launch {
        guarded {
            repository.trash(ids)
            emit(UiEvent.Trashed(ids))
        }
    }

    fun restore(ids: List<String>) = viewModelScope.launch { guarded { repository.restore(ids) } }

    fun deletePermanently(ids: List<String>) = viewModelScope.launch {
        guarded {
            repository.deletePermanently(ids)
            emit(UiEvent.Plural(R.plurals.accounts_deleted, ids.size))
        }
    }

    fun emptyTrash() = viewModelScope.launch {
        guarded {
            val count = trashedTokens.value.size
            repository.emptyTrash()
            emit(UiEvent.Plural(R.plurals.accounts_deleted, count))
        }
    }

    /**
     * Orden manual: sube (-1) o baja (+1) una cuenta un puesto, sin salir de su grupo (fijadas
     * o no). Si el orden no era manual, pasa a serlo partiendo del orden que se estaba viendo.
     */
    fun moveToken(id: String, delta: Int) = viewModelScope.launch {
        guarded {
            val list = activeTokens.value.toMutableList()
            val index = list.indexOfFirst { it.id == id }
            val target = index + delta
            if (index < 0 || target !in list.indices || list[target].pinned != list[index].pinned) return@guarded
            list.add(target, list.removeAt(index))
            repository.setOrder(list.map { it.id })
            if (settings.value.sortOrder != SortOrder.CUSTOM) appSettings.setSortOrder(SortOrder.CUSTOM)
        }
    }

    fun togglePin(id: String) = viewModelScope.launch {
        guarded {
            val token = repository.find(id) ?: return@guarded
            repository.setPinned(id, !token.pinned)
        }
    }

    // ------------------------------------------------------------------
    // Iconos de los servicios (solo a petición del usuario)
    // ------------------------------------------------------------------

    /** Descarga el icono de [domain] desde su web. */
    suspend fun fetchIcon(domain: String): String? = try {
        ServiceIcons.fetch(domain)
    } catch (e: Exception) {
        Log.i(TAG, "No se pudo descargar el icono", e)
        null
    }

    /** Dominios que se consultarán al buscar los iconos que faltan (se enseñan antes de confirmar). */
    fun domainsForMissingIcons(): List<String> =
        accountsWithoutIcon().mapNotNull { ServiceIcons.guessDomain(it.issuer) }.distinct().sorted()

    /** Cuentas activas sin icono y con un emisor del que se puede adivinar el dominio. */
    fun accountsWithoutIcon(): List<Token> =
        repository.snapshot().active.filter { it.icon == null && ServiceIcons.guessDomain(it.issuer) != null }

    /**
     * Busca el icono de cada cuenta que no lo tiene, a partir de su emisor. Cada dominio se pide
     * una sola vez y como mucho 4 a la vez.
     */
    fun fetchMissingIcons() = viewModelScope.launch {
        if (_busy.value) return@launch
        _busy.value = true
        try {
            val pending = accountsWithoutIcon()
            val byDomain = pending.groupBy { ServiceIcons.guessDomain(it.issuer)!! }
            val limit = Semaphore(4)
            val found = byDomain.map { (domain, tokens) ->
                async { limit.withPermit { fetchIcon(domain)?.let { icon -> tokens.map { it.id to icon } } } }
            }.awaitAll().filterNotNull().flatten().toMap()
            guarded { if (found.isNotEmpty()) repository.setIcons(found) }
            emit(UiEvent.Text(R.string.icons_fetched, listOf(found.size, pending.size)))
        } finally {
            _busy.value = false
        }
    }

    fun incrementCounter(id: String) = viewModelScope.launch { guarded { repository.incrementCounter(id) } }

    /** Ejecuta una operación de la bóveda mostrando un aviso si no se puede guardar. */
    private suspend fun guarded(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.e(TAG, "Operación fallida", e)
            emit(UiEvent.Text(if (repository.loadFailed.value) R.string.error_vault_unreadable else R.string.error_save_failed))
        }
    }

    // ------------------------------------------------------------------
    // Escanear / enlaces
    // ------------------------------------------------------------------

    /** Procesa el texto de un QR o de un enlace `otpauth://` y añade las cuentas. */
    suspend fun handleScanned(text: String): ScanOutcome {
        val trimmed = text.trim()
        return try {
            when {
                OtpAuthUri.isOtpAuth(trimmed) -> {
                    val token = OtpAuthUri.parse(trimmed)
                    val result = repository.add(listOf(token))
                    if (result.added > 0) ScanOutcome.Added(token.displayName) else ScanOutcome.Duplicate(token.displayName)
                }
                GoogleMigration.isMigration(trimmed) -> {
                    val batch = GoogleMigration.parse(trimmed)
                    ScanOutcome.Batch(repository.add(batch.tokens), batch.index, batch.size, batch.id, batch.skipped)
                }
                else -> ScanOutcome.NotOtp
            }
        } catch (_: IllegalArgumentException) {
            ScanOutcome.NotOtp
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo guardar", e)
            emit(UiEvent.Text(R.string.error_save_failed))
            ScanOutcome.NotOtp
        }
    }

    /** Enlace abierto desde otra app: se añade y se avisa del resultado. */
    fun handleExternalLink(text: String) = viewModelScope.launch { reportScan(handleScanned(text)) }

    fun reportScan(outcome: ScanOutcome) {
        when (outcome) {
            is ScanOutcome.Added -> emit(UiEvent.Text(R.string.account_added, listOf(outcome.name)))
            is ScanOutcome.Duplicate -> emit(UiEvent.Text(R.string.account_duplicate, listOf(outcome.name)))
            is ScanOutcome.Batch -> reportAdd(outcome.result, outcome.skipped)
            ScanOutcome.NotOtp -> emit(UiEvent.Text(R.string.scan_not_otp))
        }
    }

    private fun reportAdd(result: AddResult, skipped: Int = 0) {
        when {
            result.added == 0 && result.duplicates == 0 && skipped == 0 -> emit(UiEvent.Text(R.string.import_nothing))
            result.duplicates == 0 && skipped == 0 -> emit(UiEvent.Plural(R.plurals.import_added, result.added))
            else -> emit(UiEvent.Text(R.string.import_summary, listOf(result.added, result.duplicates + skipped)))
        }
    }

    /** Lee el QR de una imagen de la galería. */
    fun importFromImage(uri: Uri, onAdded: () -> Unit = {}) = viewModelScope.launch {
        _busy.value = true
        val text = withContext(Dispatchers.Default) { QrCodes.decodeImage(app, uri) }
        _busy.value = false
        if (text == null) {
            emit(UiEvent.Text(R.string.scan_image_no_qr))
            return@launch
        }
        val outcome = handleScanned(text)
        reportScan(outcome)
        if (outcome !is ScanOutcome.NotOtp) onAdded()
    }

    // ------------------------------------------------------------------
    // Importar / exportar
    // ------------------------------------------------------------------

    fun importFile(uri: Uri) = viewModelScope.launch {
        _busy.value = true
        try {
            val text = withContext(Dispatchers.IO) {
                app.contentResolver.openInputStream(uri)?.use { input ->
                    val bytes = input.readNBytesCompat(MAX_IMPORT_BYTES + 1)
                    if (bytes.size > MAX_IMPORT_BYTES) throw IllegalArgumentException("Fichero demasiado grande")
                    String(bytes, Charsets.UTF_8)
                }
            } ?: throw IllegalArgumentException("Sin contenido")
            when (val content = ImportParser.parse(text)) {
                is ImportContent.Tokens -> showImportPreview(content.tokens, content.skipped)
                is ImportContent.Encrypted, is ImportContent.ForeignEncrypted -> _pendingEncryptedImport.value = content
                is ImportContent.Unsupported -> emit(UiEvent.Text(R.string.import_unknown_format))
            }
        } catch (_: NewerVaultVersionException) {
            emit(UiEvent.Text(R.string.import_newer_version))
        } catch (e: Exception) {
            Log.w(TAG, "Importación fallida", e)
            emit(UiEvent.Text(R.string.import_unknown_format))
        } finally {
            _busy.value = false
        }
    }

    /** Nada se añade sin que el usuario lo vea antes: se abre la vista previa. */
    private fun showImportPreview(tokens: List<Token>, skipped: Int) {
        if (tokens.isEmpty()) {
            reportAdd(AddResult(0, 0), skipped)
            return
        }
        _importPreview.value = ImportPreview.build(repository.snapshot().tokens, tokens, skipped)
    }

    /** Importa las cuentas elegidas en la vista previa. */
    fun confirmImport(selected: List<Token>) = viewModelScope.launch {
        val preview = _importPreview.value ?: return@launch
        _importPreview.value = null
        if (selected.isEmpty()) return@launch
        guarded { reportAdd(repository.add(selected), preview.skipped) }
    }

    fun cancelImport() {
        _importPreview.value = null
    }

    fun cancelEncryptedImport() {
        _pendingEncryptedImport.value = null
    }

    /** Abre la copia cifrada pendiente. Llama a [onWrongPassword] si la contraseña no es correcta. */
    fun importEncrypted(password: String, onWrongPassword: () -> Unit) = viewModelScope.launch {
        val pending = _pendingEncryptedImport.value ?: return@launch
        _busy.value = true
        try {
            val content = withContext(Dispatchers.Default) {
                when (pending) {
                    is ImportContent.Encrypted -> {
                        val key = VaultCodec.unlock(pending.envelope, password)
                        ImportContent.Tokens(pending.envelope.decrypt(key).active, 0)
                    }
                    is ImportContent.ForeignEncrypted -> ImportParser.parseDecrypted(
                        when (pending.app) {
                            ImportContent.ForeignEncrypted.App.AEGIS -> ForeignBackups.decryptAegis(pending.json, password)
                            ImportContent.ForeignEncrypted.App.TWOFAS -> ForeignBackups.decryptTwoFas(pending.json, password)
                        }
                    )
                    else -> ImportContent.Tokens(emptyList(), 0)
                }
            }
            _pendingEncryptedImport.value = null
            showImportPreview(content.tokens, content.skipped)
        } catch (_: WrongPasswordException) {
            onWrongPassword()
        } catch (e: Exception) {
            Log.w(TAG, "Copia cifrada ilegible", e)
            _pendingEncryptedImport.value = null
            emit(UiEvent.Text(R.string.import_unknown_format))
        } finally {
            _busy.value = false
        }
    }

    fun exportEncrypted(uri: Uri, password: String) = viewModelScope.launch {
        _busy.value = true
        try {
            val content = VaultCodec.exportBackup(repository.snapshot(), password)
            writeTo(uri, content)
            appSettings.setBackupDone()
            emit(UiEvent.Plural(R.plurals.export_done, repository.snapshot().active.size))
        } catch (e: Exception) {
            Log.w(TAG, "Exportación fallida", e)
            emit(UiEvent.Text(R.string.export_failed))
        } finally {
            _busy.value = false
        }
    }

    fun exportPlain(uri: Uri) = viewModelScope.launch {
        _busy.value = true
        try {
            writeTo(uri, ImportParser.exportPlain(activeTokens.value))
            appSettings.setBackupDone()
            emit(UiEvent.Plural(R.plurals.export_done, activeTokens.value.size))
        } catch (e: Exception) {
            Log.w(TAG, "Exportación fallida", e)
            emit(UiEvent.Text(R.string.export_failed))
        } finally {
            _busy.value = false
        }
    }

    private suspend fun writeTo(uri: Uri, content: String) = withContext(Dispatchers.IO) {
        val out = app.contentResolver.openOutputStream(uri, "wt") ?: throw IllegalStateException("No se puede escribir")
        out.use { it.write(content.toByteArray(Charsets.UTF_8)) }
    }

    // ------------------------------------------------------------------
    // Sincronización
    // ------------------------------------------------------------------

    fun syncNow() = viewModelScope.launch {
        if (syncManager.isConfigured()) syncManager.sync()
    }

    /** Momento (reloj monotónico) de la última sincronización automática al volver a la app. */
    private var lastAutoSync = 0L

    /**
     * Al volver a la app se traen los cambios de otros dispositivos, pero no cada vez: volver del
     * selector de ficheros, de la cámara o de la huella también pasa por onStart.
     */
    fun syncOnReturn() {
        val now = SystemClock.elapsedRealtime()
        if (lastAutoSync != 0L && now - lastAutoSync < AUTO_SYNC_MIN_INTERVAL_MS) return
        lastAutoSync = now
        syncNow()
    }

    fun syncConfig() = syncManager.config()

    // --- Inicio de sesión en el navegador (Login Flow v2) ---

    private val _loginFlow = MutableStateFlow<LoginFlowState>(LoginFlowState.Idle)
    val loginFlow: StateFlow<LoginFlowState> = _loginFlow.asStateFlow()
    private var loginJob: Job? = null

    /**
     * Abre el navegador con [openBrowser] y espera a que el usuario autorice la app; el resultado
     * llega en [loginFlow]. Vive en el ViewModel, así que continúa aunque la app se bloquee al
     * pasar al navegador.
     */
    fun startLogin(serverUrl: String, openBrowser: (String) -> Unit) {
        val server = SecureSettings.normalizeServerUrl(serverUrl)
        if (server == null) {
            _loginFlow.value = LoginFlowState.Error(if (serverUrl.isBlank()) R.string.error_required_fields else R.string.sync_error_https)
            return
        }
        runLogin(server, openBrowser) { result ->
            // Si el usuario eligió una carpeta WebDAV concreta se respeta; si no, vale la dirección
            // que da el propio servidor.
            val chosen = if (server.contains("/remote.php/dav/files/")) server else result.server
            _loginFlow.value = LoginFlowState.Done(chosen, result.loginName, result.appPassword)
        }
    }

    /** La contraseña de aplicación ya no vale: se obtiene otra sin desconectar ni tocar la contraseña maestra. */
    fun renewLogin(openBrowser: (String) -> Unit) {
        val server = syncManager.config()?.credentials?.serverUrl ?: return
        runLogin(server, openBrowser) { result ->
            try {
                syncManager.renewLogin(result.loginName, result.appPassword)
                _loginFlow.value = LoginFlowState.Idle
                syncManager.sync()
            } catch (e: SyncException) {
                _loginFlow.value = LoginFlowState.Error(syncErrorRes(e.error))
                WebDavClient.revokeAppPassword(result.server, result.loginName, result.appPassword)
            }
        }
    }

    private fun runLogin(server: String, openBrowser: (String) -> Unit, onResult: suspend (LoginFlow.Result) -> Unit) {
        loginJob?.cancel()
        _loginFlow.value = LoginFlowState.Starting
        loginJob = viewModelScope.launch {
            try {
                val flow = LoginFlow()
                val session = flow.start(server)
                _loginFlow.value = LoginFlowState.Waiting(session.loginUrl)
                openBrowser(session.loginUrl)
                onResult(flow.poll(session))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Inicio de sesión en el navegador fallido", e)
                _loginFlow.value = LoginFlowState.Error(
                    when (e) {
                        is LoginFlow.NotSupportedException -> R.string.login_flow_not_supported
                        is LoginFlow.ExpiredException -> R.string.login_flow_expired
                        is LoginFlow.InsecureException -> R.string.login_flow_insecure
                        else -> syncErrorRes(syncManager.map(e))
                    }
                )
            }
        }
    }

    /** Cancela el inicio de sesión; si ya se había recibido una contraseña sin usar, la revoca. */
    fun cancelLogin() {
        loginJob?.cancel()
        loginJob = null
        val done = _loginFlow.value as? LoginFlowState.Done
        _loginFlow.value = LoginFlowState.Idle
        if (done != null) viewModelScope.launch { WebDavClient.revokeAppPassword(done.server, done.username, done.appPassword) }
    }

    /** Conecta con la cuenta autorizada en el navegador. */
    fun connectWithLogin(masterPassword: String, onResult: (SyncError?) -> Unit) {
        val login = _loginFlow.value as? LoginFlowState.Done ?: return onResult(SyncError.AUTH)
        connect(login.server, login.username, login.appPassword, masterPassword, ownPassword = true, onResult)
    }

    fun connect(
        server: String,
        user: String,
        appPassword: String,
        masterPassword: String,
        ownPassword: Boolean = false,
        onResult: (SyncError?) -> Unit
    ) =
        viewModelScope.launch {
            _busy.value = true
            try {
                syncManager.connect(server, user, appPassword, masterPassword, ownPassword)
                // La contraseña ya está guardada: el inicio de sesión ha terminado.
                _loginFlow.value = LoginFlowState.Idle
                SyncWorker.schedulePeriodic(app)
                val state = syncManager.state.value
                onResult((state as? SyncState.Failed)?.error)
            } catch (e: SyncException) {
                onResult(e.error)
            } finally {
                _busy.value = false
            }
        }

    /** La contraseña maestra cambió en otro dispositivo: se vuelve a conectar con la nueva. */
    fun reenterMasterPassword(masterPassword: String, onResult: (SyncError?) -> Unit) {
        val creds = syncManager.config()?.credentials ?: return onResult(SyncError.UNKNOWN)
        connect(creds.serverUrl, creds.username, creds.appPassword, masterPassword, creds.ownPassword) { error ->
            // Con la clave ya guardada, la contraseña era correcta: si después falla la
            // sincronización, se avisa en el inicio como cualquier otra vez.
            onResult(error.takeIf { syncManager.config()?.key == null })
        }
    }

    fun changeMasterPassword(currentPassword: String, newPassword: String, onResult: (SyncError?) -> Unit) = viewModelScope.launch {
        _busy.value = true
        try {
            syncManager.changePassword(currentPassword, newPassword)
            onResult(null)
        } catch (e: SyncException) {
            onResult(e.error)
        } finally {
            _busy.value = false
        }
    }

    fun disconnect() = viewModelScope.launch {
        cancelLogin()
        val credentials = syncManager.disconnect()
        SyncWorker.cancelAll(app)
        emit(UiEvent.Text(R.string.sync_disconnected))
        // Una contraseña creada a mano puede usarse en más sitios: esa no se toca.
        if (credentials?.ownPassword == true) {
            WebDavClient.revokeAppPassword(credentials.serverUrl, credentials.username, credentials.appPassword)
        }
    }

    // ------------------------------------------------------------------
    // Contraseña de la app
    // ------------------------------------------------------------------

    /** Desbloquea la bóveda con la contraseña de la app. */
    fun unlockWithPassword(password: String, onResult: (Boolean) -> Unit) = viewModelScope.launch {
        _busy.value = true
        try {
            val ok = vaultLock.unlock(password)
            if (ok) afterUnlock()
            onResult(ok)
        } finally {
            _busy.value = false
        }
    }

    /** Termina el desbloqueo con huella (el cifrador ya viene autorizado por BiometricPrompt). */
    fun unlockWithCipher(cipher: javax.crypto.Cipher, onResult: (Boolean) -> Unit) = viewModelScope.launch {
        val ok = vaultLock.finishBiometricUnlock(cipher)
        if (ok) afterUnlock()
        onResult(ok)
    }

    private suspend fun afterUnlock() {
        if (repository.locked.value) {
            repository.unlock()
            // Lo que se cambió en otros dispositivos mientras estaba bloqueada.
            syncNow()
        }
    }

    /** Comprueba la contraseña de la app (para confirmar una acción delicada). */
    fun verifyAppPassword(password: String, onResult: (Boolean) -> Unit) = viewModelScope.launch {
        _busy.value = true
        try {
            onResult(vaultLock.verify(password))
        } finally {
            _busy.value = false
        }
    }

    /** Cierra la bóveda (borra la clave de la memoria). */
    fun lockVault() = viewModelScope.launch { repository.lock() }

    fun enableAppPassword(password: String, onDone: () -> Unit) = viewModelScope.launch {
        _busy.value = true
        try {
            val syncKey = secure.get()?.key
            repository.enablePassword(password)
            secure.restoreKey(syncKey)
            appSettings.setAppLock(false)
            emit(UiEvent.Text(R.string.app_password_enabled))
            onDone()
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo activar la contraseña", e)
            emit(UiEvent.Text(R.string.error_save_failed))
        } finally {
            _busy.value = false
        }
    }

    /** Quita la contraseña de la app; [deviceLock] activa a la vez el bloqueo con huella/PIN del dispositivo. */
    fun disableAppPassword(deviceLock: Boolean) = viewModelScope.launch {
        _busy.value = true
        try {
            val syncKey = secure.get()?.key
            // Una vez empezado se termina, aunque se cierre la pantalla.
            withContext(NonCancellable) {
                secure.unsealKey(syncKey)
                try {
                    repository.disablePassword()
                } catch (e: Exception) {
                    // La contraseña sigue activada: la clave vuelve a protegerse con ella.
                    runCatching { secure.restoreKey(syncKey) }
                    throw e
                }
            }
            appSettings.setAppLock(deviceLock)
            emit(UiEvent.Text(R.string.app_password_disabled))
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo desactivar la contraseña", e)
            emit(UiEvent.Text(R.string.error_save_failed))
        } finally {
            _busy.value = false
        }
    }

    fun changeAppPassword(current: String, new: String, onResult: (Boolean) -> Unit) = viewModelScope.launch {
        _busy.value = true
        try {
            val ok = vaultLock.changePassword(current, new)
            if (ok) emit(UiEvent.Text(R.string.app_password_changed))
            onResult(ok)
        } finally {
            _busy.value = false
        }
    }

    fun enableBiometric(cipher: javax.crypto.Cipher) = viewModelScope.launch {
        try {
            vaultLock.finishBiometricEnable(cipher)
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo activar la huella", e)
            emit(UiEvent.Text(R.string.error_save_failed))
        }
    }

    fun disableBiometric() = viewModelScope.launch { vaultLock.disableBiometric() }

    // ------------------------------------------------------------------
    // Ajustes
    // ------------------------------------------------------------------

    fun setThemeMode(mode: ThemeMode) = appSettings.setThemeMode(mode)
    fun setAmoled(enabled: Boolean) = appSettings.setAmoled(enabled)
    fun setDynamicColor(enabled: Boolean) = appSettings.setDynamicColor(enabled)
    fun setSortOrder(order: SortOrder) = appSettings.setSortOrder(order)
    fun setAppLock(enabled: Boolean) = appSettings.setAppLock(enabled)
    fun setLockTimeout(timeout: LockTimeout) = appSettings.setLockTimeout(timeout)
    fun setBlockScreenshots(enabled: Boolean) = appSettings.setBlockScreenshots(enabled)
    fun setHideCodes(enabled: Boolean) = appSettings.setHideCodes(enabled)
    fun setShowNextCode(enabled: Boolean) = appSettings.setShowNextCode(enabled)
    fun setCompactMode(enabled: Boolean) = appSettings.setCompactMode(enabled)
    fun setShowAccountName(enabled: Boolean) = appSettings.setShowAccountName(enabled)
    fun setClipboardClearSeconds(seconds: Int) = appSettings.setClipboardClearSeconds(seconds)
    fun dismissHint(key: String) = appSettings.dismissHint(key)
    fun setTimeCorrection(enabled: Boolean) = appSettings.setTimeCorrection(enabled)
    fun snoozeBackupReminder() = appSettings.snoozeBackupReminder()
    fun finishOnboarding() = appSettings.setOnboardingDone()

    companion object {
        private const val TAG = "MainViewModel"
        /** Ninguna exportación razonable pasa de esto; evita cargar ficheros enormes en memoria. */
        private const val MAX_IMPORT_BYTES = 5 * 1024 * 1024
        private const val AUTO_SYNC_MIN_INTERVAL_MS = 30_000L
    }
}

/** `readNBytes` solo existe en Android 13+. */
private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var total = 0
    while (total < max) {
        val n = read(buffer, 0, minOf(buffer.size, max - total))
        if (n < 0) break
        out.write(buffer, 0, n)
        total += n
    }
    return out.toByteArray()
}

class MainViewModelFactory(private val application: Application) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T = MainViewModel(application) as T
}
