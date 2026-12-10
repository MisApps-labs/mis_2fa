// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.data.sync

import com.ferlagod.mis2fa.model.Token
import com.ferlagod.mis2fa.model.VaultData

/**
 * Reglas para combinar la bóveda del dispositivo con la del servidor.
 *
 * Están pensadas para que **nunca se pierda una cuenta**:
 * - Es una unión: que una cuenta falte en un lado no la borra del otro.
 * - Solo una lápida (borrado definitivo desde la papelera) elimina una cuenta, y solo si la
 *   cuenta no se ha modificado después del borrado.
 * - Si una cuenta cambió en los dos lados, gana la modificación más reciente.
 * - En HOTP se conserva siempre el contador más alto, para no repetir códigos ya usados.
 *
 * La fusión es conmutativa: los dos dispositivos llegan al mismo resultado.
 */
object SyncMerger {

    fun merge(a: VaultData, b: VaultData): VaultData {
        val tombstones = (a.tombstones.keys + b.tombstones.keys).associateWith { id ->
            maxOf(a.tombstones[id] ?: Long.MIN_VALUE, b.tombstones[id] ?: Long.MIN_VALUE)
        }
        val byIdA = a.tokens.associateBy { it.id }
        val byIdB = b.tokens.associateBy { it.id }
        val tokens = (byIdA.keys + byIdB.keys).mapNotNull { id ->
            val winner = pick(byIdA[id], byIdB[id]) ?: return@mapNotNull null
            val deletedAt = tombstones[id]
            if (deletedAt != null && deletedAt >= winner.updatedAt) null else winner
        }.sortedWith(compareBy<Token> { it.createdAt }.thenBy { it.id })
        return VaultData(tokens, tombstones, maxOf(a.revision, b.revision))
    }

    private fun pick(x: Token?, y: Token?): Token? {
        if (x == null) return y
        if (y == null) return x
        val winner = when {
            x.updatedAt > y.updatedAt -> x
            y.updatedAt > x.updatedAt -> y
            // Empate: criterio determinista para que todos los dispositivos elijan lo mismo.
            else -> if (x.toJson().toString() >= y.toJson().toString()) x else y
        }
        val counter = maxOf(x.counter, y.counter)
        return if (winner.counter == counter) winner else winner.copy(counter = counter)
    }

    /** Las lápidas se guardan este tiempo; después se descartan para que la bóveda no crezca sin fin. */
    const val TOMBSTONE_TTL_MS = 180L * 24 * 60 * 60 * 1000

    /**
     * Quita las lápidas de hace más de [TOMBSTONE_TTL_MS]. Se hace aparte de [merge] para que la
     * fusión siga siendo pura y conmutativa.
     *
     * Contrapartida, en el sentido seguro: si un dispositivo pasa más de 6 meses sin sincronizar
     * y aún tiene una cuenta borrada en otro, esa cuenta vuelve a aparecer (nunca al revés).
     */
    fun purgeTombstones(vault: VaultData, now: Long): VaultData {
        val limit = now - TOMBSTONE_TTL_MS
        val kept = vault.tombstones.filterValues { it >= limit }
        return if (kept.size == vault.tombstones.size) vault else vault.copy(tombstones = kept)
    }

    /** Una fecha más allá de "ahora + esto" solo puede venir de un reloj mal puesto. */
    const val MAX_FUTURE_MS = 60L * 60 * 1000

    /**
     * Sustituye por [now] las fechas posteriores a [limit] (cuentas y lápidas). Todos los
     * dispositivos acaban con fechas razonables y la fusión vuelve a decidir por la edición real
     * más reciente.
     */
    fun clampFuture(vault: VaultData, limit: Long, now: Long): VaultData {
        fun Long.fix() = if (this > limit) now else this
        val tokens = vault.tokens.map { t ->
            if (t.updatedAt <= limit && t.createdAt <= limit && (t.trashedAt ?: 0) <= limit) t
            else t.copy(updatedAt = t.updatedAt.fix(), createdAt = t.createdAt.fix(), trashedAt = t.trashedAt?.fix())
        }
        val tombstones = vault.tombstones.mapValues { (_, at) -> at.fix() }
        return if (tokens == vault.tokens && tombstones == vault.tombstones) vault else vault.copy(tokens = tokens, tombstones = tombstones)
    }

    /** Mismo contenido aunque el orden de la lista sea distinto. */
    fun sameContent(x: VaultData, y: VaultData): Boolean =
        x.tombstones == y.tombstones && x.tokens.size == y.tokens.size && x.tokens.toSet() == y.tokens.toSet()
}
