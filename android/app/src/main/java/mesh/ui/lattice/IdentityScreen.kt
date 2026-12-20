package mesh.ui.lattice

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.NoEncryption
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import mesh.transport.PeerInfo
import mesh.ui.QR_PREFIX
import mesh.ui.bytesToHex
import mesh.ui.generateQrCode
import mesh.ui.shortVerificationCode

/**
 * Screen 4 — Identity & Keys.
 *
 * The offline trust authority: your own Ed25519 identity QR, the key material
 * model, every known peer's safety number and trust level, plus guarded
 * rotation/backup actions. Nothing here touches the network.
 */
@Composable
fun IdentityScreen(
    ourEd: ByteArray,
    peers: List<PeerInfo>,
    safetyOf: (ByteArray) -> ByteArray,
    onBack: () -> Unit,
    onVerify: (PeerInfo) -> Unit,
    onRevoke: (PeerInfo) -> Unit,
    onReset: () -> Boolean,
    recoveryCode: (String) -> String?,
    onRestore: (String, String) -> Boolean,
    onNotice: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val haptics = rememberLatticeHaptics()
    var confirmReset by remember { mutableStateOf(false) }
    var showBackup by remember { mutableStateOf(false) }
    var backupPassphrase by remember { mutableStateOf("") }
    var backupConfirm by remember { mutableStateOf("") }
    var showRestore by remember { mutableStateOf(false) }
    var restoreCode by remember { mutableStateOf("") }
    var restorePassphrase by remember { mutableStateOf("") }
    var dragAccum by remember { mutableStateOf(0f) }

    val ourHex = remember(ourEd) { bytesToHex(ourEd) }
    val qrText = "$QR_PREFIX$ourHex"
    val qrBitmap = remember(ourHex) {
        if (ourEd.size == 32) {
            runCatching { generateQrCode(qrText, 640).asImageBitmap() }.getOrNull()
        } else {
            null
        }
    }
    val groupedFingerprint = remember(ourHex) {
        ourHex.uppercase().chunked(16).joinToString("\n")
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(LatticeColors.Canvas)
    ) {
        // Header — drag down to dismiss.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .pointerInput(Unit) {
                    detectVerticalDragGestures(
                        onDragStart = { dragAccum = 0f },
                        onDragEnd = {
                            if (dragAccum > 96.dp.toPx()) onBack()
                            dragAccum = 0f
                        },
                        onVerticalDrag = { change, amount ->
                            change.consume()
                            dragAccum = (dragAccum + amount).coerceAtLeast(0f)
                        }
                    )
                }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(LatticeColors.SurfaceMid)
                    .clickable { onBack() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.ArrowBack,
                    contentDescription = "Back",
                    tint = LatticeColors.TextSecondary,
                    modifier = Modifier.size(17.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = "Identity & Keys", style = LatticeType.Header)
                    Spacer(modifier = Modifier.width(8.dp))
                    AccentChip(text = "Offline", color = LatticeColors.Purple)
                }
                Spacer(modifier = Modifier.height(3.dp))
                MonoLabel("Ed25519 signing • X25519 agreement")
            }
        }
        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(LatticeColors.Border))

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 30.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "self") {
                SelfIdentityCard(
                    fingerprint = groupedFingerprint,
                    short = ourHex.take(8).uppercase(),
                    qr = qrBitmap,
                    onCopy = {
                        haptics.softTap()
                        clipboard.setText(AnnotatedString(qrText))
                        onNotice("IDENTITY QR COPIED")
                    },
                    onBackup = {
                        haptics.softTap()
                        backupPassphrase = ""
                        backupConfirm = ""
                        showBackup = true
                    },
                    onRestoreClick = {
                        haptics.softTap()
                        showRestore = true
                    }
                )
            }

            item(key = "model") { KeyModelCard() }

            item(key = "trust-header") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    MonoLabel("Trusted peers")
                    Spacer(modifier = Modifier.weight(1f))
                    Text(
                        text = "${peers.count { it.trustLevel >= 2 }}/${peers.size} verified",
                        style = LatticeType.MonoMetric,
                        color = LatticeColors.TextTertiary
                    )
                }
            }

            if (peers.isEmpty()) {
                item(key = "trust-empty") { TrustEmptyState() }
            } else {
                items(
                    items = peers,
                    key = { bytesToHex(it.peerEd) }
                ) { peer ->
                    PeerTrustRow(
                        peer = peer,
                        safety = safetyOf(peer.peerEd),
                        onVerify = {
                            haptics.doubleSoftTap()
                            onVerify(peer)
                        },
                        onRevoke = {
                            haptics.softTap()
                            onRevoke(peer)
                        }
                    )
                }
            }

            item(key = "reset") {
                DangerCard(onReset = { confirmReset = true })
            }
        }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            containerColor = LatticeColors.SurfaceHigh,
            titleContentColor = LatticeColors.TextPrimary,
            textContentColor = LatticeColors.TextSecondary,
            title = { Text("Reset this identity?", style = LatticeType.Title) },
            text = {
                Text(
                    "This generates a new Ed25519/X25519 pair and wipes all local " +
                        "peers, verification state and queued bundles. Contacts must " +
                        "re-verify you afterwards.",
                    style = LatticeType.BodySecondary
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmReset = false
                    haptics.doubleSoftTap()
                    val ok = onReset()
                    onNotice(if (ok) "IDENTITY ROTATED • NEW KEY PAIR" else "RESET FAILED")
                }) {
                    Text("Reset", color = LatticeColors.Danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) {
                    Text("Cancel", color = LatticeColors.TextSecondary)
                }
            }
        )
    }

    if (showBackup) {
        AlertDialog(
            onDismissRequest = {
                showBackup = false
                backupPassphrase = ""
                backupConfirm = ""
            },
            containerColor = LatticeColors.SurfaceHigh,
            titleContentColor = LatticeColors.TextPrimary,
            textContentColor = LatticeColors.TextSecondary,
            title = { Text("Encrypt backup keys", style = LatticeType.Title) },
            text = {
                Column {
                    Text(
                        "Choose a passphrase to encrypt your recovery code with " +
                            "PBKDF2-HMAC-SHA256 and AES-256-GCM. The encrypted code is " +
                            "copied to the clipboard; without the passphrase it cannot be " +
                            "restored. Treat both like private keys.",
                        style = LatticeType.BodySecondary
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    SecretField(
                        value = backupPassphrase,
                        onValueChange = { backupPassphrase = it },
                        placeholder = "Passphrase (at least 8 characters)"
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    SecretField(
                        value = backupConfirm,
                        onValueChange = { backupConfirm = it },
                        placeholder = "Confirm passphrase"
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    haptics.doubleSoftTap()
                    when {
                        backupPassphrase.length < 8 -> {
                            onNotice("PASSPHRASE MUST BE AT LEAST 8 CHARACTERS")
                        }
                        backupPassphrase != backupConfirm -> {
                            onNotice("PASSPHRASES DO NOT MATCH")
                        }
                        else -> {
                            val code = recoveryCode(backupPassphrase)
                            if (code == null) {
                                onNotice("IDENTITY NOT READY")
                            } else {
                                copySensitiveText(context, "Lattice recovery code", code)
                                showBackup = false
                                backupPassphrase = ""
                                backupConfirm = ""
                                onNotice("ENCRYPTED RECOVERY CODE COPIED — TREAT IT LIKE A PRIVATE KEY")
                            }
                        }
                    }
                }) {
                    Text("Copy encrypted code", color = LatticeColors.Amber)
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showBackup = false
                    backupPassphrase = ""
                    backupConfirm = ""
                }) {
                    Text("Cancel", color = LatticeColors.TextSecondary)
                }
            }
        )
    }

    if (showRestore) {
        AlertDialog(
            onDismissRequest = { showRestore = false },
            containerColor = LatticeColors.SurfaceHigh,
            titleContentColor = LatticeColors.TextPrimary,
            textContentColor = LatticeColors.TextSecondary,
            title = { Text("Restore identity?", style = LatticeType.Title) },
            text = {
                Column {
                    Text(
                        "Paste a recovery code copied from an earlier Backup keys action. " +
                            "Codes from older builds may start with lattice-key:v1: and need no " +
                            "passphrase; encrypted lattice-key:v2: codes need the passphrase used " +
                            "when they were created. Restoring replaces the current identity and " +
                            "wipes all local peers, verification state and queued bundles; " +
                            "contacts must re-verify the restored key.",
                        style = LatticeType.BodySecondary
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(LatticeShapes.CardSmall)
                            .background(LatticeColors.SurfaceLow)
                            .padding(horizontal = 10.dp, vertical = 8.dp)
                    ) {
                        BasicTextField(
                            value = restoreCode,
                            onValueChange = { restoreCode = it },
                            singleLine = false,
                            maxLines = 4,
                            textStyle = LatticeType.MonoMetric.copy(
                                color = LatticeColors.TextPrimary,
                                fontFamily = FontFamily.Monospace
                            ),
                            cursorBrush = SolidColor(LatticeColors.Cyan),
                            modifier = Modifier.fillMaxWidth(),
                            decorationBox = { innerTextField ->
                                if (restoreCode.isEmpty()) {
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
                        value = restorePassphrase,
                        onValueChange = { restorePassphrase = it },
                        placeholder = "Passphrase (encrypted v2 codes only)"
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    haptics.doubleSoftTap()
                    val ok = onRestore(restoreCode, restorePassphrase)
                    if (ok) {
                        showRestore = false
                        restoreCode = ""
                        restorePassphrase = ""
                        onNotice("IDENTITY RESTORED — LOCAL DATA WIPED")
                    } else {
                        onNotice("INVALID CODE / PASSPHRASE OR RESTORE FAILED")
                    }
                }) {
                    Text("Restore", color = LatticeColors.Cyan)
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showRestore = false
                    restorePassphrase = ""
                }) {
                    Text("Cancel", color = LatticeColors.TextSecondary)
                }
            }
        )
    }
}

// ---------------------------------------------------------------------------
//  Self identity
// ---------------------------------------------------------------------------

/** Masked single-line field for backup/restore passphrases. */
@Composable
private fun SecretField(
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

/**
 * Copy a recovery code with the sensitive-content flag on Android 13+ so the
 * system clipboard preview does not display the key material.
 */
private fun copySensitiveText(context: Context, label: String, text: String) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        ?: return
    val clip = ClipData.newPlainText(label, text)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = android.os.PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    manager.setPrimaryClip(clip)
}

@Composable
private fun SelfIdentityCard(
    fingerprint: String,
    short: String,
    qr: androidx.compose.ui.graphics.ImageBitmap?,
    onCopy: () -> Unit,
    onBackup: () -> Unit,
    onRestoreClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .latticeSurface(shape = LatticeShapes.Card)
            .padding(14.dp)
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Box(
                modifier = Modifier
                    .clip(LatticeShapes.CardSmall)
                    .background(Color.White)
                    .padding(7.dp)
            ) {
                if (qr != null) {
                    Image(
                        bitmap = qr,
                        contentDescription = "Your identity QR code",
                        modifier = Modifier.size(116.dp)
                    )
                } else {
                    Box(modifier = Modifier.size(116.dp))
                }
            }
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                MonoLabel("This device")
                Spacer(modifier = Modifier.height(4.dp))
                Text(text = short, style = LatticeType.MonoLarge, color = LatticeColors.Cyan)
                Spacer(modifier = Modifier.height(2.dp))
                MonoLabel("Ed25519 fingerprint")
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = fingerprint,
                    style = LatticeType.MonoMetric.copy(fontFamily = FontFamily.Monospace),
                    color = LatticeColors.TextSecondary,
                    lineHeight = 15.sp
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Default.Lock,
                contentDescription = null,
                tint = LatticeColors.TextTertiary,
                modifier = Modifier.size(13.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = "Identity keys are protected by Android Keystore (hardware-backed where available). Backup keys encrypts the recovery code with your passphrase and copies it to the clipboard.",
                style = LatticeType.BodySecondary,
                color = LatticeColors.TextTertiary
            )
        }

        Spacer(modifier = Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton(
                label = "Copy QR",
                icon = {
                    Icon(
                        Icons.Default.ContentCopy,
                        null,
                        tint = LatticeColors.Cyan,
                        modifier = Modifier.size(13.dp)
                    )
                },
                color = LatticeColors.Cyan,
                modifier = Modifier.weight(1f),
                onClick = onCopy
            )
            PillButton(
                label = "Backup keys",
                icon = {
                    Icon(
                        Icons.Default.Key,
                        null,
                        tint = LatticeColors.Amber,
                        modifier = Modifier.size(13.dp)
                    )
                },
                color = LatticeColors.Amber,
                modifier = Modifier.weight(1f),
                onClick = onBackup
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        PillButton(
            label = "Restore keys",
            icon = {
                Icon(
                    Icons.Default.Restore,
                    null,
                    tint = LatticeColors.Cyan,
                    modifier = Modifier.size(13.dp)
                )
            },
            color = LatticeColors.Cyan,
            modifier = Modifier.fillMaxWidth(),
            onClick = onRestoreClick
        )
    }
}

// ---------------------------------------------------------------------------
//  Key model explainer
// ---------------------------------------------------------------------------

@Composable
private fun KeyModelCard() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .latticeSurface(shape = LatticeShapes.Card)
            .padding(14.dp)
    ) {
        MonoLabel("Key model")
        Spacer(modifier = Modifier.height(9.dp))
        KeyRow(
            letter = "ED",
            title = "Ed25519",
            detail = "Signs presence beacons and messages. Your public key is your address.",
            tone = LatticeColors.Cyan
        )
        Spacer(modifier = Modifier.height(10.dp))
        KeyRow(
            letter = "X",
            title = "X25519",
            detail = "Derives the shared secret for end-to-end payload encryption.",
            tone = LatticeColors.Purple
        )
        Spacer(modifier = Modifier.height(10.dp))
        KeyRow(
            letter = "SN",
            title = "Safety number",
            detail = "BLAKE3 of both keys, 60 bits. Compare it in person or scan the QR.",
            tone = LatticeColors.Amber
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "The database is encrypted at rest with SQLCipher; identity private seeds are wrapped by Android Keystore. " +
                "There is no forward secrecy or group key ratchet yet, so a " +
                "stolen identity key can decrypt old captured payloads and impersonate this device. " +
                "Rotate the identity if a device may be compromised.",
            style = LatticeType.Caption,
            color = LatticeColors.TextTertiary
        )
    }
}

