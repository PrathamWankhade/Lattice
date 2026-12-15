package mesh.ui.lattice

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The five primary destinations recommended for the Lattice shell. */
enum class LatticeTab(val label: String, val icon: ImageVector) {
    CHATS("Chats", Icons.Default.ChatBubbleOutline),
    PEOPLE("People", Icons.Default.People),
    NETWORK("Network", Icons.Default.Hub),
    GROUPS("Groups", Icons.Default.Groups),
    SETTINGS("Settings", Icons.Default.Settings)
}

/**
 * A floating bottom bar. Settings is still presented as the existing drawer,
 * but it keeps a stable place in the navigation model.
 */
@Composable
fun LatticeBottomBar(
    selected: LatticeTab,
    onSelect: (LatticeTab) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .latticeSurface(
                shape = RoundedCornerShape(24.dp),
                color = LatticeColors.SurfaceHigh,
                borderColor = LatticeColors.BorderStrong
            )
            .padding(horizontal = 6.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically
    ) {
        LatticeTab.entries.forEach { tab ->
            val active = tab == selected
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(16.dp))
                    .clickable { onSelect(tab) }
                    .padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(
                            if (active) LatticeColors.CyanGhost else Color.Transparent
                        )
                        .padding(horizontal = 12.dp, vertical = 5.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = tab.icon,
                        contentDescription = tab.label,
                        tint = if (active) LatticeColors.Cyan else LatticeColors.TextTertiary,
                        modifier = Modifier.size(19.dp)
                    )
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = tab.label,
                    style = LatticeType.Caption.copy(
                        fontSize = 10.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium
                    ),
                    color = if (active) LatticeColors.Cyan else LatticeColors.TextTertiary,
                    maxLines = 1
                )
            }
        }
    }
}

/**
 * A human-readable summary of the mesh around this device. Technical values
 * live one level deeper in the Network screen.
 */
@Composable
fun NetworkStatusCard(
    directPeers: Int,
    nearbyPeers: Int,
    waitingMessages: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val online = directPeers > 0
    val tone = if (online) LatticeColors.Presence else LatticeColors.Amber
    val headline = when {
        online -> "Your network is available"
        nearbyPeers > 0 -> "Devices nearby · connecting"
        else -> "No nearby devices · messages will wait"
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .latticeSurface(
                shape = LatticeShapes.Card,
                color = LatticeColors.SurfaceLow,
                borderColor = tone.copy(alpha = 0.22f)
            )
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(color = tone, pulse = online)
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = headline,
                style = LatticeType.ItemTitle.copy(fontSize = 14.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = when {
                    online -> "Connected"
                    nearbyPeers > 0 -> "Connecting"
                    else -> "Waiting"
                },
                style = LatticeType.Caption,
                color = tone
            )
        }
        Spacer(modifier = Modifier.height(5.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = when {
                    directPeers > 0 -> "$directPeers direct ${if (directPeers == 1) "link" else "links"}"
                    nearbyPeers > 0 -> "$nearbyPeers ${if (nearbyPeers == 1) "device" else "devices"} nearby"
                    else -> "Keep Bluetooth on · scanning for devices"
                },
                style = LatticeType.BodySecondary,
                color = LatticeColors.TextSecondary
            )
            if (waitingMessages > 0) {
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = "$waitingMessages waiting",
                    style = LatticeType.Caption,
                    color = LatticeColors.Amber
                )
            }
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
    compact: Boolean = false
) {
    val tone = when (state) {
        DeliveryState.DELIVERED -> LatticeColors.Presence
        DeliveryState.WAITING, DeliveryState.SENDING, DeliveryState.SAVED -> LatticeColors.Amber
        DeliveryState.EXPIRED, DeliveryState.FAILED -> LatticeColors.Danger
    }
    val icon = when (state) {
        DeliveryState.DELIVERED -> Icons.Default.DoneAll
        DeliveryState.WAITING, DeliveryState.SENDING, DeliveryState.SAVED -> Icons.Default.Schedule
        DeliveryState.EXPIRED, DeliveryState.FAILED -> Icons.Default.ErrorOutline
    }
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tone,
            modifier = Modifier.size(if (compact) 12.dp else 13.dp)
        )
        Spacer(modifier = Modifier.width(4.dp))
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

/** A quiet date separator in a conversation. */
@Composable
fun DateDivider(label: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .height(1.dp)
                .background(LatticeColors.Border)
        )
        Text(
            text = label,
            style = LatticeType.Caption.copy(fontSize = 11.sp),
            color = LatticeColors.TextTertiary,
            modifier = Modifier.padding(horizontal = 12.dp)
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .height(1.dp)
                .background(LatticeColors.Border)
        )
    }
}

/** Small section heading used by People, Groups and message details. */
@Composable
fun SectionHeading(title: String, trailing: String? = null) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = LatticeType.SectionLabel,
            color = LatticeColors.TextTertiary
        )
        if (trailing != null) {
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = trailing,
                style = LatticeType.Caption,
                color = LatticeColors.TextTertiary
            )
        }
    }
}

/** Compact status chip used for connection and verification labels. */
@Composable
fun StatusPill(text: String, tone: Color, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(LatticeShapes.Chip)
            .background(tone.copy(alpha = 0.10f))
            .border(1.dp, tone.copy(alpha = 0.24f), LatticeShapes.Chip)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(4.dp)
                .clip(CircleShape)
                .background(tone)
        )
        Spacer(modifier = Modifier.width(5.dp))
        Text(
            text = text,
            style = LatticeType.Caption.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium),
            color = tone,
            maxLines = 1
        )
    }
}
