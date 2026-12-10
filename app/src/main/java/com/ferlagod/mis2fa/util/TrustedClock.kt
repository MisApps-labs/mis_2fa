// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.util

import kotlin.math.abs

/**
 * Hora de referencia de la app.
 *
 * Los códigos TOTP dependen de que el reloj del móvil esté en hora: con unos 30 s de desfase
 * dejan de funcionar sin que nada lo indique. Cada sincronización mide la diferencia con el reloj
 * del servidor Nextcloud (cabecera HTTP `Date`) y la guarda aquí ([AppSettings] la mantiene
 * al día).
 */
object TrustedClock {

    /** A partir de este desfase se avisa: con 30 s los códigos ya fallan; 15 s es margen de sobra. */
    const val WARN_THRESHOLD_MS = 15_000L

    /** Una medida más antigua que esto ya no se usa para avisar (el usuario puede haber corregido la hora). */
    const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    /** Servidor − dispositivo, en milisegundos (positivo: el móvil va atrasado). */
    @Volatile
    var offsetMs: Long = 0L

    /** Momento (reloj del dispositivo) de la última medida; 0 = nunca. */
    @Volatile
    var measuredAt: Long = 0L

    /** El usuario ha pedido calcular los códigos con la hora del servidor. */
    @Volatile
    var correct: Boolean = false

    /** Hora con la que se calculan los códigos. */
    fun codeTime(): Long = System.currentTimeMillis() + if (correct) offsetMs else 0L

    /** Mejor estimación de la hora real (la del servidor si se conoce). */
    fun serverTime(): Long = System.currentTimeMillis() + offsetMs

    /**
     * Desfase calculado a partir de la cabecera `Date` de una respuesta. La cabecera tiene
     * resolución de 1 s (se trunca), así que se suma medio segundo, y se compara con el punto
     * medio entre el envío y la recepción para descontar la latencia de la red.
     */
    fun offsetFromHttpDate(serverDateMs: Long, sentAtMs: Long, receivedAtMs: Long): Long =
        serverDateMs + 500 - (sentAtMs + receivedAtMs) / 2

    fun isSignificant(offset: Long) = abs(offset) >= WARN_THRESHOLD_MS
}
