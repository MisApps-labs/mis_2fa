// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.util

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableIntStateOf

/**
 * Pantallas que muestran la clave secreta (QR de una cuenta, clave visible al editar) se protegen
 * de capturas y grabaciones aunque el usuario haya desactivado "Bloquear capturas": una captura
 * de la clave equivale a una copia de la cuenta.
 */
object ScreenSecurity {
    /** Cuántas pantallas piden ahora mismo protección (la actividad lo observa). */
    val forced = mutableIntStateOf(0)
}

/** Mientras esté en la composición, la ventana lleva FLAG_SECURE. */
@Composable
fun ForceSecureScreen() {
    DisposableEffect(Unit) {
        ScreenSecurity.forced.intValue++
        onDispose { ScreenSecurity.forced.intValue-- }
    }
}
