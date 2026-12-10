// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.ui.screen

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Image
import com.ferlagod.mis2fa.ui.components.ExcludeWindowFromAutofill
import com.ferlagod.mis2fa.ui.components.PasswordField
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.ferlagod.mis2fa.R

/**
 * Pantalla que tapa la app mientras está bloqueada.
 * Captura todos los toques para que no lleguen al contenido de debajo.
 *
 * @param passwordMode la bóveda está cifrada con la contraseña de la app: se muestra el campo.
 * @param onPassword comprueba la contraseña; llama a su segundo parámetro con false si es incorrecta.
 * @param showBiometric muestra el botón de huella (contraseña de la app con huella activada).
 * @param onUnlock pide la huella/PIN del sistema.
 */
@Composable
fun AppLockScreen(
    onUnlock: () -> Unit,
    passwordMode: Boolean = false,
    showBiometric: Boolean = false,
    busy: Boolean = false,
    onPassword: (password: String, onResult: (Boolean) -> Unit) -> Unit = { _, _ -> }
) {
    val activity = LocalActivity.current
    // "Atrás" con la app bloqueada la manda al fondo en lugar de mostrar el contenido.
    BackHandler { activity?.moveTaskToBack(true) }
    var password by remember { mutableStateOf("") }
    var wrong by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }

    fun submit() {
        if (password.isEmpty() || busy) return
        onPassword(password) { ok ->
            wrong = !ok
            if (ok) password = ""
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        ExcludeWindowFromAutofill()
        Image(
            painter = painterResource(R.drawable.ic_logo_round),
            contentDescription = null,
            modifier = Modifier.size(if (passwordMode) 88.dp else 120.dp)
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.app_locked_title),
            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = stringResource(if (passwordMode) R.string.app_locked_password_message else R.string.app_locked_message),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(28.dp))
        if (passwordMode) {
            PasswordField(
                value = password,
                onValueChange = { password = it; wrong = false },
                label = stringResource(R.string.password),
                isError = wrong,
                supportingText = if (wrong) stringResource(R.string.error_wrong_password) else null,
                onImeAction = ::submit,
                enabled = !busy,
                modifier = Modifier.widthIn(max = 360.dp).focusRequester(focus)
            )
            Spacer(modifier = Modifier.height(16.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = ::submit, enabled = !busy && password.isNotEmpty(), shape = RoundedCornerShape(12.dp)) {
                    Icon(Icons.Rounded.LockOpen, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.unlock))
                }
                if (showBiometric) {
                    Spacer(modifier = Modifier.width(12.dp))
                    FilledTonalIconButton(onClick = onUnlock, enabled = !busy) {
                        Icon(Icons.Rounded.Fingerprint, contentDescription = stringResource(R.string.biometric_unlock))
                    }
                }
            }
            if (busy) {
                Spacer(modifier = Modifier.height(16.dp))
                CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
            }
            // Sin huella, el teclado se abre directamente.
            LaunchedEffect(showBiometric) { if (!showBiometric) runCatching { focus.requestFocus() } }
        } else {
            Button(onClick = onUnlock, shape = RoundedCornerShape(12.dp)) {
                Icon(Icons.Rounded.Fingerprint, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.unlock))
            }
        }
    }
}
