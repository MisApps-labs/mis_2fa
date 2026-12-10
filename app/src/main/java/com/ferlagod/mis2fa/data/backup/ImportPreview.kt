// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.data.backup

import com.ferlagod.mis2fa.model.Token

/** Una cuenta de un fichero a importar, con lo que se sabe de ella antes de añadirla. */
data class ImportCandidate(
    val token: Token,
    val status: Status,
    /** La clave es válida pero muy corta (probablemente incompleta). */
    val weakSecret: Boolean,
    /** Nombre de la cuenta existente con la misma clave ([Status.SAME_SECRET]). */
    val existingName: String? = null
) {
    enum class Status {
        /** No está en el dispositivo. */
        NEW,
        /** Ya está (misma clave, emisor y cuenta): no se puede volver a añadir. */
        EXISTS,
        /** Hay otra cuenta con la misma clave pero otro nombre: probablemente la misma, renombrada. */
        SAME_SECRET
    }

    /** Se marca para importar al abrir la vista previa. */
    val selectedByDefault: Boolean get() = status == Status.NEW
}

/** Lo que se va a importar: [skipped] son entradas que no se han podido leer. */
data class ImportPreview(val candidates: List<ImportCandidate>, val skipped: Int) {

    companion object {
        /**
         * Compara [incoming] con las cuentas del dispositivo ([existing], incluida la papelera:
         * una cuenta idéntica que esté allí se restaura en lugar de duplicarse). Las repetidas
         * dentro del propio fichero se cuentan una vez.
         */
        fun build(existing: List<Token>, incoming: List<Token>, skipped: Int): ImportPreview {
            val byIdentity = existing.associateBy { it.identityKey }
            val bySecret = existing.filter { !it.isTrashed }.groupBy { secretKey(it) }
            val candidates = incoming.distinctBy { it.identityKey }.map { token ->
                val same = byIdentity[token.identityKey]
                val sameSecret = bySecret[secretKey(token)]?.firstOrNull()
                val status = when {
                    same != null && !same.isTrashed -> ImportCandidate.Status.EXISTS
                    same == null && sameSecret != null -> ImportCandidate.Status.SAME_SECRET
                    else -> ImportCandidate.Status.NEW
                }
                ImportCandidate(
                    token = token,
                    status = status,
                    weakSecret = Token.isWeakSecret(token.secret),
                    existingName = sameSecret?.takeIf { status == ImportCandidate.Status.SAME_SECRET }?.let { describe(it) }
                )
            }
            return ImportPreview(candidates, skipped + (incoming.size - candidates.size).coerceAtLeast(0))
        }

        private fun secretKey(token: Token) = "${token.type}|${token.secret.uppercase()}"

        private fun describe(token: Token) =
            if (token.issuer.isNotBlank() && token.account.isNotBlank()) "${token.issuer} (${token.account})" else token.displayName
    }
}
