package mesh.ui.lattice

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mesh.transport.MeshNodeWrapper

/**
 * Candidate identity decoded from a recovery code. The seed arrays live only
 * in memory while the confirmation dialog is open and are zeroed on cancel,
 * confirmation, failure or composable disposal. Only public fingerprints are
 * ever displayed.
 */
internal class RestoredIdentityPreview(
    val edSeed: ByteArray,
    val xSeed: ByteArray,
    val edPublicHex: String,
    val groupedFingerprint: String,
    val latticeUserId: String
) {
    fun clear() {
        edSeed.fill(0)
        xSeed.fill(0)
    }
}

internal sealed interface RecoveryPreviewOutcome {
    data class Ready(val preview: RestoredIdentityPreview) : RecoveryPreviewOutcome
    data class Error(val message: String) : RecoveryPreviewOutcome
}

/**
 * Decode a v1 or v2 recovery code and derive the matching public keys with the
 * same native identity constructor used to open the node. This must succeed
 * before the user is shown a fingerprint and asked to confirm a destructive
 * identity replacement.
 */
internal fun verifyRecoveryIdentity(code: String, passphrase: String): RecoveryPreviewOutcome {
    val trimmed = code.trim()
    if (trimmed.isEmpty()) {
        return RecoveryPreviewOutcome.Error("Paste a recovery code")
    }
    val normalized = trimmed.filterNot { it.isWhitespace() }
    if (!normalized.startsWith(RecoveryCode.PREFIX) &&
        !normalized.startsWith(RecoveryCode.PREFIX_V2)
    ) {
        return RecoveryPreviewOutcome.Error("Not a Lattice recovery code")
    }
    if (RecoveryCode.isEncrypted(trimmed) && passphrase.isEmpty()) {
        return RecoveryPreviewOutcome.Error(
            "Enter the passphrase for this encrypted recovery code"
        )
    }
    val seeds = RecoveryCode.parse(trimmed, passphrase.ifEmpty { null })
        ?: return RecoveryPreviewOutcome.Error("Invalid code or wrong passphrase")
    return try {
        val public = MeshNodeWrapper.derivePublicKeys(seeds.first, seeds.second)
        val ed = public?.first
        if (ed == null || ed.size != 32 || ed.all { it == 0.toByte() }) {
            seeds.first.fill(0)
            seeds.second.fill(0)
            RecoveryPreviewOutcome.Error("Could not verify this recovery code")
        } else {
            val hex = ed.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            RecoveryPreviewOutcome.Ready(
                RestoredIdentityPreview(
                    edSeed = seeds.first,
                    xSeed = seeds.second,
                    edPublicHex = hex,
                    groupedFingerprint = hex.uppercase().chunked(16).joinToString("\n"),
                    latticeUserId = LatticeUserId.of(ed)
                )
            )
        }
    } catch (_: Throwable) {
        seeds.first.fill(0)
        seeds.second.fill(0)
        RecoveryPreviewOutcome.Error("Could not verify this recovery code")
    }
}

/**
 * Two-step identity restore: verify code -> show fingerprint -> explicit
 * overwrite confirmation. [onRestore] must pass `confirmedReplace = true` to
 * the service only after the user presses the final confirmation button.
 */
