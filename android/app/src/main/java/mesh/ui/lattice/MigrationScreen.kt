package mesh.ui.lattice

import android.content.Context
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * First-launch clean-break guide for people upgrading from the debug-signed
 * v2.4.0 build to the production-signed v2.4.1 app.
 *
 * Android cannot update across unrelated signing keys, so the user must
 * export recovery material from v2.4.0, uninstall it manually and install the
 * production app themselves. This screen never uninstalls anything, never
 * auto-wipes data, and always restores identity before data so the backup
 * identity check can pass.
 */
@Composable
fun MigrationScreen(
    profileStore: LatticeProfileStore,
    currentIdentityHex: String?,
    onBack: () -> Unit,
    onRestoreIdentity: (edSeed: ByteArray, xSeed: ByteArray) -> Boolean,
    inspectBackup: (Uri) -> Result<LatticeBackupFileKind>,
    restoreBackup: (Uri, String) -> Result<LatticeBackupRestoreSummary>,
    onComplete: (LatticeProfile) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = rememberLatticeHaptics()
    // Persist across process death after the identity step: the wipe performed
    // by identity restore clears this marker on any later identity change, but
    // the marker is written again right after a successful restore.
    var identityRestored by rememberSaveable {
        mutableStateOf(migrationIdentityRestored(context))
    }
    // Load restore progress state using the new three-state outcome.
    var restoreProgressOutcome by remember {
        mutableStateOf(loadRestoreProgress(context))
    }

    fun markIdentityRestored(): Boolean {
        // Persist the migration marker before clearing the identity journal,
        // so process death between the two still leaves a recoverable state.
        val ok = completeIdentityRestoreTracking(
            tracker = IdentityRestoreTracker(PrefsIdentityRestoreStorage(context)),
            profileOnboarded = profileStore.load().onboarded,
            markMigrationIdentityRestored = { markMigrationIdentityRestored(context) }
        )
        if (ok) {
            identityRestored = true
        }
        return ok
    }

    fun clearMigrationMarker() {
        clearMigrationIdentityRestored(context)
    }

    var showIdentityDialog by remember { mutableStateOf(false) }
    var backupPlan by remember { mutableStateOf<LatticeRestorePlan?>(null) }
    var backupBusy by remember { mutableStateOf(false) }
    var backupError by remember { mutableStateOf<String?>(null) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }
    var restoredSummary by remember { mutableStateOf<LatticeBackupRestoreSummary?>(null) }

    val pickBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            statusIsError = false
            statusMessage = "Checking backup file…"
            val result = withContext(Dispatchers.IO) { inspectBackup(uri) }
            result.fold(
                onSuccess = { kind ->
                    when (kind) {
                        LatticeBackupFileKind.ENCRYPTED_V2,
                        LatticeBackupFileKind.LEGACY_PLAINTEXT_V1 -> {
                            statusMessage = null
                            backupError = null
                            backupPlan = LatticeRestorePlan(uri, kind)
                        }
                        LatticeBackupFileKind.UNKNOWN -> {
                            statusIsError = true
                            statusMessage = "That file is not a Lattice backup."
                        }
                    }
                },
                onFailure = { error ->
                    statusIsError = true
                    statusMessage = "Could not read that backup: ${error.message.orEmpty()}"
                }
            )
        }
    }

    BackHandler(
        enabled = restoreProgressOutcome !is JournalLoadOutcome.Corrupt &&
            restoredSummary == null && !showIdentityDialog && backupPlan == null && !backupBusy
    ) {
        onBack()
    }

    val corruptRestoreProgress = restoreProgressOutcome as? JournalLoadOutcome.Corrupt
    if (corruptRestoreProgress != null) {
        CorruptJournalRecoveryScreen(
            journalType = "metadata",
            reason = corruptRestoreProgress.reason,
            onRetry = {
                restoreProgressOutcome = loadRestoreProgress(context)
            }
        )
        return
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(LatticeColors.Canvas)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(LatticeShapes.CardSmall)
                    .clickable(enabled = !backupBusy && restoredSummary == null) {
                        haptics.softTap()
                        onBack()
                    },
                contentAlignment = Alignment.Center
            ) {
                LatticeIcon(
                    glyph = LatticeGlyph.BACK,
                    contentDescription = "Back",
                    tint = LatticeColors.TextPrimary,
                    gradient = false,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Upgrade from v2.4.0",
                    style = LatticeType.Display.copy(fontSize = 25.sp, lineHeight = 29.sp),
                    color = LatticeColors.TextPrimary
                )
                Spacer(modifier = Modifier.height(3.dp))
                MonoLabel("Clean break · production signing")
            }
        }
        HairlineDivider()

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            MigrationCard {
                MonoLabel("WHY THIS IS DIFFERENT")
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Lattice v2.4.0 was signed with a debug key. v2.4.1 is signed with " +
                        "the production key, so Android treats them as different apps and " +
                        "cannot update in place. Installing v2.4.1 requires manually removing " +
                        "v2.4.0, which deletes its local data. Lattice never uninstalls another " +
                        "app, wipes data or changes your system settings for you.",
                    style = LatticeType.BodySecondary,
                    color = LatticeColors.TextSecondary
                )
            }

            MigrationCard {
                Text(
                    text = "Before you uninstall v2.4.0",
                    style = LatticeType.Title,
                    color = LatticeColors.TextPrimary
                )
                Spacer(modifier = Modifier.height(9.dp))
                MigrationStep(
                    number = "1",
                    text = "In the old app open Settings → Identity & keys → Backup keys. " +
                        "Choose a passphrase and copy the encrypted recovery code off-device " +
                        "(password manager, printed copy or offline note). This is the only " +
                        "way to restore your identity."
                )
                Spacer(modifier = Modifier.height(9.dp))
                MigrationStep(
                    number = "2",
                    text = "In the old app open Settings → Back up data and save the JSON " +
                        "file off-device. Treat it as sensitive: v2.4.0 backups are " +
                        "unencrypted and hold at most the latest 500 direct messages plus " +
                        "profile, groups, reactions, thread metadata and media."
                )
                Spacer(modifier = Modifier.height(9.dp))
                MigrationStep(
                    number = "3",
                    text = "Uninstall Lattice v2.4.0 yourself, then install the " +
                        "production-signed v2.4.1 app."
                )
                Spacer(modifier = Modifier.height(9.dp))
                MigrationStep(
                    number = "4",
                    text = "Return to this screen. Restore your identity from the recovery " +
                        "code first, then restore your data backup file."
                )
            }

            MigrationCard {
                Text(
                    text = "What is preserved",
                    style = LatticeType.Title,
                    color = LatticeColors.TextPrimary
                )
                Spacer(modifier = Modifier.height(7.dp))
                MigrationBullet(
                    "New encrypted v2.4.1 backups: messages, conversations, peers, " +
                        "trust/verification, enrollment and provisioned peers, profile, " +
                        "peer profiles and avatars, groups, group messages, reactions, " +
                        "thread pin/clear/delete metadata and media."
                )
                Spacer(modifier = Modifier.height(6.dp))
                MigrationBullet(
                    "Old v2.4.0 JSON backups: profile and avatar, groups, group messages, " +
                        "reactions, thread metadata, media and up to 500 direct messages " +
                        "(imported into the encrypted SQLCipher database)."
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "What is not preserved",
                    style = LatticeType.Title,
                    color = LatticeColors.TextPrimary
                )
                Spacer(modifier = Modifier.height(7.dp))
                MigrationBullet(
                    "v2.4.0 backups omit the peer list, trust/verification state, " +
                        "enrollment, provisioned peers, queued bundles, transmission logs " +
                        "and messages older than the export limit. Contacts may need to be " +
                        "verified again on this device."
                )
                Spacer(modifier = Modifier.height(6.dp))
                MigrationBullet(
                    "No data backup contains identity private keys, queued relay/custody " +
                        "bundles, seen/dedupe state, active Bluetooth links, provisioning " +
                        "invites, pending grants, drafts, OS notifications or app settings. " +
                        "A forgotten backup passphrase cannot be recovered."
                )
            }

            if (restoredSummary != null) {
                val summary = restoredSummary!!
                MigrationCard(borderTone = LatticeColors.Presence) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        LatticeIcon(
                            glyph = LatticeGlyph.CHECK,
                            contentDescription = null,
                            tint = LatticeColors.Presence,
                            gradient = false,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Backup restored",
                            style = LatticeType.Title,
                            color = LatticeColors.TextPrimary
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = buildString {
                            append(summary.messageCount).append(" messages")
                            if (summary.skippedLegacyMessages > 0) {
                                append(" (").append(summary.skippedLegacyMessages)
                                    .append(" malformed skipped)")
                            }
                            append(" · ").append(summary.groups).append(" groups")
                            append(" · ").append(summary.mediaCount).append(" media files")
                            if (summary.legacy) append(" · legacy v2.4.0 import")
                        },
                        style = LatticeType.BodySecondary,
                        color = LatticeColors.TextSecondary
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    LatticePrimaryButton(
                        label = "Open Lattice",
                        glyph = LatticeGlyph.CHECK,
                        onClick = {
                            haptics.softTap()
                            clearMigrationMarker()
                            onComplete(profileStore.load())
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            } else {
                RestoreProgressContent(
                    restoreProgressOutcome = restoreProgressOutcome,
                    retryEnabled = identityRestored && !backupBusy,
                    onRetry = {
                        statusMessage = null
                        pickBackupLauncher.launch("*/*")
                    },
                    onRetryCorrupt = {
                        restoreProgressOutcome = loadRestoreProgress(context)
                    }
                )
            }

            MigrationCard(borderTone = LatticeColors.Cyan.copy(alpha = 0.35f)) {
                Text(
                    text = "Restore now",
                    style = LatticeType.Title,
                    color = LatticeColors.TextPrimary
                )
                Spacer(modifier = Modifier.height(10.dp))

                StepActionCard(
                    number = "1",
                    title = "Restore identity",
                    detail = if (identityRestored) {
                        "Identity restored. Local data from the previous identity was " +
                            "wiped as expected."
                    } else {
                        "Paste the recovery code from v2.4.0. You will see the restored " +
                            "fingerprint and confirm before local state is replaced."
                    },
                    done = identityRestored,
                    actionLabel = if (identityRestored) "Restored" else "Enter recovery code",
                    enabled = !identityRestored && !backupBusy,
                    onClick = {
                        haptics.softTap()
                        showIdentityDialog = true
                    }
                )

                Spacer(modifier = Modifier.height(10.dp))

                StepActionCard(
                    number = "2",
                    title = "Restore data backup",
                    detail = if (!identityRestored) {
                        "Restore your identity first. Data backups are tied to the " +
                            "identity that created them."
                    } else {
                        "Choose your encrypted v2.4.1 backup or old v2.4.0 JSON file. " +
                            "You will confirm what will be replaced before import begins."
                    },
                    done = false,
                    actionLabel = "Choose backup file",
                    enabled = identityRestored && !backupBusy,
                    onClick = {
                        haptics.softTap()
                        statusMessage = null
                        pickBackupLauncher.launch("*/*")
                    }
                )

                statusMessage?.let { message ->
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = message,
                        style = LatticeType.Caption,
                        color = if (statusIsError) LatticeColors.Danger else LatticeColors.Amber
                    )
                }

                if (identityRestored) {
                    Spacer(modifier = Modifier.height(14.dp))
                    LatticePrimaryButton(
                        label = "Continue without backup",
                        glyph = LatticeGlyph.CHEVRON,
                        onClick = {
                            haptics.softTap()
                            clearMigrationMarker()
                            val saved = profileStore.completeOnboarding(
                                displayName = "",
                                about = "",
                                photoPath = null
                            )
                            onComplete(saved)
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "You can restore a backup later from Settings → " +
                            "Restore backup.",
                        style = LatticeType.Caption,
                        color = LatticeColors.TextTertiary
                    )
                }
            }
        }
    }

    if (showIdentityDialog) {
        IdentityRestoreDialog(
            currentFingerprintHex = currentIdentityHex,
            onDismiss = { showIdentityDialog = false },
            onRestore = onRestoreIdentity,
            onRestored = {
                showIdentityDialog = false
                if (markIdentityRestored()) {
                    backupError = null
                    statusIsError = false
                    statusMessage = "Identity restored. Restore your data backup next, or " +
                        "continue without one."
                    haptics.doubleSoftTap()
                } else {
                    statusIsError = true
                    statusMessage = "Identity was restored, but its completion state could " +
                        "not be saved. Restart Lattice to retry recovery; do not restore " +
                        "the identity again unless recovery asks you to."
                }
            },
            extraGuidance = "This replaces the placeholder identity generated when " +
                "v2.4.1 first opened. Restore your identity before importing any backup."
        )
    }

    backupPlan?.let { plan ->
        BackupRestoreDialog(
            plan = plan,
            busy = backupBusy,
            error = backupError,
            onDismiss = {
                if (!backupBusy) {
                    backupPlan = null
                    backupError = null
                }
            },
            onConfirm = { passphrase ->
                if (!backupBusy) {
                    backupBusy = true
                    backupError = null
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            restoreBackup(plan.uri, passphrase)
                        }
                        backupBusy = false
                        result.fold(
                            onSuccess = { summary ->
                                backupPlan = null
                                backupError = null
                                restoredSummary = summary
                                restoreProgressOutcome = loadRestoreProgress(context)
                                // Backup restore also sets onboarded_v2, so the
                                // migration step is complete even if the process
                                // dies before Open Lattice is pressed.
                                clearMigrationMarker()
                                statusIsError = false
                                statusMessage = null
                                haptics.doubleSoftTap()
                            },
                            onFailure = { error ->
                                restoreProgressOutcome = loadRestoreProgress(context)
                                backupError = error.message ?: "Restore failed"
                            }
                        )
                    }
                }
            }
        )
    }
}

