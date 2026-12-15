package mesh.ui.lattice

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import mesh.transport.UiMessage
import kotlin.math.roundToInt

/**
 * Group overview. This is the only group in the current protocol build, so it
 * is presented as a destination with an honest delivery summary rather than a
 * fake list of rooms.
 */
@Composable
fun GroupsScreen(
    messages: List<UiMessage>,
    memberCount: Int,
    carriers: Int,
    onOpenGroup: () -> Unit,
    modifier: Modifier = Modifier
) {
    val expected = memberCount.coerceAtLeast(1)
    val held = carriers.coerceIn(0, expected)
    val latest = messages.lastOrNull()
    val progress = held.toFloat() / expected.toFloat()

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = "Groups", style = LatticeType.Display.copy(fontSize = 27.sp))
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = "Messages that travel across the mesh",
                    style = LatticeType.BodySecondary,
                    color = LatticeColors.TextTertiary
                )
            }
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(LatticeColors.PurpleGhost),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Groups,
                    contentDescription = null,
                    tint = LatticeColors.Purple,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 124.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "mesh-group") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .latticeSurface(
                            shape = LatticeShapes.Card,
                            color = LatticeColors.SurfaceLow,
                            borderColor = LatticeColors.Purple.copy(alpha = 0.22f)
                        )
                        .clickable { onOpenGroup() }
                        .padding(16.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(50.dp)
                                .clip(CircleShape)
                                .background(LatticeColors.PurpleGhost),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Groups,
                                contentDescription = null,
                                tint = LatticeColors.Purple,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "Operation Alpha",
                                    style = LatticeType.ItemTitle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                Spacer(modifier = Modifier.width(7.dp))
                                StatusPill(text = "Mesh group", tone = LatticeColors.Purple)
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "$expected members · private to this mesh",
                                style = LatticeType.Caption,
                                color = LatticeColors.TextTertiary
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))
                    Text(
                        text = latest?.let {
                            (if (it.isOutgoing) "You: " else "") + it.body
                        } ?: "No messages yet. Start a conversation with everyone nearby.",
                        style = LatticeType.BodySecondary,
                        color = LatticeColors.TextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    Spacer(modifier = Modifier.height(14.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Delivery",
                            style = LatticeType.Caption.copy(fontSize = 11.sp),
                            color = LatticeColors.TextTertiary
                        )
                        Spacer(modifier = Modifier.weight(1f))
                        Text(
                            text = if (held >= expected) {
                                "All members received"
                            } else {
                                "$held of $expected received"
                            },
                            style = LatticeType.Caption.copy(fontSize = 11.sp),
                            color = if (held >= expected) LatticeColors.Presence else LatticeColors.Cyan
                        )
                    }
                    Spacer(modifier = Modifier.height(7.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(CircleShape)
                            .background(LatticeColors.SurfaceHigh)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(progress.coerceIn(0f, 1f))
                                .clip(CircleShape)
                                .background(
                                    if (held >= expected) LatticeColors.Presence else LatticeColors.Cyan
                                )
                        )
                    }
                    Spacer(modifier = Modifier.height(7.dp))
                    Text(
                        text = if (held >= expected) {
                            "Delivered"
                        } else {
                            "${(progress * 100f).roundToInt()}% complete · continues in the background"
                        },
                        style = LatticeType.Caption.copy(fontSize = 10.sp),
                        color = LatticeColors.TextTertiary
                    )
                }
            }

            item(key = "group-note") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .latticeSurface(shape = LatticeShapes.Card)
                        .padding(14.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = null,
                            tint = LatticeColors.TextTertiary,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(7.dp))
                        Text(
                            text = "Encrypted for the group",
                            style = LatticeType.ItemTitle.copy(fontSize = 14.sp)
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Group messages are carried by nearby devices and delivered when members reconnect. The delivery bar reflects the members this device has seen carry the latest message.",
                        style = LatticeType.BodySecondary,
                        color = LatticeColors.TextSecondary
                    )
                }
            }

            item(key = "invite") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .latticeSurface(shape = LatticeShapes.Card)
                        .clickable { onOpenGroup() }
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(LatticeColors.CyanGhost),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.QrCode,
                            contentDescription = null,
                            tint = LatticeColors.Cyan,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Invite someone in person",
                            style = LatticeType.ItemTitle.copy(fontSize = 14.sp)
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Open the group to share its identity with a nearby device.",
                            style = LatticeType.BodySecondary,
                            color = LatticeColors.TextTertiary
                        )
                    }
                }
            }
        }
    }
}
