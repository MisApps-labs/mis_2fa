// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.ferlagod.mis2fa.data.local.LockMode
import com.ferlagod.mis2fa.data.local.LockTimeout
import android.os.Looper
import android.os.Handler
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.ferlagod.mis2fa.data.local.ThemeMode
import com.ferlagod.mis2fa.data.backup.ImportContent
import com.ferlagod.mis2fa.data.sync.SyncError
import com.ferlagod.mis2fa.model.Token
import com.ferlagod.mis2fa.otp.GoogleMigration
import com.ferlagod.mis2fa.otp.OtpAuthUri
import com.ferlagod.mis2fa.ui.components.syncErrorRes
import com.ferlagod.mis2fa.ui.screen.AppLockScreen
import com.ferlagod.mis2fa.ui.screen.ConfirmDialog
import com.ferlagod.mis2fa.ui.screen.EditTokenScreen
import com.ferlagod.mis2fa.ui.screen.HomeActions
import com.ferlagod.mis2fa.ui.screen.HomeScreen
import com.ferlagod.mis2fa.ui.screen.ImportPreviewDialog
import com.ferlagod.mis2fa.ui.screen.OnboardingScreen
import com.ferlagod.mis2fa.ui.screen.PasswordDialog
import com.ferlagod.mis2fa.ui.screen.ScanScreen
import com.ferlagod.mis2fa.ui.screen.SettingsActions
import com.ferlagod.mis2fa.ui.screen.SettingsScreen
import com.ferlagod.mis2fa.ui.screen.TokenQrDialog
import com.ferlagod.mis2fa.ui.screen.TrashScreen
import com.ferlagod.mis2fa.ui.theme.Mis2FATheme
import com.ferlagod.mis2fa.ui.viewmodel.MainViewModel
import com.ferlagod.mis2fa.ui.viewmodel.MainViewModelFactory
import com.ferlagod.mis2fa.ui.viewmodel.ScanOutcome
import com.ferlagod.mis2fa.ui.viewmodel.UiEvent
import com.ferlagod.mis2fa.util.AppLanguage
import com.ferlagod.mis2fa.util.AppLock
import com.ferlagod.mis2fa.util.LanguageManager
import com.ferlagod.mis2fa.util.ScreenSecurity
import com.ferlagod.mis2fa.util.SecureClipboard
import kotlinx.coroutines.launch

object Routes {
    const val HOME = "home"
    const val SCAN = "scan"
    const val SETTINGS = "settings"
    const val TRASH = "trash"
    const val TUTORIAL = "tutorial"
    const val EDIT = "edit?id={id}"

    fun edit(id: String? = null) = "edit?id=${id.orEmpty()}"
}

