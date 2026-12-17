package mesh.ui.lattice

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Primary destinations. Settings deliberately lives outside this bar: it is a
 * system surface reached from the gear in the Chats header, not a peer tab.
 */
enum class LatticeTab(val label: String, val glyph: LatticeGlyph) {
    CHATS("Chats", LatticeGlyph.CHATS),
    PEOPLE("People", LatticeGlyph.PEOPLE),
    NETWORK("Network", LatticeGlyph.NETWORK),
    GROUPS("Groups", LatticeGlyph.GROUPS)
}

@Composable
fun LatticeBrand(
    modifier: Modifier = Modifier,
    showTagline: Boolean = true
) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        LatticeBrandMark(contentDescription = null)
        Spacer(modifier = Modifier.width(12.dp))
        Column {
            Text(
                text = "LATTICE",
                style = LatticeType.Header.copy(
                    fontSize = 20.sp,
                    lineHeight = 22.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 3.2.sp
                ),
                color = LatticeColors.TextPrimary
            )
            if (showTagline) {
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = "BEYOND THE NETWORK.",
                    style = LatticeType.MonoLabel.copy(
                        fontSize = 8.5.sp,
                        lineHeight = 11.sp,
                        letterSpacing = 1.35.sp
                    ),
                    color = LatticeColors.TextSecondary
                )
            }
        }
    }
}

