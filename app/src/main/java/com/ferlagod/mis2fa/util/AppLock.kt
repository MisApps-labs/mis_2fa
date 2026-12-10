// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.util

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import androidx.annotation.RequiresApi
import javax.crypto.Cipher

/**
 * Bloqueo de la app con la huella, la cara o el PIN/patrón del dispositivo.
 *
 * Usa directamente las APIs del sistema (sin dependencias extra):
 * - Android 11+: `BiometricPrompt` solo con biometría fuerte (clase 3) o el PIN del dispositivo.
 * - Android 10: `BiometricPrompt` con el PIN del dispositivo como alternativa.
 * - Android 8-9: pantalla de confirmación de credenciales del sistema.
 */
object AppLock {

    /** BiometricConstants.BIOMETRIC_ERROR_NEGATIVE_BUTTON (no es pública en BiometricPrompt). */
    private const val ERROR_NEGATIVE_BUTTON = 13

    /** El dispositivo tiene PIN, patrón o contraseña (requisito para el bloqueo). */
    fun isAvailable(context: Context): Boolean =
        context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

    /**
     * Pide autenticación. En Android 8-9 devuelve un [Intent] que la actividad debe lanzar
     * esperando RESULT_OK; en el resto, el resultado llega por [onResult].
     */
    fun authenticate(
        activity: Activity,
        title: String,
        subtitle: String,
        onResult: (success: Boolean) -> Unit
    ): Intent? {
        if (!isAvailable(activity)) {
            onResult(true)
            return null
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            return activity.getSystemService(KeyguardManager::class.java)
                ?.createConfirmDeviceCredentialIntent(title, subtitle)
                ?: run { onResult(true); null }
        }

        val builder = BiometricPrompt.Builder(activity)
            .setTitle(title)
            .setSubtitle(subtitle)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
        } else {
            @Suppress("DEPRECATION")
            builder.setDeviceCredentialAllowed(true)
        }

        builder.build().authenticate(
            CancellationSignal(),
            activity.mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) = onResult(true)
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) = onResult(false)
            }
        )
        return null
    }

    /** Hay huella o cara fuerte (clase 3) registrada: requisito para desbloquear con la contraseña de la app. */
    fun isStrongBiometricAvailable(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            context.getSystemService(BiometricManager::class.java)
                ?.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS

    /**
     * Huella o cara fuerte ligada a una operación criptográfica del Keystore (desbloquear la
     * bóveda con la contraseña de la app). [onResult] recibe el cifrador ya autorizado, o null si
     * se cancela o falla; [negativeLabel] es el botón para escribir la contraseña en su lugar.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    fun authenticateWithCipher(
        activity: Activity,
        title: String,
        subtitle: String,
        negativeLabel: String,
        cipher: Cipher,
        onResult: (Cipher?) -> Unit
    ) {
        val prompt = BiometricPrompt.Builder(activity)
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButton(negativeLabel, activity.mainExecutor) { _, _ -> onResult(null) }
            .build()
        prompt.authenticate(
            BiometricPrompt.CryptoObject(cipher),
            CancellationSignal(),
            activity.mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) =
                    onResult(result?.cryptoObject?.cipher)
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                    // El botón negativo también llega aquí en algunas versiones: se avisa una vez.
                    if (errorCode != ERROR_NEGATIVE_BUTTON) onResult(null)
                }
            }
        )
    }
}