/** Algo pedido desde fuera (acceso directo, enlace) que se hace al desbloquear. */
sealed interface PendingAction {
    data object Scan : PendingAction
    data class Link(val uri: String) : PendingAction
}

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels { MainViewModelFactory(application) }

    /** La app está tapada por la pantalla de bloqueo. */
    private var appLocked by mutableStateOf(false)
    private var pendingAction by mutableStateOf<PendingAction?>(null)
    private var authInProgress = false
    private var backgroundSince = 0L
    /** La actividad está visible (entre onStart y onStop). */
    private var started = false
    /** Se salió de la app con el diálogo de autenticación del sistema abierto; 0 = no. */
    private var leftDuringAuthAt = 0L
    /** Quienes esperan el resultado de la autenticación en curso. */
    private val pendingAuthCallbacks = mutableListOf<(Boolean) -> Unit>()
    /** Confirmación con la contraseña de la app pendiente (cuando no se usa la huella). */
    private var passwordConfirm by mutableStateOf<((Boolean) -> Unit)?>(null)
    /** Diálogos de la contraseña de la app abiertos desde Ajustes. */
    private var appPasswordDialog by mutableStateOf<AppPasswordDialog?>(null)

    /** Cierra la bóveda pasado el tiempo de bloqueo aunque la app siga en segundo plano. */
    private val backgroundLock = Handler(Looper.getMainLooper())
    private val lockNow = Runnable { lockApp() }

    private val confirmCredential = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        onAuthResult(result.resultCode == Activity.RESULT_OK)
    }

    override fun attachBaseContext(newBase: Context) {
        // Android 8-12: aplica el idioma elegido en Ajustes (en 13+ lo hace el sistema).
        super.attachBaseContext(LanguageManager.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        applyScreenPrivacy()
        // Ningún campo de la app debe acabar en un gestor de contraseñas (claves secretas,
        // contraseña maestra, contraseñas de copias): se excluye todo del autocompletado.
        window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        // Ignora toques cuando otra app dibuja encima (tapjacking). Android 12+ ya lo hace por
        // defecto con las capas no fiables; esto protege también Android 8-11.
        window.decorView.filterTouchesWhenObscured = true

        appLocked = (savedInstanceState?.getBoolean(STATE_LOCKED) ?: lockEnabled()) || viewModel.vaultLocked.value
        if (savedInstanceState == null) handleIntent(intent)

        setContent {
            val settings by viewModel.settings.collectAsStateWithLifecycle()
            val passwordEnabled by viewModel.appPasswordEnabled.collectAsStateWithLifecycle()
            val biometricEnabled by viewModel.biometricEnabled.collectAsStateWithLifecycle()
            val vaultLocked by viewModel.vaultLocked.collectAsStateWithLifecycle()
            val busy by viewModel.busy.collectAsStateWithLifecycle()
            val darkTheme = when (settings.themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            val forcedSecure by ScreenSecurity.forced
            LaunchedEffect(settings.blockScreenshots, settings.appLock, passwordEnabled, forcedSecure) { applyScreenPrivacy() }
            // La bóveda cerrada siempre se tapa (p. ej. si se cerró en segundo plano).
            LaunchedEffect(vaultLocked) { if (vaultLocked) appLocked = true }

            Mis2FATheme(darkTheme = darkTheme, amoled = settings.amoled, dynamicColor = settings.dynamicColor) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val focusManager = LocalFocusManager.current
                    // Al bloquear, ningún campo de debajo debe seguir recibiendo lo que se teclee.
                    LaunchedEffect(appLocked) { if (appLocked) focusManager.clearFocus(force = true) }
                    Box(modifier = Modifier.fillMaxSize()) {
                        // El contenido sigue compuesto (no se pierde un formulario a medias), pero
                        // mientras está bloqueado no existe para TalkBack ni otros servicios de
                        // accesibilidad, que podrían leer los códigos que hay debajo del bloqueo.
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .then(if (appLocked) Modifier.clearAndSetSemantics { } else Modifier)
                        ) {
                            if (!settings.onboardingDone) {
                                // Primer arranque: tutorial y después el inicio vacío. Lo que llegue
                                // mientras (un enlace otpauth://) espera en pendingAction.
                                OnboardingScreen(onFinish = viewModel::finishOnboarding)
                            } else AppNavigation(
                                viewModel = viewModel,
                                appLocked = appLocked,
                                pendingAction = pendingAction,
                                onPendingActionConsumed = { pendingAction = null },
                                currentLanguage = LanguageManager.current(this@MainActivity),
                                onLanguageSelected = { LanguageManager.set(this@MainActivity, it) },
                                isAppLockAvailable = AppLock.isAvailable(this@MainActivity),
                                isBiometricAvailable = AppLock.isStrongBiometricAvailable(this@MainActivity),
                                requireAuth = { onGranted -> requestUnlock { ok -> if (ok) onGranted() } },
                                onAppLockChange = { enabled ->
                                    // Activarlo (y desactivarlo) exige autenticarse.
                                    requestUnlock { ok -> if (ok) viewModel.setAppLock(enabled) }
                                },
                                onLockModeChange = ::changeLockMode,
                                onBiometricChange = ::changeBiometric,
                                onChangeAppPassword = { requestUnlock { ok -> if (ok) appPasswordDialog = AppPasswordDialog.CHANGE } }
                            )
                        }
                        AnimatedVisibility(visible = appLocked, enter = fadeIn(), exit = fadeOut()) {
                            AppLockScreen(
                                onUnlock = { requestUnlock() },
                                passwordMode = passwordEnabled,
                                showBiometric = passwordEnabled && biometricEnabled && AppLock.isStrongBiometricAvailable(this@MainActivity),
                                busy = busy,
                                onPassword = { password, onResult ->
                                    viewModel.unlockWithPassword(password) { ok ->
                                        if (ok) appLocked = false
                                        onResult(ok)
                                    }
                                }
                            )
                        }
                        if (!appLocked) AppPasswordDialogs(busy)
                    }
                }
            }
        }
    }

    /** Diálogos de la contraseña de la app (crear, cambiar, confirmar). */
    @Composable
    private fun AppPasswordDialogs(busy: Boolean) {
        val resources = LocalResources.current
        var error by remember { mutableStateOf<String?>(null) }
        passwordConfirm?.let { callback ->
            PasswordDialog(
                title = stringResource(R.string.app_password_confirm_title),
                message = stringResource(R.string.app_password_confirm_message),
                confirmLabel = stringResource(R.string.unlock),
                busy = busy,
                error = error,
                onDismiss = {
                    error = null
                    passwordConfirm = null
                    callback(false)
                },
                onConfirm = { password ->
                    viewModel.verifyAppPassword(password) { ok ->
                        // La app se bloqueó mientras se comprobaba: esta confirmación ya no vale.
                        if (passwordConfirm !== callback) return@verifyAppPassword
                        if (ok) {
                            error = null
                            passwordConfirm = null
                            callback(true)
                        } else {
                            error = resources.getString(R.string.error_wrong_password)
                        }
                    }
                }
            )
        }
        when (val dialog = appPasswordDialog) {
            null -> Unit
            is AppPasswordDialog.Create -> PasswordDialog(
                title = stringResource(R.string.app_password_set_title),
                message = stringResource(R.string.app_password_set_message),
                confirmLabel = stringResource(R.string.activate),
                confirm = true,
                busy = busy,
                warning = stringResource(R.string.app_password_warning),
                onDismiss = { appPasswordDialog = null },
                onConfirm = { password ->
                    viewModel.enableAppPassword(password) {
                        appPasswordDialog = null
                        // Se ofrece la huella justo después, si el móvil la tiene.
                        if (dialog.offerBiometric && AppLock.isStrongBiometricAvailable(this)) changeBiometric(true)
                    }
                }
            )
            AppPasswordDialog.CHANGE -> PasswordDialog(
                title = stringResource(R.string.app_password_change),
                message = null,
                confirmLabel = stringResource(R.string.change),
                confirm = true,
                busy = busy,
                error = error,
                onDismiss = {
                    error = null
                    appPasswordDialog = null
                },
                onConfirm = {},
                onConfirmWithCurrent = { current, new ->
                    viewModel.changeAppPassword(current, new) { ok ->
                        if (ok) {
                            error = null
                            appPasswordDialog = null
                        } else {
                            error = resources.getString(R.string.error_wrong_password)
                        }
                    }
                }
            )
        }
    }

    private fun passwordMode() = viewModel.vaultLock.isEnabled

    private fun lockEnabled() = passwordMode() || (viewModel.settings.value.appLock && AppLock.isAvailable(this))

    /** Cambia el modo de bloqueo; siempre hay que autenticarse con el modo actual. */
    private fun changeLockMode(target: LockMode) {
        requestUnlock { ok ->
            if (!ok) return@requestUnlock
            when {
                target == LockMode.PASSWORD -> appPasswordDialog = AppPasswordDialog.Create(offerBiometric = true)
                passwordMode() -> viewModel.disableAppPassword(deviceLock = target == LockMode.DEVICE)
                else -> viewModel.setAppLock(target == LockMode.DEVICE)
            }
        }
    }

    /** Activa o desactiva el desbloqueo con huella de la contraseña de la app. */
    private fun changeBiometric(enabled: Boolean) {
        if (!enabled) {
            viewModel.disableBiometric()
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val cipher = runCatching { viewModel.vaultLock.biometricEnableCipher() }.getOrNull() ?: return
        AppLock.authenticateWithCipher(
            activity = this,
            title = getString(R.string.biometric_unlock),
            subtitle = getString(R.string.biometric_unlock_desc),
            negativeLabel = getString(R.string.cancel),
            cipher = cipher
        ) { authorized -> if (authorized != null) viewModel.enableBiometric(authorized) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        started = true
        backgroundLock.removeCallbacks(lockNow)
        val timeout = viewModel.settings.value.lockTimeout.millis
        if (lockEnabled() && backgroundSince > 0 && SystemClock.elapsedRealtime() - backgroundSince >= timeout) {
            lockApp()
        }
        backgroundSince = 0
        if (viewModel.vaultLocked.value) appLocked = true
        if (appLocked && lockEnabled()) requestUnlock() else appLocked = false
        // Trae los cambios de otros dispositivos al volver a la app (como mucho cada 30 s).
        viewModel.syncOnReturn()
    }

    override fun onStop() {
        super.onStop()
        started = false
        // El diálogo del sistema puede tapar la app (y pararla en Android 8-10): eso no es salir.
        // El de la contraseña de la app es nuestro: si la app se para con él abierto, es que el
        // usuario se ha ido y hay que bloquear como siempre.
        if (authInProgress && passwordConfirm == null) leftDuringAuthAt = SystemClock.elapsedRealtime()
        else enterBackground()
    }

    /** La app deja de verse: se bloquea ya o cuando pase el tiempo elegido. */
    private fun enterBackground() {
        backgroundSince = SystemClock.elapsedRealtime()
        val timeout = viewModel.settings.value.lockTimeout.millis
        if (lockEnabled() && timeout == 0L) {
            // Bloqueo inmediato: se tapa ya, para que no se vea nada al volver.
            lockApp()
        } else if (passwordMode()) {
            // Con la contraseña de la app, la clave de la bóveda no se queda en memoria más
            // de lo necesario aunque la app no vuelva al primer plano.
            backgroundLock.removeCallbacks(lockNow)
            backgroundLock.postDelayed(lockNow, timeout)
        }
    }

    /** Tapa la app, cierra la bóveda y anula cualquier confirmación con contraseña a medias. */
    private fun lockApp() {
        appLocked = true
        viewModel.lockVault()
        if (passwordConfirm != null) {
            passwordConfirm = null
            onAuthResult(false)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_LOCKED, appLocked)
    }

    /**
     * Pide autenticación.
     * - Contraseña de la app: huella ligada a la clave de la bóveda si está activada; si no (o si
     *   se cancela), la contraseña (en la pantalla de bloqueo o en un diálogo).
     * - Huella/PIN del dispositivo: el diálogo del sistema. Si el dispositivo no tiene bloqueo de
     *   pantalla, se concede directamente (no hay con qué comprobarlo).
     *
     * Si ya hay una autenticación en curso, [callback] espera a su resultado.
     */
    private fun requestUnlock(callback: ((Boolean) -> Unit)? = null) {
        callback?.let(pendingAuthCallbacks::add)
        if (authInProgress) return
        authInProgress = true
        if (passwordMode()) {
            requestPasswordModeUnlock()
            return
        }
        val intent = AppLock.authenticate(
            activity = this,
            title = getString(R.string.app_lock_prompt_title),
            subtitle = getString(R.string.app_lock_prompt_subtitle),
            onResult = ::onAuthResult
        )
        if (intent != null) confirmCredential.launch(intent)
    }

    private fun requestPasswordModeUnlock() {
        val cipher = if (viewModel.vaultLock.biometric.value && AppLock.isStrongBiometricAvailable(this)) {
            viewModel.vaultLock.biometricUnlockCipher()
        } else null
        if (cipher == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            fallBackToPassword()
            return
        }
        AppLock.authenticateWithCipher(
            activity = this,
            title = getString(R.string.app_lock_prompt_title),
            subtitle = getString(R.string.app_lock_prompt_subtitle),
            negativeLabel = getString(R.string.use_password),
            cipher = cipher
        ) { authorized ->
            if (authorized == null) fallBackToPassword()
            else viewModel.unlockWithCipher(authorized) { ok -> if (ok) onAuthResult(true) else fallBackToPassword() }
        }
    }

    /** Sin huella: con la app bloqueada, la pantalla de bloqueo ya tiene el campo; si no, un diálogo. */
    private fun fallBackToPassword() {
        if (appLocked) {
            // El resultado llegará al escribir la contraseña en la pantalla de bloqueo.
            authInProgress = false
            pendingAuthCallbacks.clear()
            return
        }
        passwordConfirm = { ok -> onAuthResult(ok) }
    }

    private fun onAuthResult(success: Boolean) {
        authInProgress = false
        val leftAt = leftDuringAuthAt
        leftDuringAuthAt = 0
        if (success) {
            appLocked = false
        } else if (leftAt > 0) {
            // Se salió de la app sin autenticarse: cuenta como haberla dejado en segundo plano.
            val timeout = maxOf(viewModel.settings.value.lockTimeout.millis, LockTimeout.ONE_MINUTE.millis)
            if (!started) enterBackground()
            else if (lockEnabled() && SystemClock.elapsedRealtime() - leftAt >= timeout) lockApp()
        }
        val callbacks = pendingAuthCallbacks.toList()
        pendingAuthCallbacks.clear()
        callbacks.forEach { it(success) }
    }

    override fun onResume() {
        super.onResume()
        applyScreenPrivacy()
    }

    override fun onPause() {
        // Android 8-12 no permite ocultar solo la miniatura de "Recientes": con el bloqueo activado
        // se marca la ventana como segura al salir, que es cuando el sistema hace la captura.
        if (lockEnabled() && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) setSecureFlag(true)
        super.onPause()
    }

    /**
     * "Bloquear capturas" impide capturas y grabaciones. Además, la miniatura de "Recientes" se
     * oculta también si el bloqueo está activado: si no, los códigos se verían en el selector de
     * apps aunque la app esté bloqueada.
     */
    private fun applyScreenPrivacy() {
        val block = viewModel.settings.value.blockScreenshots || ScreenSecurity.forced.intValue > 0
        setSecureFlag(block)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setRecentsScreenshotEnabled(!block && !lockEnabled())
    }

    private fun setSecureFlag(enabled: Boolean) {
        if (enabled) window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            ACTION_SCAN -> pendingAction = PendingAction.Scan
            Intent.ACTION_VIEW -> intent.data?.toString()?.let { pendingAction = PendingAction.Link(it) }
        }
        intent.action = null
        intent.data = null
    }

    companion object {
        const val ACTION_SCAN = "com.ferlagod.mis2fa.action.SCAN"
        private const val STATE_LOCKED = "app_locked"
    }
}

