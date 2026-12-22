package mesh.ui.lattice

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import mesh.transport.LinkCapabilityInfo

/**
 * Full-screen system control surface reached from the Chats gear. Appearance
 * lives at the top; the About entry opens a dedicated page with the app icon,
 * version/build details and the in-app updater.
 */
@Composable
fun SettingsDrawer(
    scrollState: ScrollState,
    onDismiss: () -> Unit,
    onOpenAbout: () -> Unit,
    onOpenIdentity: () -> Unit,
    onOpenProvisioning: () -> Unit,
    onScanQr: () -> Unit,
    onRefresh: () -> Unit,
    onRunGc: () -> Unit,
    strategy: String,
    powerLabel: String,
    emergency: Boolean,
    onCycleStrategy: () -> Unit,
    onToggleEmergency: () -> Unit,
    onOpenLogs: () -> Unit,
    onOpenCustody: () -> Unit,
    convergence: List<LinkCapabilityInfo> = emptyList(),
    onToggleConvergence: (LinkCapabilityInfo) -> Unit,
    themeMode: LatticeThemeMode = LatticeThemeMode.SYSTEM,
    onThemeModeChange: (LatticeThemeMode) -> Unit = {},
    profile: LatticeProfile = LatticeProfile(),
    userId: String = "",
    onOpenProfile: () -> Unit = {},
    onBackup: () -> Unit = {},
    onRestore: () -> Unit = {}
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(LatticeColors.Canvas)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) {}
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
                    .clickable { onDismiss() },
                contentAlignment = Alignment.Center
            ) {
                LatticeIcon(
                    glyph = LatticeGlyph.BACK,
                    contentDescription = "Close settings",
                    tint = LatticeColors.TextPrimary,
                    gradient = false
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "SYSTEM / CONTROL",
                    style = LatticeType.MonoLabel.copy(letterSpacing = 1.4.sp),
                    color = LatticeColors.TextSecondary
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Settings",
                    style = LatticeType.Display.copy(fontSize = 28.sp, lineHeight = 32.sp),
                    color = LatticeColors.TextPrimary
                )
            }
        }

        HairlineDivider()
        Spacer(modifier = Modifier.height(24.dp))

        SettingsSection(title = "PROFILE") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(LatticeShapes.CardSmall)
                    .clickable { onOpenProfile() }
                    .padding(horizontal = 4.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                InitialsAvatar(
                    name = profile.displayName.ifBlank { "Lattice user" },
                    tone = LatticeColors.Accent,
                    size = 46.dp,
                    photoPath = profile.photoPath
                )
                Spacer(modifier = Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = profile.displayName.ifBlank { "Lattice user" },
                        style = LatticeType.ItemTitle.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                        color = LatticeColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = if (userId.isNotBlank()) userId else profile.about.ifBlank { LatticeProfileStore.DEFAULT_ABOUT },
                        style = LatticeType.MonoMetric.copy(fontSize = 10.5.sp),
                        color = LatticeColors.TextTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = "EDIT",
                    style = LatticeType.MonoLabel.copy(fontSize = 9.sp),
                    color = LatticeColors.Accent
                )
                Spacer(modifier = Modifier.width(6.dp))
                LatticeIcon(
                    glyph = LatticeGlyph.CHEVRON,
                    contentDescription = "Edit profile",
                    tint = LatticeColors.TextTertiary,
                    gradient = false,
                    modifier = Modifier.size(16.dp)
                )
            }
            HairlineDivider(modifier = Modifier.padding(start = 40.dp))
        }

        Spacer(modifier = Modifier.height(24.dp))
        SettingsSection(title = "BACKUP") {
            SettingsAction(
                glyph = LatticeGlyph.DOWNLOAD,
                title = "Back up data",
                subtitle = "Save an encrypted backup of chats, peers, profile and media",
                onClick = onBackup,
                showChevron = true
            )
            SettingsAction(
                glyph = LatticeGlyph.UPDATE,
                title = "Restore backup",
                subtitle = "Import an encrypted backup or a v2.4.0 JSON backup",
                onClick = onRestore,
                showChevron = true
            )
        }

        Spacer(modifier = Modifier.height(24.dp))
        SettingsSection(title = "APPEARANCE") {
            ThemeModeSelector(mode = themeMode, onModeChange = onThemeModeChange)
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Obsidian and Daybreak are the same grid — switching cross-fades black into white.",
                style = LatticeType.Caption.copy(fontSize = 11.sp),
                color = LatticeColors.TextTertiary,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
            )
        }

        Spacer(modifier = Modifier.height(24.dp))
        SettingsSection(title = "SECURITY") {
            SettingsAction(
                glyph = LatticeGlyph.KEY,
                title = "Identity & keys",
                subtitle = "Your identity, safety numbers and trusted peers",
                onClick = onOpenIdentity,
                showChevron = true
            )
            SettingsAction(
                glyph = LatticeGlyph.QR,
                title = "Verify with QR",
                subtitle = "Confirm a nearby contact in person",
                active = true,
                onClick = onScanQr,
                showChevron = true
            )
            SettingsAction(
                glyph = LatticeGlyph.PROVISION,
                title = "Provision devices",
                subtitle = "Enroll nodes and manage network grants",
                onClick = onOpenProvisioning,
                showChevron = true
            )
        }

        Spacer(modifier = Modifier.height(24.dp))
        SettingsSection(title = "ROUTING & POWER") {
            SettingsAction(
                glyph = LatticeGlyph.NETWORK,
                title = "Routing strategy",
                subtitle = "Epidemic, PRoPHET or spray-and-wait",
                trailing = strategy.uppercase(),
                onClick = onCycleStrategy
            )
            SettingsAction(
                glyph = LatticeGlyph.POWER,
                title = if (emergency) "Emergency boost" else "Adaptive power",
                subtitle = if (emergency) {
                    "Aggressive scanning overrides the battery plan"
                } else {
                    "$powerLabel · tap to enable emergency scanning"
                },
                active = emergency,
                trailing = if (emergency) "ON" else "AUTO",
                onClick = onToggleEmergency
            )
            SettingsAction(
                glyph = LatticeGlyph.CUSTODY,
                title = "Custody queue",
                subtitle = "Bundles held for peers that are out of range",
                onClick = onOpenCustody,
                showChevron = true
            )
            SettingsAction(
                glyph = LatticeGlyph.LOG,
                title = "Transmission log",
                subtitle = "Signed, append-only record of bundle handling",
                onClick = onOpenLogs,
                showChevron = true
            )
        }

        if (convergence.isNotEmpty()) {
            Spacer(modifier = Modifier.height(24.dp))
            SettingsSection(title = "CONVERGENCE LAYERS") {
                Text(
                    text = "Alternate links this node may use to reach a peer.",
                    style = LatticeType.Caption,
                    color = LatticeColors.TextTertiary,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                convergence.forEach { layer ->
                    SettingsAction(
                        glyph = LatticeGlyph.LAYERS,
                        title = "${layer.label} · MTU ${layer.mtu}B",
                        subtitle = buildString {
                            append(if (layer.reliable) "Reliable" else "Best-effort")
                            append(" · ")
                            append(if (layer.metered) "Metered" else "Unmetered")
                            append(" · ${layer.framesPerMinute} frames/min")
                        },
                        active = layer.available,
                        onClick = { onToggleConvergence(layer) },
                        trailing = if (layer.available) "ON" else "OFF"
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(24.dp))
        SettingsSection(title = "MAINTENANCE") {
            SettingsAction(
                glyph = LatticeGlyph.REFRESH,
                title = "Refresh node feed",
                subtitle = "Check live links and signal strength",
                onClick = onRefresh
            )
            SettingsAction(
                glyph = LatticeGlyph.DELETE,
                title = "Clear expired bundles",
                subtitle = "Reclaim storage from expired DTN messages",
                onClick = onRunGc
            )
        }

        Spacer(modifier = Modifier.height(24.dp))
        SettingsSection(title = "ABOUT") {
            SettingsAction(
                glyph = LatticeGlyph.INFO,
                title = "About Lattice",
                subtitle = "App icon, version, build info and in-app updates",
                onClick = onOpenAbout,
                showChevron = true
            )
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
            text = "Local data is encrypted at rest (SQLCipher) and keys are protected by Android Keystore; no account required.",
            style = LatticeType.Caption,
            color = LatticeColors.TextTertiary,
            modifier = Modifier.padding(start = 26.dp)
        )
        Spacer(modifier = Modifier.height(28.dp))
    }
}

private val LatticeThemeMode.glyph: LatticeGlyph
    get() = when (this) {
        LatticeThemeMode.SYSTEM -> LatticeGlyph.AUTO
        LatticeThemeMode.LIGHT -> LatticeGlyph.LIGHT
        LatticeThemeMode.DARK -> LatticeGlyph.DARK
    }

@Composable
private fun ThemeModeSelector(
    mode: LatticeThemeMode,
    onModeChange: (LatticeThemeMode) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(LatticeShapes.Button)
            .background(LatticeColors.SurfaceLow)
            .border(1.dp, LatticeColors.Border, LatticeShapes.Button)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        LatticeThemeMode.entries.forEach { option ->
            val active = option == mode
            val background by animateColorAsState(
                targetValue = if (active) LatticeColors.AccentGhost else Color.Transparent,
                animationSpec = tween(LatticeMotion.STATUS_MUTATION_MS, easing = LatticeMotion.FluidEase),
                label = "themeOptionBg"
            )
            val ink by animateColorAsState(
                targetValue = if (active) LatticeColors.Accent else LatticeColors.TextSecondary,
                animationSpec = tween(LatticeMotion.STATUS_MUTATION_MS, easing = LatticeMotion.FluidEase),
                label = "themeOptionInk"
            )
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(LatticeShapes.CardSmall)
                    .background(background)
                    .selectable(
                        selected = active,
                        role = Role.RadioButton,
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { onModeChange(option) }
                    .padding(vertical = 11.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                LatticeIcon(
                    glyph = option.glyph,
                    contentDescription = null,
                    tint = ink,
                    gradient = false,
                    modifier = Modifier.size(17.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = option.label,
                    style = LatticeType.Caption.copy(
                        fontSize = 12.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium
                    ),
                    color = ink,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
internal fun SettingsSection(
    title: String,
    content: @Composable () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = title,
                style = LatticeType.SectionLabel.copy(letterSpacing = 1.5.sp),
                color = LatticeColors.TextSecondary
            )
            Spacer(modifier = Modifier.width(16.dp))
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(1.dp)
                    .background(LatticeColors.Border)
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        content()
    }
}

@Composable
internal fun SettingsAction(
    glyph: LatticeGlyph,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    active: Boolean = false,
    trailing: String? = null,
    showChevron: Boolean = false
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(LatticeShapes.CardSmall)
                .clickable { onClick() }
                .padding(horizontal = 4.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LatticeIcon(
                glyph = glyph,
                contentDescription = null,
                tint = LatticeColors.TextSecondary,
                active = active,
                modifier = Modifier.size(24.dp)
            )
            Spacer(modifier = Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = LatticeType.ItemTitle.copy(fontSize = 15.sp, fontWeight = FontWeight.Medium),
                    color = LatticeColors.TextPrimary
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = subtitle,
                    style = LatticeType.BodySecondary.copy(fontSize = 12.sp, lineHeight = 16.sp),
                    color = LatticeColors.TextTertiary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (trailing != null) {
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = trailing,
                    style = LatticeType.MonoLabel.copy(fontSize = 9.sp),
                    color = if (active) LatticeColors.Accent else LatticeColors.TextTertiary,
                    maxLines = 1
                )
            } else if (showChevron) {
                Spacer(modifier = Modifier.width(8.dp))
                LatticeIcon(
                    glyph = LatticeGlyph.CHEVRON,
                    contentDescription = null,
                    tint = LatticeColors.TextTertiary,
                    gradient = false,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
        HairlineDivider(modifier = Modifier.padding(start = 40.dp))
    }
}
