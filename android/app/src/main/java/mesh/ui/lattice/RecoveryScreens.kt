package mesh.ui.lattice

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Blocking startup screen for an identity restore that was interrupted by
 * process death during wipe, rebuild, or migration-marker persistence. It
 * never generates a replacement identity or wipes data automatically.
 */
@Composable
internal fun IdentityRecoveryScreen(
    progress: IdentityRestoreProgress,
    currentIdentityHex: String?,
    onRestoreIdentity: (edSeed: ByteArray, xSeed: ByteArray) -> Boolean,
    onContinueRestored: () -> Boolean,
    modifier: Modifier = Modifier
) {
    val haptics = rememberLatticeHaptics()
    var showIdentityDialog by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val restored = progress.stage == IdentityRestoreStage.RESTORED

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(LatticeColors.Canvas)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 18.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(LatticeShapes.CardSmall)
                    .background(LatticeColors.SurfaceHigh),
                contentAlignment = Alignment.Center
            ) {
                LatticeIcon(
                    glyph = LatticeGlyph.KEY,
                    contentDescription = null,
                    tint = LatticeColors.Cyan,
                    gradient = false,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Text(
                    text = "Identity restore interrupted",
                    style = LatticeType.Display.copy(fontSize = 24.sp, lineHeight = 28.sp),
                    color = LatticeColors.TextPrimary
                )
                Spacer(modifier = Modifier.height(3.dp))
                MonoLabel("RECOVERY REQUIRED")
            }
        }
        Spacer(modifier = Modifier.height(14.dp))
        HairlineDivider()
        Spacer(modifier = Modifier.height(16.dp))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(LatticeShapes.Card)
                .background(LatticeColors.Panel)
                .border(1.dp, LatticeColors.Amber.copy(alpha = 0.45f), LatticeShapes.Card)
                .padding(14.dp)
        ) {
            Text(
                text = if (restored) {
                    "Your identity was restored, but Lattice did not finish recording the " +
                        "completion step before the app stopped. Your restored identity is " +
                        "still in protected storage. Continue to finish setup without wiping " +
                        "anything again."
                } else {
                    "A previous identity restore stopped during its local wipe or rebuild. " +
                        "Local data from the previous identity may already have been wiped. " +
                        "Lattice has not generated a replacement identity and will not wipe " +
                        "anything else until you choose how to continue."
                },
                style = LatticeType.BodySecondary,
                color = LatticeColors.TextSecondary
            )
            if (!restored) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = "Enter the same recovery code again to finish restoring your " +
                        "identity. This is safe from the interrupted point; identity restore " +
                        "must finish before any data backup can be restored.",
                    style = LatticeType.Caption,
                    color = LatticeColors.TextSecondary
                )
            }
            if (!error.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = error.orEmpty(),
                    style = LatticeType.Caption,
                    color = LatticeColors.Danger
                )
            }
            Spacer(modifier = Modifier.height(14.dp))
            if (restored) {
                LatticePrimaryButton(
                    label = "Continue",
                    glyph = LatticeGlyph.CHECK,
                    onClick = {
                        error = null
                        if (onContinueRestored()) {
                            haptics.doubleSoftTap()
                        } else {
                            error = "Could not resume the restored identity. Enter the " +
                                "recovery code again to rebuild it."
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
            }
            LatticePrimaryButton(
                label = "Enter recovery code",
                glyph = LatticeGlyph.KEY,
                onClick = {
                    haptics.softTap()
                    error = null
                    showIdentityDialog = true
                },
                modifier = Modifier.fillMaxWidth()
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "Data backups are tied to your identity. Restore identity first, then " +
                "restore your data backup from the migration or Settings screen.",
            style = LatticeType.Caption,
            color = LatticeColors.TextTertiary
        )
    }

    if (showIdentityDialog) {
        IdentityRestoreDialog(
            currentFingerprintHex = currentIdentityHex,
            onDismiss = { showIdentityDialog = false },
            onRestore = { edSeed, xSeed ->
                error = null
                onRestoreIdentity(edSeed, xSeed)
            },
            onRestored = {
                showIdentityDialog = false
                haptics.doubleSoftTap()
            },
            title = if (restored) "Restore identity again" else "Finish identity restore",
            extraGuidance = if (restored) {
                "Continuing is preferred. Entering a recovery code replaces the current " +
                    "local state again and restores the identity from that code."
            } else {
                "Local state may be partially wiped from the interrupted operation. " +
                    "Restoring the same identity code is safe and completes the wipe/rebuild."
            }
        )
    }
}

/**
 * Startup prompt shown when a previous backup restore did not finish applying
 * metadata. The original content URI grant does not survive process death, so
 * the safe action is to choose the same backup file again and retry.
 */
@Composable
internal fun RestoreIncompleteDialog(
    progress: RestoreProgress,
    onRetry: () -> Unit,
    onNotNow: () -> Unit
) {
    val detail = when (progress.stage) {
        RestoreProgressStage.SNAPSHOT_PENDING ->
            "The previous backup restore stopped before messages finished importing. " +
                "The database transaction was not completed."
        RestoreProgressStage.SNAPSHOT_COMMITTED ->
            "Messages from the previous backup were imported, but profile, groups, " +
                "media or other metadata were not finished."
        RestoreProgressStage.METADATA_APPLYING ->
            "Messages were imported, but restoring profile, groups, media or metadata " +
                "stopped partway and may be incomplete."
    }
    AlertDialog(
        onDismissRequest = onNotNow,
        containerColor = LatticeColors.SurfaceHigh,
        titleContentColor = LatticeColors.TextPrimary,
        textContentColor = LatticeColors.TextSecondary,
        title = { Text("Restore incomplete", style = LatticeType.Title) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = detail,
                    style = LatticeType.BodySecondary
                )
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = "Choose the same backup file again to retry safely. Message " +
                        "import is idempotent and will not create duplicates; file and " +
                        "preference restoration is repeated idempotently. Restoring " +
                        "another backup will first replace the incomplete state with that " +
                        "backup's content.",
                    style = LatticeType.Caption,
                    color = LatticeColors.TextSecondary
                )
                if (progress.legacy) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "The interrupted restore was an old v2.4.0 JSON import.",
                        style = LatticeType.Caption,
                        color = LatticeColors.Amber
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onRetry) {
                Text("Choose backup file", color = LatticeColors.Cyan)
            }
        },
        dismissButton = {
            TextButton(onClick = onNotNow) {
                Text("Not now", color = LatticeColors.TextSecondary)
            }
        }
    )
}