/** A docked, square-edged navigation surface—not a floating pill. */
@Composable
fun LatticeBottomBar(
    selected: LatticeTab,
    onSelect: (LatticeTab) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(LatticeColors.Panel)
    ) {
        HairlineDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            LatticeTab.entries.forEach { tab ->
                val active = tab == selected
                val indicator by animateColorAsState(
                    targetValue = if (active) LatticeColors.AccentGhost else Color.Transparent,
                    animationSpec = tween(LatticeMotion.STATUS_MUTATION_MS, easing = LatticeMotion.FluidEase),
                    label = "navIndicator"
                )
                val iconAlpha by animateFloatAsState(
                    targetValue = if (active) 1f else 0.72f,
                    animationSpec = tween(LatticeMotion.STATUS_MUTATION_MS, easing = LatticeMotion.FluidEase),
                    label = "navIconAlpha"
                )
                val labelColor by animateColorAsState(
                    targetValue = if (active) LatticeColors.TextPrimary else LatticeColors.TextTertiary,
                    animationSpec = tween(LatticeMotion.STATUS_MUTATION_MS, easing = LatticeMotion.FluidEase),
                    label = "navLabel"
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(LatticeShapes.CardSmall)
                        .selectable(
                            selected = active,
                            role = Role.Tab,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { onSelect(tab) }
                        .padding(vertical = 3.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .height(32.dp)
                            .width(46.dp)
                            .clip(LatticeShapes.Icon)
                            .background(indicator),
                        contentAlignment = Alignment.Center
                    ) {
                        LatticeIcon(
                            glyph = tab.glyph,
                            contentDescription = null,
                            tint = LatticeColors.TextSecondary,
                            active = active,
                            gradient = active,
                            modifier = Modifier
                                .size(24.dp)
                                .graphicsLayer { alpha = iconAlpha }
                        )
                    }
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = tab.label,
                        style = LatticeType.Caption.copy(
                            fontSize = 10.sp,
                            lineHeight = 13.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium
                        ),
                        color = labelColor,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

/** A shared geometric primary action with one official gradient. */
@Composable
fun LatticePrimaryButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    glyph: LatticeGlyph? = null,
    enabled: Boolean = true
) {
    val contentColor = if (enabled) LatticeColors.OnGradient else LatticeColors.TextTertiary
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.97f else 1f,
        animationSpec = LatticeMotion.ElasticSqueeze,
        label = "buttonPress"
    )
    Row(
        modifier = modifier
            .height(48.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(LatticeShapes.Button)
            .background(
                if (enabled) LatticeColors.BrandBrush else SolidColor(LatticeColors.SurfaceHigh)
            )
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled
            ) { onClick() }
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (glyph != null) {
            LatticeIcon(
                glyph = glyph,
                contentDescription = null,
                tint = contentColor,
                gradient = false,
                enabled = enabled,
                modifier = Modifier.size(19.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(
            text = label,
            style = LatticeType.Caption.copy(fontWeight = FontWeight.SemiBold),
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** Human mesh status. Packet-level telemetry remains inside Network. */
@Composable
fun NetworkStatusCard(
    directPeers: Int,
    nearbyPeers: Int,
    waitingMessages: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val online = directPeers > 0
    val tone = if (online) LatticeColors.Presence else LatticeColors.Accent
    val state = when {
        online -> "ONLINE"
        nearbyPeers > 0 -> "DISCOVERING"
        else -> "STANDBY"
    }
    val detail = when {
        online -> "$directPeers direct ${if (directPeers == 1) "link" else "links"} · $nearbyPeers nearby"
        nearbyPeers > 0 -> "$nearbyPeers ${if (nearbyPeers == 1) "node" else "nodes"} detected · establishing a link"
        else -> "Scanning quietly · messages remain on this device"
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(LatticeShapes.CardSmall)
            .background(LatticeColors.Panel)
            .clickable { onClick() }
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .width(2.dp)
                .height(44.dp)
                .background(if (online) SolidColor(tone) else LatticeColors.BrandBrush)
        )
        Spacer(modifier = Modifier.width(13.dp))
        LatticeIcon(
            glyph = LatticeGlyph.NETWORK,
            contentDescription = null,
            tint = tone,
            active = online,
            modifier = Modifier.size(24.dp)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "MESH NETWORK",
                style = LatticeType.MonoLabel.copy(letterSpacing = 1.2.sp),
                color = LatticeColors.TextSecondary
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = buildString {
                    append(detail)
                    if (waitingMessages > 0) append(" · $waitingMessages waiting")
                },
                style = LatticeType.Caption.copy(fontSize = 11.sp),
                color = LatticeColors.TextTertiary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Row(
            modifier = Modifier.padding(end = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            StatusDot(color = tone, pulse = !online)
            Spacer(modifier = Modifier.width(6.dp))
            Text(text = state, style = LatticeType.MonoLabel, color = tone)
        }
    }
}

/** User-facing delivery states. Technical packet state stays in message details. */
enum class DeliveryState(val label: String) {
    DELIVERED("Delivered"),
    WAITING("Waiting for connection"),
    SENDING("Sent · awaiting receipt"),
    EXPIRED("Expired before delivery"),
    FAILED("Couldn't deliver"),
    SAVED("Saved on this device")
}

@Composable
fun DeliveryIndicator(
    state: DeliveryState,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    iconOnly: Boolean = false
) {
    val tone = when (state) {
        DeliveryState.DELIVERED -> LatticeColors.Presence
        DeliveryState.WAITING, DeliveryState.SENDING, DeliveryState.SAVED -> LatticeColors.Accent
        DeliveryState.EXPIRED, DeliveryState.FAILED -> LatticeColors.Danger
    }
    val glyph = when (state) {
        DeliveryState.DELIVERED -> LatticeGlyph.DELIVERED
        DeliveryState.WAITING, DeliveryState.SENDING, DeliveryState.SAVED -> LatticeGlyph.WAITING
        DeliveryState.EXPIRED, DeliveryState.FAILED -> LatticeGlyph.ERROR
    }
    Row(
        modifier = modifier.semantics { contentDescription = state.label },
        verticalAlignment = Alignment.CenterVertically
    ) {
        LatticeIcon(
            glyph = glyph,
            contentDescription = null,
            tint = tone,
            gradient = false,
            modifier = Modifier.size(if (compact) 13.dp else 15.dp)
        )
        if (!iconOnly) {
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = state.label,
                style = LatticeType.Caption.copy(
                    fontSize = if (compact) 10.sp else 11.sp,
                    fontWeight = FontWeight.Medium
                ),
                color = tone,
                maxLines = 1
            )
        }
    }
}

/** A quiet date separator in a conversation. */
@Composable
fun DateDivider(label: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(modifier = Modifier.weight(1f).height(1.dp).background(LatticeColors.Border.copy(alpha = 0.55f)))
        Text(
            text = label.uppercase(),
            style = LatticeType.MonoLabel.copy(fontSize = 9.sp),
            color = LatticeColors.TextTertiary,
            modifier = Modifier.padding(horizontal = 12.dp)
        )
        Box(modifier = Modifier.weight(1f).height(1.dp).background(LatticeColors.Border.copy(alpha = 0.55f)))
    }
}

@Composable
fun SectionHeading(title: String, trailing: String? = null) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(text = title, style = LatticeType.SectionLabel, color = LatticeColors.TextTertiary)
        if (trailing != null) {
            Spacer(modifier = Modifier.weight(1f))
            Text(text = trailing, style = LatticeType.Caption, color = LatticeColors.TextTertiary)
        }
    }
}

/** Compact status label; the text and dot preserve meaning without color. */
@Composable
fun StatusPill(text: String, tone: Color, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(LatticeShapes.Chip)
            .background(tone.copy(alpha = 0.08f))
            .padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(modifier = Modifier.size(4.dp).background(tone))
        Spacer(modifier = Modifier.width(5.dp))
        Text(
            text = text,
            style = LatticeType.Caption.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium),
            color = tone,
            maxLines = 1
        )
    }
}
