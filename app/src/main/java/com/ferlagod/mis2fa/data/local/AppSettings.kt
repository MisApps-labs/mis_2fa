// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.data.local

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.ferlagod.mis2fa.util.TrustedClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Tema de la interfaz. */
enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** Orden de las cuentas (las fijadas siempre van primero). */
enum class SortOrder { ISSUER, ACCOUNT, NEWEST, OLDEST, CUSTOM }

/** Cómo se bloquea la app. */
enum class LockMode {
    NONE,
    /** Huella, cara o PIN del dispositivo (solo protege la interfaz). */
    DEVICE,
    /** Contraseña propia de Mis 2FA que cifra la bóveda (ver VaultLock). */
    PASSWORD
}

/** Tiempo en segundo plano tras el que se vuelve a pedir el desbloqueo. */
enum class LockTimeout(val millis: Long) {
    IMMEDIATELY(0L),
    ONE_MINUTE(60_000L),
    FIVE_MINUTES(5 * 60_000L)
}

/** Avisos de ayuda que se muestran una sola vez (hasta que el usuario los cierra). */
object Hints {
    /** En el inicio, sin Nextcloud: los códigos solo están en este dispositivo. */
    const val SYNC = "sync"
    /** En el inicio: tocar un código lo copia, mantenerlo pulsado muestra más opciones. */
    const val GESTURES = "gestures"
    /** En el inicio, sin bloqueo: recomendar activarlo. */
    const val APP_LOCK = "app_lock"
}

private const val DAY_MS = 24L * 60 * 60 * 1000
const val BACKUP_REMINDER_DAYS = 30L
/** Días sin conseguir sincronizar tras los que Nextcloud deja de contar como copia. */
const val SYNC_STALE_DAYS = 7L
private const val BACKUP_SNOOZE_DAYS = 14L

/** Preferencias de la app que no son secretas. */
data class AppSettingsState(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    /** En modo oscuro, negro puro en lugar de gris (pantallas OLED). */
    val amoled: Boolean = false,
    /** Colores del fondo de pantalla (Material You, Android 12+) en vez de los de la marca. */
    val dynamicColor: Boolean = false,
    val sortOrder: SortOrder = SortOrder.ISSUER,
    val appLock: Boolean = false,
    val lockTimeout: LockTimeout = LockTimeout.ONE_MINUTE,
    /** Impide capturas de pantalla y oculta la app en "Recientes". */
    val blockScreenshots: Boolean = true,
    /** Los códigos se muestran como "••• •••" hasta tocarlos. */
    val hideCodes: Boolean = false,
    /** Muestra debajo el código del siguiente periodo (útil cuando al actual le quedan segundos). */
    val showNextCode: Boolean = true,
    /** Muestra el nombre de la cuenta debajo del emisor. */
    val showAccountName: Boolean = true,
    /** Tarjetas más bajas para ver más cuentas a la vez. */
    val compactMode: Boolean = false,
    /** Segundos tras los que se borra el portapapeles (0 = nunca). */
    val clipboardClearSeconds: Int = 30,
    /** Avisos de [Hints] que el usuario ya ha cerrado. */
    val dismissedHints: Set<String> = emptySet(),
    /** El tutorial del primer arranque ya se ha visto (o saltado). */
    val onboardingDone: Boolean = false,
    /** Diferencia medida con el reloj del servidor (servidor − dispositivo, ms). */
    val clockOffsetMs: Long = 0L,
    /** Cuándo se midió [clockOffsetMs]; 0 = nunca. */
    val clockMeasuredAt: Long = 0L,
    /** Calcular los códigos con la hora del servidor en lugar de la del dispositivo. */
    val timeCorrection: Boolean = false,
    /** Última exportación de una copia de seguridad (0 = nunca). */
    val lastBackupAt: Long = 0L,
    /** El recordatorio de copia no se muestra hasta este momento. */
    val backupReminderSnoozedUntil: Long = 0L
) {
    /** La sincronización falla y la última correcta ([lastSync], 0 = nunca) queda ya lejos. */
    fun syncStale(now: Long, failing: Boolean, lastSync: Long): Boolean =
        failing && now - lastSync > SYNC_STALE_DAYS * DAY_MS

    /**
     * Toca recordar una copia: sin Nextcloud (o si lleva días fallando, ver
     * [syncStale]), las cuentas pueden estar solo en este dispositivo. Se avisa
     * si nunca se ha exportado una o si la última tiene más de [BACKUP_REMINDER_DAYS] días.
     */
    fun backupReminderDue(now: Long, syncWorking: Boolean, accounts: Int): Boolean =
        !syncWorking && accounts > 0 && now >= backupReminderSnoozedUntil &&
            (lastBackupAt == 0L || now - lastBackupAt > BACKUP_REMINDER_DAYS * DAY_MS)

    /** El reloj del dispositivo va desfasado según una medida reciente. */
    val clockSkewed: Boolean
        get() = clockMeasuredAt > 0 && TrustedClock.isSignificant(clockOffsetMs) &&
            System.currentTimeMillis() - clockMeasuredAt < TrustedClock.MAX_AGE_MS

    fun showHint(key: String) = key !in dismissedHints
}