/**
 * Blocking screen for a corrupt recovery journal.
 *
 * This screen is shown when the identity restore or metadata restore journal
 * exists but cannot be read/decoded. It never generates a replacement identity,
 * clears the journal, or wipes data automatically; the only action is to
 * re-read the journal and remain blocked while it is still corrupt.
 */
@Composable
internal fun CorruptJournalRecoveryScreen(
    journalType: String,
    reason: String,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    val haptics = rememberLatticeHaptics()
    val identityJournal = journalType == "identity"

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(LatticeColors.Canvas)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 18.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(LatticeShapes.CardSmall)
                    .background(LatticeColors.SurfaceHigh),
                contentAlignment = Alignment.Center
            ) {
                LatticeIcon(
                    glyph = LatticeGlyph.ERROR,
                    contentDescription = null,
                    tint = LatticeColors.Danger,
                    gradient = false,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Text(
                    text = "Recovery journal damaged",
                    style = LatticeType.Display.copy(fontSize = 24.sp, lineHeight = 28.sp),
                    color = LatticeColors.TextPrimary
                )
                Spacer(modifier = Modifier.height(3.dp))
                MonoLabel("RECOVERY BLOCKED")
            }
        }
        Spacer(modifier = Modifier.height(14.dp))
        HairlineDivider()
        Spacer(modifier = Modifier.height(16.dp))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(LatticeShapes.Card)
                .background(LatticeColors.Panel)
                .border(1.dp, LatticeColors.Danger.copy(alpha = 0.45f), LatticeShapes.Card)
                .padding(14.dp)
        ) {
            Text(
                text = if (identityJournal) {
                    "The identity recovery journal could not be read. Automatic " +
                        "recovery is blocked so Lattice cannot generate a new identity " +
                        "or wipe existing data while the journal state is unknown."
                } else {
                    "The backup restore progress journal could not be read. Automatic " +
                        "recovery is blocked so Lattice cannot resume or overwrite data " +
                        "from an uncertain restore state."
                },
                style = LatticeType.BodySecondary,
                color = LatticeColors.TextSecondary
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "Technical detail: $reason",
                style = LatticeType.MonoLabel.copy(fontSize = 11.sp),
                color = LatticeColors.TextTertiary
            )
            Spacer(modifier = Modifier.height(14.dp))
            LatticePrimaryButton(
                label = if (identityJournal) {
                    "Retry identity recovery"
                } else {
                    "Retry restore recovery"
                },
                glyph = LatticeGlyph.REFRESH,
                onClick = {
                    haptics.softTap()
                    onRetry()
                },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "Retry only re-reads the journal. Lattice will not clear the " +
                    "journal, create a fresh identity, or wipe existing data automatically. " +
                    "MESSAGING IS PAUSED UNTIL THE JOURNAL CAN BE READ.",
                style = LatticeType.Caption,
                color = LatticeColors.TextTertiary
            )
        }
    }
}