@Composable
internal fun RestoreProgressContent(
    restoreProgressOutcome: JournalLoadOutcome<RestoreProgress>,
    retryEnabled: Boolean,
    onRetry: () -> Unit,
    onRetryCorrupt: () -> Unit
) {
    when (val progressOutcome = restoreProgressOutcome) {
        is JournalLoadOutcome.Valid -> {
            val progress = progressOutcome.value
            MigrationCard(borderTone = LatticeColors.Amber.copy(alpha = 0.45f)) {
                Text(
                    text = "Previous restore incomplete",
                    style = LatticeType.Title,
                    color = LatticeColors.TextPrimary
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = when (progress.stage) {
                        RestoreProgressStage.SNAPSHOT_PENDING ->
                            "The last backup restore stopped before message import " +
                                "finished. The database transaction was not completed."
                        RestoreProgressStage.SNAPSHOT_COMMITTED ->
                            "Messages from the last backup were imported, but profile, " +
                                "groups, media or other metadata were not finished."
                        RestoreProgressStage.METADATA_APPLYING ->
                            "Messages were imported, but restoring profile, groups, " +
                                "media or metadata stopped partway and may be partial."
                    },
                    style = LatticeType.BodySecondary,
                    color = LatticeColors.TextSecondary
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Choose the same backup file again to retry safely. " +
                        "Message import is idempotent and will not create duplicates.",
                    style = LatticeType.Caption,
                    color = LatticeColors.TextTertiary
                )
                Spacer(modifier = Modifier.height(10.dp))
                LatticePrimaryButton(
                    label = "Retry with backup file",
                    glyph = LatticeGlyph.REFRESH,
                    enabled = retryEnabled,
                    onClick = onRetry,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
        is JournalLoadOutcome.Corrupt -> {
            CorruptJournalRecoveryScreen(
                journalType = "metadata",
                reason = progressOutcome.reason,
                onRetry = onRetryCorrupt
            )
        }
        is JournalLoadOutcome.Absent -> {
            // No interrupted restore, nothing to show.
        }
    }
}

internal const val MIGRATION_PREFS = "lattice_migration"
internal const val KEY_IDENTITY_RESTORED = "identity_restored_v1"

internal fun migrationIdentityRestored(context: Context): Boolean = runCatching {
    context.applicationContext.getSharedPreferences(MIGRATION_PREFS, Context.MODE_PRIVATE)
        .getBoolean(KEY_IDENTITY_RESTORED, false)
}.getOrDefault(false)

internal fun markMigrationIdentityRestored(context: Context): Boolean = runCatching {
    context.applicationContext.getSharedPreferences(MIGRATION_PREFS, Context.MODE_PRIVATE)
        .edit()
        .putBoolean(KEY_IDENTITY_RESTORED, true)
        .commit()
}.getOrDefault(false)

internal fun clearMigrationIdentityRestored(context: Context) {
    runCatching {
        context.applicationContext.getSharedPreferences(MIGRATION_PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_IDENTITY_RESTORED)
            .commit()
    }
}

@Composable
private fun MigrationCard(
    borderTone: androidx.compose.ui.graphics.Color = LatticeColors.Border,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(LatticeShapes.Card)
            .background(LatticeColors.Panel)
            .border(1.dp, borderTone, LatticeShapes.Card)
            .padding(14.dp),
        content = content
    )
}

@Composable
private fun MigrationStep(number: String, text: String) {
    Row(verticalAlignment = Alignment.Top) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(LatticeColors.AccentGhost),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = number,
                style = LatticeType.MonoLabel.copy(fontSize = 10.sp),
                color = LatticeColors.Accent
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = text,
            style = LatticeType.BodySecondary.copy(fontSize = 13.sp, lineHeight = 19.sp),
            color = LatticeColors.TextSecondary,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun MigrationBullet(text: String) {
    Row(verticalAlignment = Alignment.Top) {
        Text(
            text = "•",
            style = LatticeType.BodySecondary,
            color = LatticeColors.Accent
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = text,
            style = LatticeType.BodySecondary.copy(fontSize = 13.sp, lineHeight = 19.sp),
            color = LatticeColors.TextSecondary,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun StepActionCard(
    number: String,
    title: String,
    detail: String,
    done: Boolean,
    actionLabel: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(LatticeShapes.CardSmall)
            .background(LatticeColors.SurfaceLow)
            .padding(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(
                        if (done) LatticeColors.Presence.copy(alpha = 0.18f)
                        else LatticeColors.AccentGhost
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (done) "✓" else number,
                    style = LatticeType.MonoLabel.copy(fontSize = 10.sp),
                    color = if (done) LatticeColors.Presence else LatticeColors.Accent
                )
            }
            Spacer(modifier = Modifier.width(9.dp))
            Text(
                text = title,
                style = LatticeType.ItemTitle.copy(
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium
                ),
                color = LatticeColors.TextPrimary
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = detail,
            style = LatticeType.Caption,
            color = LatticeColors.TextSecondary
        )
        Spacer(modifier = Modifier.height(10.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(LatticeShapes.CardSmall)
                .background(
                    if (enabled) LatticeColors.BrandBrush else SolidColor(LatticeColors.SurfaceHigh)
                )
                .clickable(enabled = enabled) { onClick() }
                .padding(horizontal = 12.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = actionLabel,
                style = LatticeType.Caption.copy(fontWeight = FontWeight.SemiBold),
                color = if (enabled) LatticeColors.OnGradient else LatticeColors.TextTertiary
            )
        }
    }
}