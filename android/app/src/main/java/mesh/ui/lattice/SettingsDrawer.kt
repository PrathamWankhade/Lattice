package mesh.ui.lattice

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RocketLaunch
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import mesh.transport.LinkCapabilityInfo

/** Administrative actions live here instead of competing with the message feed. */
@Composable
fun SettingsDrawer(
    visible: Boolean,
    onDismiss: () -> Unit,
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
    onToggleConvergence: (LinkCapabilityInfo) -> Unit
) {
    Box(modifier = Modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(160))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.68f))
                    .clickable { onDismiss() }
            )
        }

        AnimatedVisibility(
            visible = visible,
            modifier = Modifier.align(Alignment.CenterEnd),
            enter = slideInHorizontally(
                animationSpec = tween(LatticeMotion.CARD_OPEN_MS, easing = LatticeMotion.FluidEase)
            ) { it },
            exit = slideOutHorizontally(tween(200, easing = LatticeMotion.FluidEase)) { it }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(0.86f)
                    .background(LatticeColors.SurfaceLow)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {}
                    .padding(horizontal = 20.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = "Settings", style = LatticeType.Display.copy(fontSize = 27.sp))
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = "Network, security and storage",
                            style = LatticeType.BodySecondary,
                            color = LatticeColors.TextTertiary
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .clickable { onDismiss() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close settings",
                            tint = LatticeColors.TextSecondary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                HairlineDivider()
                Spacer(modifier = Modifier.height(20.dp))
                Text(text = "SECURITY", style = LatticeType.SectionLabel)
                Spacer(modifier = Modifier.height(8.dp))
                SettingsAction(
                    icon = Icons.Default.Key,
                    title = "Identity & keys",
                    subtitle = "Your identity, safety numbers and trusted peers",
                    tone = LatticeColors.Purple,
                    onClick = onOpenIdentity,
                    showChevron = true
                )
                SettingsAction(
                    icon = Icons.Default.QrCodeScanner,
                    title = "Verify with QR",
                    subtitle = "Confirm a nearby contact in person",
                    tone = LatticeColors.Cyan,
                    onClick = onScanQr,
                    showChevron = true
                )
                SettingsAction(
                    icon = Icons.Default.RocketLaunch,
                    title = "Provision devices",
                    subtitle = "Enroll nodes and manage network grants",
                    tone = LatticeColors.Cyan,
                    onClick = onOpenProvisioning,
                    showChevron = true
                )

                Spacer(modifier = Modifier.height(20.dp))
                HairlineDivider()
                Spacer(modifier = Modifier.height(20.dp))
                Text(text = "ROUTING & POWER", style = LatticeType.SectionLabel)
                Spacer(modifier = Modifier.height(8.dp))
                SettingsAction(
                    icon = Icons.Default.Hub,
                    title = "Strategy · ${strategy.uppercase()}",
                    subtitle = "Tap to cycle epidemic, PRoPHET and spray-and-wait",
                    tone = LatticeColors.Purple,
                    onClick = onCycleStrategy
                )
                SettingsAction(
                    icon = Icons.Default.BatteryAlert,
                    title = if (emergency) "Emergency boost · ON" else "Power · $powerLabel",
                    subtitle = if (emergency) {
                        "Aggressive scanning overrides the battery plan"
                    } else {
                        "Adaptive scan and advertise schedule"
                    },
                    tone = LatticeColors.Amber,
                    onClick = onToggleEmergency
                )
                SettingsAction(
                    icon = Icons.Default.Inventory2,
                    title = "Custody queue",
                    subtitle = "Bundles held for peers that are out of range",
                    tone = LatticeColors.Amber,
                    onClick = onOpenCustody,
                    showChevron = true
                )
                SettingsAction(
                    icon = Icons.Default.VerifiedUser,
                    title = "Transmission log",
                    subtitle = "Signed, append-only record of bundle handling",
                    tone = LatticeColors.Cyan,
                    onClick = onOpenLogs,
                    showChevron = true
                )

                if (convergence.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(20.dp))
                    HairlineDivider()
                    Spacer(modifier = Modifier.height(20.dp))
                    Text(text = "CONVERGENCE LAYERS", style = LatticeType.SectionLabel)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Alternate links this node may use to reach a peer.",
                        style = LatticeType.Caption,
                        color = LatticeColors.TextTertiary
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    convergence.forEach { layer ->
                        SettingsAction(
                            icon = Icons.Default.Layers,
                            title = "${layer.label} · MTU ${layer.mtu}B",
                            subtitle = buildString {
                                append(if (layer.reliable) "Reliable" else "Best-effort")
                                append(" · ")
                                append(if (layer.metered) "Metered" else "Unmetered")
                                append(" · ${layer.framesPerMinute} frames/min")
                            },
                            tone = if (layer.available) LatticeColors.Purple else LatticeColors.TextTertiary,
                            onClick = { onToggleConvergence(layer) },
                            trailing = if (layer.available) "ON" else "OFF"
                        )
                    }
                }

                Spacer(modifier = Modifier.height(20.dp))
                HairlineDivider()
                Spacer(modifier = Modifier.height(20.dp))
                Text(text = "MAINTENANCE", style = LatticeType.SectionLabel)
                Spacer(modifier = Modifier.height(8.dp))
                SettingsAction(
                    icon = Icons.Default.Refresh,
                    title = "Refresh node feed",
                    subtitle = "Check live links and signal strength",
                    tone = LatticeColors.TextSecondary,
                    onClick = onRefresh
                )
                SettingsAction(
                    icon = Icons.Default.DeleteSweep,
                    title = "Clear expired bundles",
                    subtitle = "Reclaim storage from expired DTN messages",
                    tone = LatticeColors.Amber,
                    onClick = onRunGc
                )

                Spacer(modifier = Modifier.height(28.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Shield,
                        contentDescription = null,
                        tint = LatticeColors.TextTertiary,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Keys and messages stay on this device.",
                        style = LatticeType.Caption,
                        color = LatticeColors.TextTertiary
                    )
                }
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun SettingsAction(
    icon: ImageVector,
    title: String,
    subtitle: String,
    tone: Color,
    onClick: () -> Unit,
    trailing: String? = null,
    showChevron: Boolean = false
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(LatticeShapes.CardSmall)
            .clickable { onClick() }
            .padding(horizontal = 4.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(tone.copy(alpha = 0.09f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(imageVector = icon, contentDescription = null, tint = tone, modifier = Modifier.size(18.dp))
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = LatticeType.ItemTitle.copy(fontSize = 15.sp))
            Spacer(modifier = Modifier.height(3.dp))
            Text(text = subtitle, style = LatticeType.BodySecondary, color = LatticeColors.TextTertiary)
        }
        if (trailing != null) {
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = trailing,
                style = LatticeType.MonoLabel.copy(fontSize = 10.sp),
                color = tone
            )
        } else if (showChevron) {
            Spacer(modifier = Modifier.width(6.dp))
            Icon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = null,
                tint = LatticeColors.TextTertiary,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}