/** Diálogo de la contraseña de la app abierto desde Ajustes. */
private sealed interface AppPasswordDialog {
    data class Create(val offerBiometric: Boolean) : AppPasswordDialog
    data object CHANGE : AppPasswordDialog
}

@Composable
private fun AppNavigation(
    viewModel: MainViewModel,
    appLocked: Boolean,
    pendingAction: PendingAction?,
    onPendingActionConsumed: () -> Unit,
    currentLanguage: AppLanguage,
    onLanguageSelected: (AppLanguage) -> Unit,
    isAppLockAvailable: Boolean,
    isBiometricAvailable: Boolean,
    requireAuth: (onGranted: () -> Unit) -> Unit,
    onAppLockChange: (Boolean) -> Unit,
    onLockModeChange: (LockMode) -> Unit,
    onBiometricChange: (Boolean) -> Unit,
    onChangeAppPassword: () -> Unit
) {
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()

    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val tokens by viewModel.visibleTokens.collectAsStateWithLifecycle()
    val activeTokens by viewModel.activeTokens.collectAsStateWithLifecycle()
    val trashed by viewModel.trashedTokens.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val syncState by viewModel.syncState.collectAsStateWithLifecycle()
    val loginFlow by viewModel.loginFlow.collectAsStateWithLifecycle()
    val uriHandler = LocalUriHandler.current
    val loadFailed by viewModel.loadFailed.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val pendingImport by viewModel.pendingEncryptedImport.collectAsStateWithLifecycle()
    val appPasswordEnabled by viewModel.appPasswordEnabled.collectAsStateWithLifecycle()
    val syncRollback by viewModel.syncRollback.collectAsStateWithLifecycle()
    val importPreview by viewModel.importPreview.collectAsStateWithLifecycle()
    val allTags by viewModel.allTags.collectAsStateWithLifecycle()
    val tagFilter by viewModel.tagFilter.collectAsStateWithLifecycle()
    val biometricEnabled by viewModel.biometricEnabled.collectAsStateWithLifecycle()

    // Diálogos
    var qrToken by remember { mutableStateOf<Token?>(null) }
    var showReenterPassword by rememberSaveable { mutableStateOf(false) }
    var showChangePassword by rememberSaveable { mutableStateOf(false) }
    var pendingExportUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var passwordError by remember { mutableStateOf<String?>(null) }
    // El enlace lleva la clave secreta: no se guarda en el estado de la actividad.
    var linkToConfirm by remember { mutableStateOf<String?>(null) }

    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) viewModel.importFromImage(uri) {
            if (navController.currentDestination?.route == Routes.SCAN) navController.popBackStack()
        }
    }
    val importFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importFile(uri)
    }
    fun launchPickImage() = pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    fun launchImport() = importFile.launch(arrayOf("application/json", "text/plain", "application/octet-stream", "*/*"))

    // Avisos del ViewModel. Cada uno sustituye al anterior en lugar de esperar a que termine.
    LaunchedEffect(Unit) {
        viewModel.events.collect { event ->
            snackbarHostState.currentSnackbarData?.dismiss()
            scope.launch {
                when (event) {
                    is UiEvent.Text -> snackbarHostState.showSnackbar(
                        resources.getString(event.res, *event.args.toTypedArray()),
                        withDismissAction = true
                    )
                    is UiEvent.Plural -> snackbarHostState.showSnackbar(
                        resources.getQuantityString(event.res, event.count, event.count),
                        withDismissAction = true
                    )
                    is UiEvent.Trashed -> {
                        val result = snackbarHostState.showSnackbar(
                            message = resources.getQuantityString(R.plurals.moved_to_trash, event.ids.size, event.ids.size),
                            actionLabel = resources.getString(R.string.undo),
                            withDismissAction = true,
                            duration = SnackbarDuration.Long
                        )
                        if (result == SnackbarResult.ActionPerformed) viewModel.restore(event.ids)
                    }
                }
            }
        }
    }

    // Accesos directos y enlaces otpauth://, cuando la app está desbloqueada.
    LaunchedEffect(pendingAction, appLocked) {
        val action = pendingAction ?: return@LaunchedEffect
        if (appLocked) return@LaunchedEffect
        onPendingActionConsumed()
        when (action) {
            PendingAction.Scan -> navController.navigate(Routes.SCAN) { launchSingleTop = true }
            // Un enlace de otra app o web se confirma antes de añadirlo: podría no ser tuyo.
            is PendingAction.Link -> linkToConfirm = action.uri
        }
    }

    fun copy(token: Token, code: String) {
        // Etiqueta vacía: los gestores de portapapeles no deben saber de qué servicio es el código.
        SecureClipboard.copy(context, "", code, settings.clipboardClearSeconds)
        if (!SecureClipboard.systemShowsCopyConfirmation) {
            snackbarHostState.currentSnackbarData?.dismiss()
            scope.launch { snackbarHostState.showSnackbar(resources.getString(R.string.code_copied)) }
        }
    }

    fun NavHostController.backToHome(outcome: ScanOutcome) {
        viewModel.reportScan(outcome)
        popBackStack(Routes.HOME, inclusive = false)
    }

    NavHost(navController = navController, startDestination = Routes.HOME) {
        composable(Routes.HOME) {
            HomeScreen(
                tokens = tokens,
                totalCount = activeTokens.size,
                searchQuery = searchQuery,
                settings = settings,
                syncState = syncState,
                // Con la contraseña de la app no se recomienda además el bloqueo del dispositivo.
                isAppLockAvailable = isAppLockAvailable && !appPasswordEnabled,
                loadFailed = loadFailed,
                locked = appLocked,
                snackbarHostState = snackbarHostState,
                actions = HomeActions(
                    onSearchQueryChange = viewModel::setSearchQuery,
                    onCopy = ::copy,
                    onIncrementCounter = viewModel::incrementCounter,
                    onTogglePin = viewModel::togglePin,
                    onEdit = { id -> navController.navigate(Routes.edit(id)) },
                    onShowQr = { token -> requireAuth { qrToken = token } },
                    onTrash = { id -> viewModel.trash(listOf(id)) },
                    onScan = { navController.navigate(Routes.SCAN) },
                    onPickImage = ::launchPickImage,
                    onAddManually = { navController.navigate(Routes.edit()) },
                    onImport = ::launchImport,
                    onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                    onSync = viewModel::syncNow,
                    onEnableAppLock = { onAppLockChange(true) },
                    onReenterPassword = { passwordError = null; showReenterPassword = true },
                    onDismissHint = viewModel::dismissHint,
                    onFixClock = { viewModel.setTimeCorrection(true) },
                    onDismissRollback = viewModel::dismissRollbackWarning,
                    onSnoozeBackup = viewModel::snoozeBackupReminder,
                    onTagSelected = viewModel::setTagFilter,
                    onMove = viewModel::moveToken
                ),
                tags = allTags,
                selectedTag = tagFilter,
                rollbackDetected = syncRollback,
                lastSync = remember(syncState) { viewModel.syncConfig()?.lastSync ?: 0L }
            )
        }

        composable(Routes.SCAN) {
            ScanScreen(
                onBack = { navController.popBackStack() },
                onScanned = viewModel::handleScanned,
                onFinished = { outcome -> navController.backToHome(outcome) },
                onPickImage = ::launchPickImage,
                onManual = {
                    navController.navigate(Routes.edit()) { popUpTo(Routes.HOME) }
                }
            )
        }

        composable(
            route = Routes.EDIT,
            arguments = listOf(navArgument("id") { type = NavType.StringType; defaultValue = "" })
        ) { entry ->
            val id = entry.arguments?.getString("id")?.takeIf { it.isNotBlank() }
            val existing = remember(id) { id?.let(viewModel::findToken) }
            EditTokenScreen(
                existing = existing,
                onBack = { navController.popBackStack() },
                onSave = { token ->
                    viewModel.saveToken(token, original = existing) { navController.popBackStack(Routes.HOME, inclusive = false) }
                },
                onRevealSecret = requireAuth,
                onFetchIcon = viewModel::fetchIcon,
                knownTags = allTags
            )
        }

        composable(Routes.SETTINGS) {
            SettingsScreen(
                settings = settings,
                syncState = syncState,
                syncConfig = remember(syncState) { viewModel.syncConfig() },
                loginFlow = loginFlow,
                trashCount = trashed.size,
                accountCount = activeTokens.size,
                busy = busy,
                isAppLockAvailable = isAppLockAvailable,
                appPasswordEnabled = appPasswordEnabled,
                biometricEnabled = biometricEnabled,
                isBiometricAvailable = isBiometricAvailable,
                currentLanguage = currentLanguage,
                snackbarHostState = snackbarHostState,
                actions = SettingsActions(
                    onBack = { navController.popBackStack() },
                    onThemeChange = viewModel::setThemeMode,
                    onAmoledChange = viewModel::setAmoled,
                    onDynamicColorChange = viewModel::setDynamicColor,
                    onSortOrderChange = viewModel::setSortOrder,
                    onShowAccountNameChange = viewModel::setShowAccountName,
                    onShowNextCodeChange = viewModel::setShowNextCode,
                    onCompactModeChange = viewModel::setCompactMode,
                    onLockModeChange = onLockModeChange,
                    onBiometricChange = onBiometricChange,
                    onChangeAppPassword = onChangeAppPassword,
                    onLockTimeoutChange = viewModel::setLockTimeout,
                    onBlockScreenshotsChange = viewModel::setBlockScreenshots,
                    onHideCodesChange = viewModel::setHideCodes,
                    onClipboardClearChange = viewModel::setClipboardClearSeconds,
                    onTimeCorrectionChange = viewModel::setTimeCorrection,
                    onConnect = { server, user, appPassword, master, onResult ->
                        viewModel.connect(server, user, appPassword, master, onResult = onResult)
                    },
                    onStartLogin = { server -> viewModel.startLogin(server) { url -> runCatching { uriHandler.openUri(url) } } },
                    onRenewLogin = { viewModel.renewLogin { url -> runCatching { uriHandler.openUri(url) } } },
                    onCancelLogin = viewModel::cancelLogin,
                    onConnectWithLogin = { master, onResult -> viewModel.connectWithLogin(master, onResult) },
                    onReenterPassword = { passwordError = null; showReenterPassword = true },
                    // Cambiar la contraseña maestra o desconectar afecta a todos los dispositivos:
                    // se exige autenticarse (y, para cambiarla, la contraseña actual).
                    onChangePassword = { requireAuth { passwordError = null; showChangePassword = true } },
                    onDisconnect = { requireAuth { viewModel.disconnect() } },
                    onSyncNow = viewModel::syncNow,
                    onExportEncrypted = { uri -> passwordError = null; pendingExportUri = uri },
                    onExportPlain = viewModel::exportPlain,
                    requireAuth = requireAuth,
                    onImport = ::launchImport,
                    onOpenTrash = { navController.navigate(Routes.TRASH) },
                    domainsForMissingIcons = viewModel::domainsForMissingIcons,
                    onFetchMissingIcons = viewModel::fetchMissingIcons,
                    onOpenTutorial = { navController.navigate(Routes.TUTORIAL) },
                    onLanguageSelected = onLanguageSelected
                )
            )
        }

        // El mismo tutorial del primer arranque, abierto desde Ajustes.
        composable(Routes.TUTORIAL) {
            OnboardingScreen(onFinish = { navController.popBackStack() })
        }

        composable(Routes.TRASH) {
            TrashScreen(
                tokens = trashed,
                snackbarHostState = snackbarHostState,
                onBack = { navController.popBackStack() },
                onRestore = { id -> viewModel.restore(listOf(id)) },
                onDelete = { id -> viewModel.deletePermanently(listOf(id)) },
                onEmpty = viewModel::emptyTrash
            )
        }
    }

    // ------------------------------------------------------------------
    // Diálogos
    // ------------------------------------------------------------------

    // Los diálogos son ventanas aparte: con la app bloqueada no se muestran.
    if (appLocked) return

    qrToken?.let { TokenQrDialog(it) { qrToken = null } }

    importPreview?.let { preview ->
        ImportPreviewDialog(preview = preview, onDismiss = viewModel::cancelImport, onImport = viewModel::confirmImport)
    }

    linkToConfirm?.let { link ->
        val summary = remember(link) { LinkSummary.of(link) }
        if (summary == null) {
            LaunchedEffect(link) {
                linkToConfirm = null
                viewModel.reportScan(ScanOutcome.NotOtp)
            }
        } else {
            ConfirmDialog(
                title = stringResource(R.string.link_add_title),
                message = when (summary) {
                    is LinkSummary.Single -> stringResource(R.string.link_add_message, summary.name) +
                        (summary.mismatch?.let { (label, param) -> "\n\n" + stringResource(R.string.link_issuer_mismatch, label, param) } ?: "")
                    is LinkSummary.Batch -> pluralStringResource(R.plurals.link_add_batch, summary.count, summary.count)
                },
                confirmLabel = stringResource(R.string.add_account),
                onDismiss = { linkToConfirm = null },
                onConfirm = {
                    linkToConfirm = null
                    viewModel.handleExternalLink(link)
                }
            )
        }
    }

    if (showReenterPassword) {
        val wrongPassword = stringResource(R.string.sync_error_wrong_password)
        PasswordDialog(
            title = stringResource(R.string.enter_master_password),
            message = stringResource(R.string.reenter_password_message),
            confirmLabel = stringResource(R.string.unlock),
            busy = busy,
            error = passwordError,
            onDismiss = { showReenterPassword = false },
            onConfirm = { password ->
                viewModel.reenterMasterPassword(password) { error ->
                    if (error == null) showReenterPassword = false
                    else passwordError = if (error == SyncError.WRONG_PASSWORD) wrongPassword else resources.getString(syncErrorRes(error))
                }
            }
        )
    }

    if (showChangePassword) {
        PasswordDialog(
            title = stringResource(R.string.change_master_password),
            message = stringResource(R.string.change_password_message),
            confirmLabel = stringResource(R.string.change),
            confirm = true,
            busy = busy,
            error = passwordError,
            warning = stringResource(R.string.master_password_warning),
            onDismiss = { showChangePassword = false },
            onConfirm = {},
            onConfirmWithCurrent = { current, password ->
                viewModel.changeMasterPassword(current, password) { error ->
                    if (error == null) {
                        showChangePassword = false
                        scope.launch { snackbarHostState.showSnackbar(resources.getString(R.string.password_changed)) }
                    } else {
                        passwordError = resources.getString(syncErrorRes(error))
                    }
                }
            }
        )
    }

    pendingExportUri?.let { uri ->
        PasswordDialog(
            title = stringResource(R.string.export_encrypted),
            message = stringResource(R.string.export_password_message),
            confirmLabel = stringResource(R.string.export),
            confirm = true,
            busy = busy,
            onDismiss = {
                pendingExportUri = null
                // El fichero ya se creó vacío al elegirlo: se borra para no dejar basura.
                runCatching { android.provider.DocumentsContract.deleteDocument(context.contentResolver, uri) }
            },
            onConfirm = { password ->
                pendingExportUri = null
                viewModel.exportEncrypted(uri, password)
            }
        )
    }

    if (pendingImport != null) {
        val wrongPassword = stringResource(R.string.error_wrong_password)
        PasswordDialog(
            title = stringResource(R.string.import_encrypted_title),
            message = stringResource(
                when ((pendingImport as? ImportContent.ForeignEncrypted)?.app) {
                    ImportContent.ForeignEncrypted.App.AEGIS -> R.string.import_aegis_password
                    ImportContent.ForeignEncrypted.App.TWOFAS -> R.string.import_2fas_password
                    null -> R.string.import_encrypted_message
                }
            ),
            confirmLabel = stringResource(R.string.import_action),
            busy = busy,
            error = passwordError,
            onDismiss = {
                passwordError = null
                viewModel.cancelEncryptedImport()
            },
            onConfirm = { password ->
                passwordError = null
                viewModel.importEncrypted(password) { passwordError = wrongPassword }
            }
        )
    }
}

/** Resumen de un enlace externo para confirmar antes de añadirlo. */
private sealed interface LinkSummary {
    data class Single(val name: String, val mismatch: Pair<String, String>? = null) : LinkSummary
    data class Batch(val count: Int) : LinkSummary

    companion object {
        fun of(link: String): LinkSummary? =
            OtpAuthUri.parseOrNull(link)?.let { Single(it.displayName, OtpAuthUri.issuerMismatch(link)) }
                ?: runCatching { GoogleMigration.parse(link).tokens.size }.getOrNull()?.takeIf { it > 0 }?.let { Batch(it) }
    }
}