@Composable
private fun KeyRow(letter: String, title: String, detail: String, tone: Color) {
    Row(verticalAlignment = Alignment.Top) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(LatticeShapes.CardSmall)
                .background(tone.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = letter,
                style = LatticeType.MonoLabel.copy(fontSize = 9.sp),
                color = tone
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = LatticeType.Title)
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = detail,
                style = LatticeType.BodySecondary,
                color = LatticeColors.TextSecondary
            )
        }
    }
}

// ---------------------------------------------------------------------------
//  Peer trust
// ---------------------------------------------------------------------------

@Composable
private fun PeerTrustRow(
    peer: PeerInfo,
    safety: ByteArray,
    onVerify: () -> Unit,
    onRevoke: () -> Unit
) {
    val verified = peer.trustLevel >= 2
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .latticeSurface(
                shape = LatticeShapes.Card,
                borderColor = if (verified) {
                    LatticeColors.Cyan.copy(alpha = 0.22f)
                } else {
                    LatticeColors.Border
                }
            )
            .padding(13.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = peer.nickname,
                        style = LatticeType.Title,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.width(7.dp))
                    AccentChip(
                        text = if (verified) "Verified" else "Tofu",
                        color = if (verified) LatticeColors.Cyan else LatticeColors.Amber
                    )
                }
                Spacer(modifier = Modifier.height(3.dp))
                MonoLabel("Seen ${formatRelativeTime(peer.lastSeenAt)} • ${hexShort(peer.peerEd, 12)}")
            }
            Spacer(modifier = Modifier.width(10.dp))
            PillButton(
                label = if (verified) "Revoke" else "Verify",
                icon = {
                    Icon(
                        imageVector = if (verified) Icons.Default.NoEncryption else Icons.Default.VerifiedUser,
                        contentDescription = null,
                        tint = if (verified) LatticeColors.TextTertiary else LatticeColors.Cyan,
                        modifier = Modifier.size(13.dp)
                    )
                },
                color = if (verified) LatticeColors.TextSecondary else LatticeColors.Cyan,
                onClick = if (verified) onRevoke else onVerify
            )
        }

        Spacer(modifier = Modifier.height(11.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            MetricCell(
                label = "Safety number",
                value = shortVerificationCode(safety),
                valueColor = if (verified) LatticeColors.Cyan else LatticeColors.TextPrimary
            )
            Spacer(modifier = Modifier.width(22.dp))
            MetricCell(
                label = "X25519",
                value = hexShort(peer.peerX, 12),
                valueColor = LatticeColors.TextSecondary
            )
        }
    }
}

