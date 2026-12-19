package mesh.ui.lattice

import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import mesh.app.BuildConfig
import kotlin.math.roundToInt

/**
 * Dedicated About page reached from Settings. Shows the themed app icon,
 * name, version/build, product facts and the in-app update controls.
 */
@Composable
fun AboutScreen(
    onBack: () -> Unit,
    updater: LatticeUpdater? = null,
    versionName: String = BuildConfig.VERSION_NAME,
    versionCode: Int = BuildConfig.VERSION_CODE,
    modifier: Modifier = Modifier
) {
    val scrollState = rememberScrollState()
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(LatticeColors.Canvas)
            .verticalScroll(scrollState)
            .padding(horizontal = 20.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(LatticeShapes.CardSmall)
                    .clickable { onBack() },
                contentAlignment = Alignment.Center
            ) {
                LatticeIcon(
                    glyph = LatticeGlyph.BACK,
                    contentDescription = "Back to settings",
                    tint = LatticeColors.TextPrimary,
                    gradient = false
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "SYSTEM / INFO",
                    style = LatticeType.MonoLabel.copy(letterSpacing = 1.4.sp),
                    color = LatticeColors.TextSecondary
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "About",
                    style = LatticeType.Display.copy(fontSize = 28.sp, lineHeight = 32.sp),
                    color = LatticeColors.TextPrimary
                )
            }
        }

        HairlineDivider()
        Spacer(modifier = Modifier.height(24.dp))

        // Hero icon: transparent mark on a true-white tile (Daybreak) or
        // true-black tile (Obsidian), following the active palette.
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            LatticeAppIconBadge(
                modifier = Modifier.size(88.dp),
                contentDescription = "Lattice app icon"
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = "LATTICE",
                style = LatticeType.Header.copy(
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 3.2.sp
                ),
                color = LatticeColors.TextPrimary
            )
            Spacer(modifier = Modifier.height(5.dp))
            Text(
                text = "Version $versionName · build $versionCode",
                style = LatticeType.MonoLabel.copy(letterSpacing = 0.8.sp),
                color = LatticeColors.TextSecondary
            )
            Spacer(modifier = Modifier.height(5.dp))
            Text(
                text = "BEYOND THE NETWORK.",
                style = LatticeType.MonoLabel.copy(fontSize = 9.sp, letterSpacing = 1.4.sp),
                color = LatticeColors.TextTertiary
            )
        }

        Spacer(modifier = Modifier.height(20.dp))
        Text(
            text = "Offline-first mesh messaging over Bluetooth LE. Messages hop device to device, " +
                "wait in store-and-forward custody when a peer is out of range, and never need an account.",
            style = LatticeType.BodySecondary.copy(fontSize = 13.sp, lineHeight = 19.sp),
            color = LatticeColors.TextSecondary
        )

        Spacer(modifier = Modifier.height(16.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(LatticeShapes.Card)
                .background(LatticeColors.SurfaceLow)
                .border(1.dp, LatticeColors.Border, LatticeShapes.Card)
                .padding(horizontal = 14.dp, vertical = 11.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            AboutFact("TRANSPORT", "Bluetooth LE", Modifier.weight(1f))
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .fillMaxHeight(0.7f)
                    .background(LatticeColors.Border)
            )
            AboutFact("ACCOUNT", "None required", Modifier.weight(1f))
        }

        Spacer(modifier = Modifier.height(24.dp))
        SettingsSection(title = "APP UPDATES") {
            UpdateRow(updater = updater, versionName = versionName, versionCode = versionCode)
            if (updater != null) {
                SettingsAction(
                    glyph = LatticeGlyph.AUTO,
                    title = "Automatic updates",
                    subtitle = "Check at launch and download new builds in the background",
                    active = updater.autoUpdate,
                    trailing = if (updater.autoUpdate) "ON" else "OFF",
                    onClick = { updater.setAutoUpdateEnabled(!updater.autoUpdate) }
                )
            }
        }

        Spacer(modifier = Modifier.height(26.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            LatticeIcon(
                glyph = LatticeGlyph.SHIELD,
                contentDescription = null,
                tint = LatticeColors.TextTertiary,
                gradient = false,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "PRIVATE · DECENTRALIZED · CONNECTED",
                style = LatticeType.MonoLabel.copy(fontSize = 9.sp, letterSpacing = 0.8.sp),
                color = LatticeColors.TextTertiary
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "Chat data is stored locally without an account. Automatic update checks " +
                "contact GitHub only while enabled; Backup keys copies the raw seed to the clipboard.",
            style = LatticeType.Caption,
            color = LatticeColors.TextTertiary,
            modifier = Modifier.padding(start = 26.dp)
        )
        Spacer(modifier = Modifier.height(28.dp))
    }
}

@Composable
private fun AboutFact(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Text(
            text = label,
            style = LatticeType.MonoLabel.copy(fontSize = 9.sp, letterSpacing = 1.sp),
            color = LatticeColors.TextTertiary
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = value,
            style = LatticeType.Caption.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
            color = LatticeColors.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private data class UpdateCopy(
    val title: String,
    val subtitle: String,
    val action: String?,
    val actionEnabled: Boolean,
    val progress: Float?,
    val titleColor: Color,
    val onClick: (() -> Unit)?
)

private fun updateCopy(
    state: UpdateState,
    updater: LatticeUpdater,
    versionName: String
): UpdateCopy = when (state) {
    UpdateState.Idle -> UpdateCopy(
        title = "App updates",
        subtitle = "Check for a newer Lattice build. It downloads and installs inside the app.",
        action = "CHECK",
        actionEnabled = true,
        progress = null,
        titleColor = LatticeColors.TextPrimary,
        onClick = { updater.check(silent = false) }
    )
    is UpdateState.Unavailable -> UpdateCopy(
        title = "App updates",
        subtitle = state.reason,
        action = "RETRY",
        actionEnabled = true,
        progress = null,
        titleColor = LatticeColors.TextPrimary,
        onClick = { updater.check(silent = false) }
    )
    UpdateState.Checking -> UpdateCopy(
        title = "App updates",
        subtitle = "Checking the update channel…",
        action = "CHECKING",
        actionEnabled = false,
        progress = null,
        titleColor = LatticeColors.TextPrimary,
        onClick = null
    )
    is UpdateState.UpToDate -> UpdateCopy(
        title = "App updates",
        subtitle = "You're on the latest build · Lattice $versionName",
        action = "CHECK",
        actionEnabled = true,
        progress = null,
        titleColor = LatticeColors.TextPrimary,
        onClick = { updater.check(silent = false) }
    )
    is UpdateState.Available -> UpdateCopy(
        title = "Update available · ${state.info.versionName}",
        subtitle = state.info.notes
            ?: "Build ${state.info.versionCode} is ready to download inside Lattice.",
        action = "UPDATE",
        actionEnabled = true,
        progress = null,
        titleColor = LatticeColors.Accent,
        onClick = { updater.downloadAndInstall(state.info) }
    )
    is UpdateState.Downloading -> UpdateCopy(
        title = "Downloading ${state.info.versionName}",
        subtitle = "In-app download · ${formatBytes(state.bytes)}" +
            if (state.info.sizeBytes > 0) " of ${formatBytes(state.info.sizeBytes)}" else "",
        action = "${(state.progress * 100f).roundToInt().coerceIn(0, 100)}%",
        actionEnabled = false,
        progress = state.progress,
        titleColor = LatticeColors.Accent,
        onClick = null
    )
    is UpdateState.Verifying -> UpdateCopy(
        title = "Verifying ${state.info.versionName}",
        subtitle = "Checking size, SHA-256, package name, version, and signing certificate…",
        action = "VERIFYING",
        actionEnabled = false,
        progress = null,
        titleColor = LatticeColors.Accent,
        onClick = null
    )
    is UpdateState.ReadyToInstall -> UpdateCopy(
        title = "Ready to install · ${state.info.versionName}",
        subtitle = "Downloaded inside Lattice. Tap Install to hand it to the system installer.",
        action = "INSTALL",
        actionEnabled = true,
        progress = 1f,
        titleColor = LatticeColors.Accent,
        onClick = { updater.installCurrent() }
    )
    is UpdateState.PermissionRequired -> UpdateCopy(
        title = "Allow installs · ${state.info.versionName}",
        subtitle = "Permit Lattice to install apps in system settings, then tap Install again.",
        action = "INSTALL",
        actionEnabled = true,
        progress = 1f,
        titleColor = LatticeColors.Amber,
        onClick = { updater.installCurrent() }
    )
    is UpdateState.Installing -> UpdateCopy(
        title = "Installing ${state.info.versionName}",
        subtitle = "Confirm the update in the system installer to finish.",
        action = "OPEN",
        actionEnabled = true,
        progress = 1f,
        titleColor = LatticeColors.Accent,
        onClick = { updater.installCurrent() }
    )
    is UpdateState.Failed -> UpdateCopy(
        title = "Update didn't complete",
        subtitle = state.message,
        action = "RETRY",
        actionEnabled = true,
        progress = null,
        titleColor = LatticeColors.Danger,
        onClick = {
            if (state.info != null) updater.downloadAndInstall(state.info)
            else updater.check(silent = false)
        }
    )
}

@Composable
private fun UpdateRow(
    updater: LatticeUpdater?,
    versionName: String,
    versionCode: Int
) {
    val state: UpdateState = updater?.state ?: UpdateState.Unavailable("Updates are unavailable in this build")
    val copy = if (updater != null) {
        updateCopy(state, updater, versionName)
    } else {
        UpdateCopy(
            title = "App updates",
            subtitle = stateReason(state),
            action = null,
            actionEnabled = false,
            progress = null,
            titleColor = LatticeColors.TextPrimary,
            onClick = null
        )
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(LatticeShapes.CardSmall)
                .clickable(enabled = copy.actionEnabled && copy.onClick != null) { copy.onClick?.invoke() }
                .padding(horizontal = 4.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LatticeIcon(
                glyph = when (state) {
                    is UpdateState.UpToDate -> LatticeGlyph.CHECK
                    is UpdateState.Available, is UpdateState.Downloading,
                    is UpdateState.Verifying, is UpdateState.ReadyToInstall -> LatticeGlyph.UPDATE
                    is UpdateState.PermissionRequired, is UpdateState.Installing -> LatticeGlyph.INSTALL
                    else -> LatticeGlyph.UPDATE
                },
                contentDescription = null,
                tint = LatticeColors.TextSecondary,
                active = state is UpdateState.Available ||
                    state is UpdateState.Downloading ||
                    state is UpdateState.ReadyToInstall ||
                    state is UpdateState.UpToDate,
                modifier = Modifier.size(24.dp)
            )
            Spacer(modifier = Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = copy.title,
                    style = LatticeType.ItemTitle.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                    color = copy.titleColor
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = copy.subtitle,
                    style = LatticeType.BodySecondary.copy(fontSize = 12.sp, lineHeight = 16.sp),
                    color = LatticeColors.TextTertiary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (copy.action != null) {
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = copy.action,
                    style = LatticeType.MonoLabel.copy(fontSize = 9.sp, fontWeight = FontWeight.Bold),
                    color = if (copy.actionEnabled) LatticeColors.Accent else LatticeColors.TextTertiary,
                    maxLines = 1
                )
            }
        }
        if (copy.progress != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 40.dp, end = 4.dp)
                    .height(2.dp)
                    .clip(LatticeShapes.Pill)
                    .background(LatticeColors.Border)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(copy.progress.coerceIn(0f, 1f))
                        .background(LatticeColors.BrandBrush)
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
        }
        HairlineDivider(modifier = Modifier.padding(start = 40.dp))
    }
}

private fun stateReason(state: UpdateState): String = when (state) {
    is UpdateState.Unavailable -> state.reason
    is UpdateState.Failed -> state.message
    else -> "No update channel configured for this build"
}
