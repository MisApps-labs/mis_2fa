// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 ferlagod
// Mis 2FA — https://github.com/MisApps-labs/mis_2fa

package com.ferlagod.mis2fa.ui.screen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.ferlagod.mis2fa.R
import com.ferlagod.mis2fa.data.backup.ImportCandidate
import com.ferlagod.mis2fa.data.backup.ImportPreview
import com.ferlagod.mis2fa.model.Token
import com.ferlagod.mis2fa.ui.components.SingleLine
import com.ferlagod.mis2fa.ui.components.TokenAvatar
import com.ferlagod.mis2fa.ui.theme.warningTextColor

/**
 * Vista previa de una importación: el usuario ve qué cuentas trae el fichero, cuáles ya tiene y
 * cuáles parecen dudosas, y elige cuáles añadir.
 */
@Composable
fun ImportPreviewDialog(
    preview: ImportPreview,
    onDismiss: () -> Unit,
    onImport: (List<Token>) -> Unit
) {
    val selected = remember(preview) {
        mutableStateListOf<Boolean>().apply { addAll(preview.candidates.map { it.selectedByDefault }) }
    }
    val selectable = preview.candidates.map { it.status != ImportCandidate.Status.EXISTS }
    val count = selected.count { it }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn)
    ) {
        Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.statusBarsPadding().navigationBarsPadding()) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(4.dp)) {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.cancel))
                    }
                    Text(
                        stringResource(R.string.import_preview_title),
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f)
                    )
                    val all = selected.indices.filter { selectable[it] }.all { selected[it] }
                    TextButton(onClick = { selected.indices.forEach { if (selectable[it]) selected[it] = !all } }) {
                        Text(stringResource(if (all) R.string.select_none else R.string.select_all))
                    }
                }
                Text(
                    text = pluralStringResource(R.plurals.import_preview_summary, preview.candidates.size, preview.candidates.size) +
                        if (preview.skipped > 0) " " + pluralStringResource(R.plurals.import_preview_skipped, preview.skipped, preview.skipped) else "",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp)
                )
                LazyColumn(
                    contentPadding = PaddingValues(vertical = 8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    itemsIndexed(preview.candidates) { index, candidate ->
                        CandidateRow(
                            candidate = candidate,
                            checked = selected[index],
                            enabled = selectable[index],
                            onToggle = { selected[index] = !selected[index] }
                        )
                        HorizontalDivider(modifier = Modifier.padding(start = 72.dp))
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.End,
                    modifier = Modifier.fillMaxWidth().padding(16.dp)
                ) {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = { onImport(preview.candidates.filterIndexed { i, _ -> selected[i] }.map { it.token }) },
                        enabled = count > 0,
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(pluralStringResource(R.plurals.import_preview_action, count, count), fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun CandidateRow(candidate: ImportCandidate, checked: Boolean, enabled: Boolean, onToggle: () -> Unit) {
    val token = candidate.token
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onToggle)
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        TokenAvatar(token.displayName, icon = token.icon, size = 40.dp)
        Spacer(modifier = Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            SingleLine(token.displayName, MaterialTheme.typography.titleSmall, MaterialTheme.colorScheme.onSurface)
            if (token.account.isNotBlank() && token.issuer.isNotBlank()) {
                SingleLine(token.account, MaterialTheme.typography.bodySmall, MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val notes = buildList {
                when (candidate.status) {
                    ImportCandidate.Status.EXISTS -> add(stringResource(R.string.import_status_exists))
                    ImportCandidate.Status.SAME_SECRET -> add(stringResource(R.string.import_status_same_secret, candidate.existingName.orEmpty()))
                    ImportCandidate.Status.NEW -> Unit
                }
                if (candidate.weakSecret) add(stringResource(R.string.import_status_weak))
            }
            if (notes.isNotEmpty()) {
                Text(
                    notes.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (candidate.status == ImportCandidate.Status.EXISTS) MaterialTheme.colorScheme.onSurfaceVariant else warningTextColor()
                )
            }
        }
        Checkbox(checked = checked, onCheckedChange = { onToggle() }, enabled = enabled)
    }
}
