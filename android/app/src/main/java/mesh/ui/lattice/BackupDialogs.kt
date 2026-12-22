package mesh.ui.lattice

import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** A selected backup file awaiting confirmation in the restore dialog. */
data class LatticeRestorePlan(
    val uri: Uri,
    val kind: LatticeBackupFileKind
)

/**
 * Passphrase entry for a new encrypted backup. The passphrase lives only in
 * this dialog's in-memory state and is cleared when the dialog closes.
 */
@Composable
fun BackupExportDialog(
    onDismiss: () -> Unit,
    onConfirm: (passphrase: String) -> Unit
) {
    var passphrase by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    fun close() {
        passphrase = ""
        confirmation = ""
        error = null
        onDismiss()
    }

    AlertDialog(
        onDismissRequest = { close() },
        containerColor = LatticeColors.SurfaceHigh,
        titleContentColor = LatticeColors.TextPrimary,
        textContentColor = LatticeColors.TextSecondary,
        title = { Text("Encrypted backup", style = LatticeType.Title) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "The backup is authenticated and encrypted with AES-256-GCM using a " +
                        "key derived from this passphrase (PBKDF2-HMAC-SHA256). It includes " +
                        "messages, conversations, peers and trust state, enrollment and " +
                        "provisioned peers, profile, groups and group messages, reactions, " +
                        "thread metadata, media and peer avatars.",
                    style = LatticeType.BodySecondary
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    "Identity private keys are never written to a data backup. Back them up " +
                        "separately with Identity & keys → Backup keys. There is no way to " +
                        "recover a forgotten backup passphrase.",
                    style = LatticeType.Caption,
                    color = LatticeColors.Amber
                )
                Spacer(modifier = Modifier.height(12.dp))
                SecretField(
                    value = passphrase,
                    onValueChange = {
                        passphrase = it
                        error = null
                    },
                    placeholder = "Passphrase (at least 8 characters)"
                )
                Spacer(modifier = Modifier.height(8.dp))
                SecretField(
                    value = confirmation,
                    onValueChange = {
                        confirmation = it
                        error = null
                    },
                    placeholder = "Confirm passphrase"
                )
                error?.let { message ->
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = message,
                        style = LatticeType.Caption,
                        color = LatticeColors.Danger
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    when {
                        passphrase.length < 8 -> {
                            error = "PASSPHRASE MUST BE AT LEAST 8 CHARACTERS"
                        }
                        utf8ByteLengthZeroing(passphrase) >
                            LatticeBackupEnvelope.MAX_PASSPHRASE_BYTES -> {
                            error = "PASSPHRASE IS TOO LONG"
                        }
                        passphrase != confirmation -> {
                            error = "PASSPHRASES DO NOT MATCH"
                        }
                        else -> {
                            val chosen = passphrase
                            passphrase = ""
                            confirmation = ""
                            error = null
                            onConfirm(chosen)
                        }
                    }
                }
            ) {
                Text("Choose save location", color = LatticeColors.Amber)
            }
        },
        dismissButton = {
            TextButton(onClick = { close() }) {
                Text("Cancel", color = LatticeColors.TextSecondary)
            }
        }
    )
}

/**
 * Explicit confirmation before restoring a backup. Encrypted v2 files need
 * their passphrase; legacy v2.4.0 JSON files are shown a plaintext warning.
 * The caller owns [busy] and [error] so a failed passphrase can be retried
 * without losing the dialog.
 */
@Composable
fun BackupRestoreDialog(
    plan: LatticeRestorePlan,
    busy: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onConfirm: (passphrase: String) -> Unit
) {
    val encrypted = plan.kind == LatticeBackupFileKind.ENCRYPTED_V2
    var passphrase by remember(plan.uri, plan.kind) { mutableStateOf("") }
    var localError by remember(plan.uri, plan.kind) { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = LatticeColors.SurfaceHigh,
        titleContentColor = LatticeColors.TextPrimary,
        textContentColor = LatticeColors.TextSecondary,
        title = {
            Text(
                if (encrypted) "Restore encrypted backup" else "Import Lattice v2.4.0 backup",
                style = LatticeType.Title
            )
        },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                if (encrypted) {
                    Text(
                        "Enter the passphrase chosen when this backup was created. The file " +
                            "is authenticated before anything is applied; a wrong passphrase " +
                            "or damaged file is rejected.",
                        style = LatticeType.BodySecondary
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    SecretField(
                        value = passphrase,
                        onValueChange = {
                            passphrase = it
                            localError = null
                        },
                        placeholder = "Backup passphrase"
                    )
                } else {
                    Text(
                        "This is an old unencrypted JSON backup from Lattice v2.4.0. The " +
                            "file is plaintext and can contain messages, profile details, " +
                            "groups and media. It imports at most the latest 500 direct " +
                            "messages into the encrypted SQLCipher database.",
                        style = LatticeType.BodySecondary
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "Legacy backups do not contain your peer list, trust/verification " +
                            "state, provisioned peers or queued bundles, and they cannot " +
                            "restore anything beyond those 500 messages.",
                        style = LatticeType.Caption,
                        color = LatticeColors.Amber
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    "Restoring replaces your local profile, groups, group messages, " +
                        "thread pin/clear/delete metadata and reactions with the backup's " +
                        "content. Messages and peers are merged without duplicates and " +
                        "trust never moves backwards. Your identity is not changed. " +
                        "This cannot be undone.",
                    style = LatticeType.Caption,
                    color = LatticeColors.TextSecondary
                )
                val shownError = localError ?: error
                if (!shownError.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = shownError,
                        style = LatticeType.Caption,
                        color = LatticeColors.Danger
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    if (busy) return@TextButton
                    if (encrypted && passphrase.isEmpty()) {
                        localError = "Enter the backup passphrase"
                    } else {
                        localError = null
                        onConfirm(passphrase)
                    }
                }
            ) {
                Text(
                    if (busy) "Restoring…" else if (encrypted) "Restore backup" else "Import plaintext backup",
                    color = if (encrypted) LatticeColors.Cyan else LatticeColors.Amber
                )
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = { onDismiss() }) {
                Text("Cancel", color = LatticeColors.TextSecondary)
            }
        }
    )
}