/**
 * Preferencias no sensibles en SharedPreferences normales, expuestas como [StateFlow]
 * para que la interfaz reaccione al instante. Comparte fichero con el idioma.
 */
class AppSettings private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(read())
    val state: StateFlow<AppSettingsState> = _state.asStateFlow()

    private fun read() = AppSettingsState(
        themeMode = enumOrDefault(prefs.getString(KEY_THEME, null), ThemeMode.SYSTEM),
        amoled = prefs.getBoolean(KEY_AMOLED, false),
        dynamicColor = prefs.getBoolean(KEY_DYNAMIC_COLOR, false),
        sortOrder = enumOrDefault(prefs.getString(KEY_SORT, null), SortOrder.ISSUER),
        appLock = prefs.getBoolean(KEY_APP_LOCK, false),
        lockTimeout = enumOrDefault(prefs.getString(KEY_LOCK_TIMEOUT, null), LockTimeout.ONE_MINUTE),
        blockScreenshots = prefs.getBoolean(KEY_BLOCK_SCREENSHOTS, true),
        hideCodes = prefs.getBoolean(KEY_HIDE_CODES, false),
        showNextCode = prefs.getBoolean(KEY_SHOW_NEXT, true),
        showAccountName = prefs.getBoolean(KEY_SHOW_ACCOUNT, true),
        compactMode = prefs.getBoolean(KEY_COMPACT, false),
        clipboardClearSeconds = prefs.getInt(KEY_CLIPBOARD_CLEAR, 30),
        dismissedHints = prefs.getStringSet(KEY_DISMISSED_HINTS, null)?.toSet().orEmpty(),
        onboardingDone = prefs.getBoolean(KEY_ONBOARDING_DONE, false),
        clockOffsetMs = prefs.getLong(KEY_CLOCK_OFFSET, 0L),
        clockMeasuredAt = prefs.getLong(KEY_CLOCK_MEASURED_AT, 0L),
        timeCorrection = prefs.getBoolean(KEY_TIME_CORRECTION, false),
        lastBackupAt = prefs.getLong(KEY_LAST_BACKUP, 0L),
        backupReminderSnoozedUntil = prefs.getLong(KEY_BACKUP_SNOOZE, 0L)
    ).also {
        TrustedClock.offsetMs = it.clockOffsetMs
        TrustedClock.measuredAt = it.clockMeasuredAt
        TrustedClock.correct = it.timeCorrection
    }

    private fun update(block: SharedPreferences.Editor.() -> Unit) {
        prefs.edit(action = block)
        _state.value = read()
    }

    fun setThemeMode(mode: ThemeMode) = update { putString(KEY_THEME, mode.name) }
    fun setAmoled(enabled: Boolean) = update { putBoolean(KEY_AMOLED, enabled) }
    fun setDynamicColor(enabled: Boolean) = update { putBoolean(KEY_DYNAMIC_COLOR, enabled) }
    fun setSortOrder(order: SortOrder) = update { putString(KEY_SORT, order.name) }
    fun setAppLock(enabled: Boolean) = update { putBoolean(KEY_APP_LOCK, enabled) }
    fun setLockTimeout(timeout: LockTimeout) = update { putString(KEY_LOCK_TIMEOUT, timeout.name) }
    fun setBlockScreenshots(enabled: Boolean) = update { putBoolean(KEY_BLOCK_SCREENSHOTS, enabled) }
    fun setHideCodes(enabled: Boolean) = update { putBoolean(KEY_HIDE_CODES, enabled) }
    fun setShowNextCode(enabled: Boolean) = update { putBoolean(KEY_SHOW_NEXT, enabled) }
    fun setCompactMode(enabled: Boolean) = update { putBoolean(KEY_COMPACT, enabled) }
    fun setShowAccountName(enabled: Boolean) = update { putBoolean(KEY_SHOW_ACCOUNT, enabled) }
    fun setClipboardClearSeconds(seconds: Int) = update { putInt(KEY_CLIPBOARD_CLEAR, seconds) }

    fun setBackupDone() = update { putLong(KEY_LAST_BACKUP, System.currentTimeMillis()) }

    /** "Más tarde": el recordatorio vuelve dentro de [BACKUP_SNOOZE_DAYS] días. */
    fun snoozeBackupReminder() = update { putLong(KEY_BACKUP_SNOOZE, System.currentTimeMillis() + BACKUP_SNOOZE_DAYS * DAY_MS) }

    fun setTimeCorrection(enabled: Boolean) = update { putBoolean(KEY_TIME_CORRECTION, enabled) }

    /**
     * Guarda el desfase medido en una sincronización. Para no reescribir las preferencias en cada
     * una, solo se guarda si cambia en más de 1 s o si la medida anterior tiene más de una hora.
     */
    fun setClockOffset(offsetMs: Long) {
        val now = System.currentTimeMillis()
        val current = _state.value
        if (kotlin.math.abs(offsetMs - current.clockOffsetMs) < 1_000 && now - current.clockMeasuredAt < 60 * 60 * 1000L) return
        update {
            putLong(KEY_CLOCK_OFFSET, offsetMs)
            putLong(KEY_CLOCK_MEASURED_AT, now)
        }
    }

    fun setOnboardingDone() {
        if (!_state.value.onboardingDone) update { putBoolean(KEY_ONBOARDING_DONE, true) }
    }

    fun dismissHint(key: String) {
        if (key in _state.value.dismissedHints) return
        update { putStringSet(KEY_DISMISSED_HINTS, _state.value.dismissedHints + key) }
    }

    companion object {
        private const val PREFS = "mis2fa_settings"
        private const val KEY_THEME = "theme_mode"
        private const val KEY_AMOLED = "amoled"
        private const val KEY_DYNAMIC_COLOR = "dynamic_color"
        private const val KEY_SORT = "sort_order"
        private const val KEY_APP_LOCK = "app_lock"
        private const val KEY_LOCK_TIMEOUT = "lock_timeout"
        private const val KEY_BLOCK_SCREENSHOTS = "block_screenshots"
        private const val KEY_HIDE_CODES = "hide_codes"
        private const val KEY_SHOW_NEXT = "show_next_code"
        private const val KEY_COMPACT = "compact_mode"
        private const val KEY_SHOW_ACCOUNT = "show_account_name"
        private const val KEY_CLIPBOARD_CLEAR = "clipboard_clear_seconds"
        private const val KEY_DISMISSED_HINTS = "dismissed_hints"
        private const val KEY_ONBOARDING_DONE = "onboarding_done"
        private const val KEY_CLOCK_OFFSET = "clock_offset_ms"
        private const val KEY_CLOCK_MEASURED_AT = "clock_measured_at"
        private const val KEY_TIME_CORRECTION = "time_correction"
        private const val KEY_LAST_BACKUP = "last_backup_at"
        private const val KEY_BACKUP_SNOOZE = "backup_snoozed_until"

        val CLIPBOARD_CLEAR_OPTIONS = listOf(15, 30, 60, 0)

        @Volatile
        private var INSTANCE: AppSettings? = null

        fun getInstance(context: Context): AppSettings =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: AppSettings(context).also { INSTANCE = it }
            }

        private inline fun <reified E : Enum<E>> enumOrDefault(name: String?, default: E): E =
            name?.let { n -> enumValues<E>().firstOrNull { it.name == n } } ?: default
    }
}