@Composable
private fun TrustEmptyState() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .latticeSurface(shape = LatticeShapes.Card)
            .padding(horizontal = 16.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = Icons.Default.VerifiedUser,
            contentDescription = null,
            tint = LatticeColors.Purple,
            modifier = Modifier.size(26.dp)
        )
        Spacer(modifier = Modifier.height(9.dp))
        Text(text = "No peers yet", style = LatticeType.Title)
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "The first key a node presents is trusted on first use (TOFU). " +
                "Compare the safety number here to upgrade it.",
            style = LatticeType.BodySecondary,
            color = LatticeColors.TextTertiary
        )
    }
}

// ---------------------------------------------------------------------------
//  Danger zone
// ---------------------------------------------------------------------------

@Composable
private fun DangerCard(onReset: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .latticeSurface(
                shape = LatticeShapes.Card,
                borderColor = LatticeColors.Danger.copy(alpha = 0.20f)
            )
            .padding(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Default.DeleteForever,
                contentDescription = null,
                tint = LatticeColors.Danger,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "Rotate identity",
                style = LatticeType.Title,
                color = LatticeColors.Danger
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "Generates a fresh key pair and clears peers, trust and queued " +
                "bundles. Only do this if the device is lost or compromised.",
            style = LatticeType.BodySecondary,
            color = LatticeColors.TextSecondary
        )
        Spacer(modifier = Modifier.height(12.dp))
        PillButton(
            label = "Reset identity",
            icon = {
                Icon(
                    Icons.Default.DeleteForever,
                    null,
                    tint = LatticeColors.Danger,
                    modifier = Modifier.size(13.dp)
                )
            },
            color = LatticeColors.Danger,
            modifier = Modifier.fillMaxWidth(),
            onClick = onReset
        )
    }
}

// ---------------------------------------------------------------------------
//  Local pill button
// ---------------------------------------------------------------------------

@Composable
private fun PillButton(
    label: String,
    icon: @Composable () -> Unit,
    color: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Row(
        modifier = modifier
            .clip(LatticeShapes.Chip)
            .background(color.copy(alpha = 0.10f))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        icon()
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = label.uppercase(),
            style = LatticeType.MonoLabel.copy(letterSpacing = 0.6.sp),
            color = color,
            maxLines = 1
        )
    }
}