@Composable
internal fun IdentityRestoreDialog(
    currentFingerprintHex: String?,
    onDismiss: () -> Unit,
    onRestore: (edSeed: ByteArray, xSeed: ByteArray) -> Boolean,
    onRestored: () -> Unit,
    title: String = "Restore identity",
    extraGuidance: String? = null
) {
    val scope = rememberCoroutineScope()
    var code by remember { mutableStateOf("") }
    var passphrase by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<RestoredIdentityPreview?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun clearPreview() {
        preview?.clear()
        preview = null
    }

    fun closeAll() {
        clearPreview()
        code = ""
        passphrase = ""
        error = null
        busy = false
        onDismiss()
    }

    DisposableEffect(Unit) {
        onDispose {
            preview?.clear()
            preview = null
        }
    }

    val current = preview
    if (current == null) {
        AlertDialog(
            onDismissRequest = { if (!busy) closeAll() },
            containerColor = LatticeColors.SurfaceHigh,
            titleContentColor = LatticeColors.TextPrimary,
            textContentColor = LatticeColors.TextSecondary,
            title = { Text(title, style = LatticeType.Title) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        "Paste a recovery code copied from an earlier Backup keys action. " +
                            "Legacy lattice-key:v1: codes need no passphrase; encrypted " +
                            "lattice-key:v2: codes need the passphrase chosen when they were " +
                            "created. The code is checked locally and never leaves this device.",
                        style = LatticeType.BodySecondary
                    )
                    if (!extraGuidance.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = extraGuidance,
                            style = LatticeType.BodySecondary,
                            color = LatticeColors.Amber
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(LatticeShapes.CardSmall)
                            .background(LatticeColors.SurfaceLow)
                            .padding(horizontal = 10.dp, vertical = 8.dp)
                    ) {
                        BasicTextField(
                            value = code,
                            onValueChange = {
                                code = it
                                error = null
                            },
                            enabled = !busy,
                            singleLine = false,
                            maxLines = 4,
                            textStyle = LatticeType.MonoMetric.copy(
                                color = LatticeColors.TextPrimary,
                                fontFamily = FontFamily.Monospace
                            ),
                            cursorBrush = SolidColor(LatticeColors.Cyan),
                            modifier = Modifier.fillMaxWidth(),
                            decorationBox = { innerTextField ->
                                if (code.isEmpty()) {
                                    Text(
                                        text = "lattice-key:v1:... or lattice-key:v2:...",
                                        style = LatticeType.MonoMetric.copy(
                                            color = LatticeColors.TextTertiary,
                                            fontFamily = FontFamily.Monospace
                                        )
                                    )
                                }
                                innerTextField()
                            }
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    SecretField(
                        value = passphrase,
                        onValueChange = {
                            passphrase = it
                            error = null
                        },
                        placeholder = "Passphrase (encrypted v2 codes only)"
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
                    enabled = !busy,
                    onClick = {
                        if (busy) return@TextButton
                        val enteredCode = code
                        val enteredPassphrase = passphrase
                        busy = true
                        error = null
                        scope.launch {
                            val outcome = withContext(Dispatchers.Default) {
                                verifyRecoveryIdentity(enteredCode, enteredPassphrase)
                            }
                            busy = false
                            when (outcome) {
                                is RecoveryPreviewOutcome.Ready -> {
                                    clearPreview()
                                    preview = outcome.preview
                                    error = null
                                }
                                is RecoveryPreviewOutcome.Error -> {
                                    error = outcome.message
                                }
                            }
                        }
                    }
                ) {
                    Text(
                        if (busy) "Verifying…" else "Verify code",
                        color = LatticeColors.Cyan
                    )
                }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { closeAll() }) {
                    Text("Cancel", color = LatticeColors.TextSecondary)
                }
            }
        )
    } else {
        AlertDialog(
            onDismissRequest = { if (!busy) closeAll() },
            containerColor = LatticeColors.SurfaceHigh,
            titleContentColor = LatticeColors.TextPrimary,
            textContentColor = LatticeColors.TextSecondary,
            title = { Text("Confirm identity replacement", style = LatticeType.Title) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        "Check that the restored fingerprint below is the identity you " +
                            "expect. Restoring replaces this device's identity and permanently " +
                            "wipes local messages, groups, profile, peer trust, verification " +
                            "state and queued bundles. This cannot be undone.",
                        style = LatticeType.BodySecondary
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    if (!currentFingerprintHex.isNullOrBlank()) {
                        FingerprintBlock(
                            label = "CURRENT IDENTITY (WILL BE REPLACED)",
                            value = currentFingerprintHex.uppercase().chunked(16).joinToString("\n"),
                            tone = LatticeColors.TextSecondary
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                    }
                    FingerprintBlock(
                        label = "RESTORED IDENTITY",
                        value = current.groupedFingerprint,
                        tone = LatticeColors.Cyan
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = current.latticeUserId,
                        style = LatticeType.MonoMetric,
                        color = LatticeColors.TextSecondary
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        "Restore your data backup afterwards; identity restore does not " +
                            "restore messages by itself.",
                        style = LatticeType.Caption,
                        color = LatticeColors.Amber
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
                    enabled = !busy,
                    onClick = {
                        if (busy) return@TextButton
                        val candidate = preview ?: return@TextButton
                        busy = true
                        error = null
                        val ok = try {
                            onRestore(candidate.edSeed, candidate.xSeed)
                        } catch (t: Exception) {
                            val reason = t.message?.takeIf { it.isNotBlank() } ?: "unknown error"
                            error = "Restore failed: $reason. Local data may have been partially " +
                                "wiped; retry the restore or restart Lattice."
                            false
                        }
                        busy = false
                        if (ok) {
                            clearPreview()
                            code = ""
                            passphrase = ""
                            error = null
                            onDismiss()
                            onRestored()
                        } else if (error == null) {
                            error = "Identity restore did not finish. Local data from the " +
                                "previous identity may already have been wiped; retry the " +
                                "restore or restart Lattice."
                        }
                    }
                ) {
                    Text(
                        if (busy) "Restoring…" else "Replace identity",
                        color = LatticeColors.Danger
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        clearPreview()
                        error = null
                    }
                ) {
                    Text("Back", color = LatticeColors.TextSecondary)
                }
            }
        )
    }
}

@Composable
private fun FingerprintBlock(label: String, value: String, tone: androidx.compose.ui.graphics.Color) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(LatticeShapes.CardSmall)
            .background(LatticeColors.SurfaceLow)
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        MonoLabel(label)
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = value,
            style = LatticeType.MonoMetric.copy(fontFamily = FontFamily.Monospace),
            color = tone
        )
    }
}

/** Masked single-line field for backup/restore passphrases. */
@Composable
internal fun SecretField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(LatticeShapes.CardSmall)
            .background(LatticeColors.SurfaceLow)
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = LatticeType.MonoMetric.copy(
                color = LatticeColors.TextPrimary,
                fontFamily = FontFamily.Monospace
            ),
            visualTransformation = PasswordVisualTransformation(),
            cursorBrush = SolidColor(LatticeColors.Cyan),
            modifier = Modifier.fillMaxWidth(),
            decorationBox = { innerTextField ->
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = LatticeType.MonoMetric.copy(
                            color = LatticeColors.TextTertiary,
                            fontFamily = FontFamily.Monospace
                        )
                    )
                }
                innerTextField()
            }
        )
    }
}
