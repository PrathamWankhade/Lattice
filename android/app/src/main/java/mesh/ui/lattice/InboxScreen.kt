package mesh.ui.lattice

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.border
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.GpsFixed
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import mesh.transport.LiveNode
import mesh.transport.UiMessage
import kotlin.math.roundToInt

/**
 * Inbox & node feed.
 *
 * Conversation hierarchy comes first: name, preview, availability and a
 * plain-language delivery state. Rows are separated by hairlines rather than
 * nested cards, and packet telemetry stays in the thread's Message details.
 */
@Composable
fun InboxScreen(
    nodes: List<LiveNode>,
    messages: List<UiMessage>,
    search: String,
    onSearchChange: (String) -> Unit,
    onOpenGroup: () -> Unit,
    onOpenNode: (LiveNode) -> Unit,
    onPing: (LiveNode) -> Unit,
    onRouteCheck: (LiveNode) -> Unit,
    onIsolate: (LiveNode) -> Unit,
    onOpenRadar: () -> Unit,
    /** Nodes in the mesh group, counting this device. */
    groupMembers: Int = 0,
    /** Nodes that already hold the latest group message, counting this device. */
    groupCarriers: Int = 0
) {
    val filtered = remember(nodes, search) {
        if (search.isBlank()) {
            nodes
        } else {
            nodes.filter { node ->
                node.nickname.contains(search, ignoreCase = true) ||
                    node.address.contains(search, ignoreCase = true) ||
                    hexShort(node.peerEd).contains(search, ignoreCase = true)
            }
        }
    }

    val directPeers = nodes.count { it.connected }
    val nearbyPeers = nodes.count { it.hasLiveSignal }
    val waitingMessages = messages.count { it.isOutgoing && !it.confirmed }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            InboxHeader(onOpenRadar = onOpenRadar)
            SearchField(value = search, onValueChange = onSearchChange)
            NetworkStatusCard(
                directPeers = directPeers,
                nearbyPeers = nearbyPeers,
                waitingMessages = waitingMessages,
                onClick = onOpenRadar,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 8.dp)
            )

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 124.dp)
            ) {
                item(key = "group") {
                    GroupRow(
                        messages = messages,
                        memberCount = if (groupMembers > 0) groupMembers else nodes.size + 1,
                        carriers = groupCarriers,
                        onOpen = onOpenGroup
                    )
                }

                if (filtered.isEmpty()) {
                    item(key = "empty") { EmptyState(searching = search.isNotBlank()) }
                } else {
                    items(
                        items = filtered,
                        key = { it.address.ifEmpty { hexShort(it.peerEd, 16) } }
                    ) { node ->
                        SwipeRevealNodeRow(
                            node = node,
                            messages = messages,
                            onOpen = onOpenNode,
                            onPing = onPing,
                            onRouteCheck = onRouteCheck,
                            onIsolate = onIsolate
                        )
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
//  Header and search
// ---------------------------------------------------------------------------

@Composable
private fun InboxHeader(onOpenRadar: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 18.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column {
            Text(
                text = "Lattice",
                style = LatticeType.Display.copy(
                    fontWeight = FontWeight.Bold,
                    fontSize = 24.sp,
                    letterSpacing = (-0.6).sp
                ),
                color = LatticeColors.TextPrimary
            )
            Text(
                text = "Private mesh messaging",
                style = LatticeType.Caption.copy(fontSize = 11.sp),
                color = LatticeColors.TextTertiary
            )
        }
        Spacer(modifier = Modifier.weight(1f))
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .clickable { onOpenRadar() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.GpsFixed,
                contentDescription = "Network radar",
                tint = LatticeColors.TextSecondary,
                modifier = Modifier.size(21.dp)
            )
        }
    }
}

@Composable
private fun SearchField(value: String, onValueChange: (String) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(LatticeColors.SurfaceMid)
            .border(1.dp, LatticeColors.Border, RoundedCornerShape(24.dp))
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Default.Search,
            contentDescription = null,
            tint = LatticeColors.TextTertiary,
            modifier = Modifier.size(18.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Box(modifier = Modifier.weight(1f)) {
            if (value.isEmpty()) {
                Text(
                    text = "Search conversations, contacts and messages",
                    style = LatticeType.BodySecondary,
                    color = LatticeColors.TextTertiary,
                    maxLines = 1
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = LatticeType.Body,
                cursorBrush = SolidColor(LatticeColors.Cyan),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (value.isNotEmpty()) {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = "Clear search",
                tint = LatticeColors.TextTertiary,
                modifier = Modifier
                    .size(18.dp)
                    .clickable { onValueChange("") }
            )
        }
    }
}

/**
 * The mesh group row.
 *
 * The bar is the replication state of the latest group message: how much of
 * the group already holds a copy, counting this device. It is deliberately a
 * full-width rule with the label underneath — a bar squeezed next to its
 * label reads as a decoration rather than as a gauge. Both the rule and the
 * label sit in the text column, so they read as one measurement.
 */
@Composable
private fun GroupRow(
    messages: List<UiMessage>,
    memberCount: Int,
    carriers: Int,
    onOpen: () -> Unit
) {
    val latest = messages.lastOrNull()
    val expected = memberCount.coerceAtLeast(1)
    val held = carriers.coerceIn(0, expected)
    val progress = held.toFloat() / expected.toFloat()
    val syncing = progress < 1f

    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.985f else 1f,
        animationSpec = LatticeMotion.ElasticSqueeze,
        label = "groupSqueeze"
    )
    val haptics = rememberLatticeHaptics()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .background(LatticeColors.Canvas)
            .clickable(interactionSource = interaction, indication = null) {
                haptics.lightImpact()
                onOpen()
            }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            NodeAvatar(tone = LatticeColors.Cyan) {
                Icon(
                    imageVector = Icons.Default.Groups,
                    contentDescription = null,
                    tint = LatticeColors.Cyan,
                    modifier = Modifier.size(22.dp)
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
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "$expected members",
                        style = LatticeType.Caption,
                        color = LatticeColors.TextTertiary
                    )
                    if (latest != null) {
                        Spacer(modifier = Modifier.weight(1f))
                        Text(
                            text = formatClockTime(latest.timestampMs),
                            style = LatticeType.Caption,
                            color = LatticeColors.TextTertiary
                        )
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = latest?.let {
                        (if (it.isOutgoing) "You: " else "") + it.body
                    } ?: "Message everyone nearby",
                    style = LatticeType.BodySecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // Replication bar: a 2 dp rule, cyan up to the synced fraction.
        Box(
            modifier = Modifier
                .padding(start = 60.dp)
                .fillMaxWidth()
                .height(2.dp)
                .background(LatticeColors.SurfaceHigh)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(progress.coerceIn(0f, 1f))
                    .background(if (syncing) LatticeColors.Cyan else LatticeColors.TextTertiary)
            )
        }
        Text(
            text = if (syncing) {
                "$held of $expected members have this message · delivering in the background"
            } else {
                "Delivered to all $expected members"
            },
            style = LatticeType.Caption.copy(fontSize = 11.sp),
            color = if (syncing) LatticeColors.Cyan else LatticeColors.TextTertiary,
            modifier = Modifier.padding(start = 60.dp, top = 7.dp, bottom = 14.dp)
        )
        HairlineDivider(modifier = Modifier.padding(start = 60.dp))
    }
}

private val RevealWidth = 174.dp

@Composable
private fun SwipeRevealNodeRow(
    node: LiveNode,
    messages: List<UiMessage>,
    onOpen: (LiveNode) -> Unit,
    onPing: (LiveNode) -> Unit,
    onRouteCheck: (LiveNode) -> Unit,
    onIsolate: (LiveNode) -> Unit
) {
    val density = LocalDensity.current
    val revealPx = with(density) { RevealWidth.toPx() }
    val offset = remember(node.address, node.peerEd) { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val haptics = rememberLatticeHaptics()

    Box(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.matchParentSize(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(modifier = Modifier.width(RevealWidth).fillMaxHeight()) {
                SwipeAction(
                    label = "Ping",
                    color = LatticeColors.Cyan,
                    enabled = node.connected,
                    modifier = Modifier.weight(1f)
                ) {
                    scope.launch { offset.animateTo(0f, LatticeMotion.InertialFling) }
                    haptics.softTap()
                    onPing(node)
                }
                SwipeAction(
                    label = "Route",
                    color = LatticeColors.Purple,
                    enabled = true,
                    modifier = Modifier.weight(1f)
                ) {
                    scope.launch { offset.animateTo(0f, LatticeMotion.InertialFling) }
                    haptics.softTap()
                    onRouteCheck(node)
                }
                SwipeAction(
                    label = "Isolate",
                    color = LatticeColors.Danger,
                    enabled = true,
                    modifier = Modifier.weight(1f)
                ) {
                    scope.launch { offset.animateTo(0f, LatticeMotion.InertialFling) }
                    haptics.doubleSoftTap()
                    onIsolate(node)
                }
            }
        }

        Box(
            modifier = Modifier
                .offset { IntOffset(offset.value.roundToInt(), 0) }
                .pointerInput(node.address, node.peerEd) {
                    detectHorizontalDragGestures(
                        onDragStart = { haptics.softTap() },
                        onDragEnd = {
                            scope.launch {
                                val target = if (offset.value > revealPx * 0.4f) revealPx else 0f
                                offset.animateTo(target, LatticeMotion.InertialFling)
                            }
                        },
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            scope.launch {
                                offset.snapTo((offset.value + dragAmount).coerceIn(0f, revealPx))
                            }
                        }
                    )
                }
        ) {
            NodeRow(node = node, messages = messages, onClick = { onOpen(node) })
        }
    }
}

@Composable
private fun SwipeAction(
    label: String,
    color: Color,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .fillMaxHeight()
            .padding(horizontal = 2.dp, vertical = 8.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (enabled) color.copy(alpha = 0.10f) else LatticeColors.SurfaceLow)
            .clickable(enabled = enabled) { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = LatticeType.Caption.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
            color = if (enabled) color else LatticeColors.TextTertiary
        )
    }
}

@Composable
private fun NodeRow(node: LiveNode, messages: List<UiMessage>, onClick: () -> Unit) {
    val tone = if (node.connected) LatticeColors.Cyan else LatticeColors.Amber
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.985f else 1f,
        animationSpec = LatticeMotion.ElasticSqueeze,
        label = "nodeSqueeze"
    )
    val haptics = rememberLatticeHaptics()
    val nowMs by produceState(initialValue = System.currentTimeMillis()) {
        while (true) {
            delay(LatticeMotion.ELAPSED_TICK_MS)
            value = System.currentTimeMillis()
        }
    }

    val nodeMessages = remember(messages, node.peerEd) {
        if (node.peerEd.isEmpty()) emptyList()
        else messages.filter { it.senderEd.contentEquals(node.peerEd) }
    }
    val latest = nodeMessages.lastOrNull()
    val latestOutgoing = nodeMessages.lastOrNull { it.isOutgoing }
    val delivery = latestOutgoing?.let {
        when {
            it.confirmed -> DeliveryState.DELIVERED
            it.timestampMs + DTN_BUNDLE_LIFETIME_MS <= nowMs -> DeliveryState.EXPIRED
            node.connected -> DeliveryState.SENDING
            else -> DeliveryState.WAITING
        }
    }
    val preview = latest?.let {
        (if (it.isOutgoing) "You: " else "") + it.body
    } ?: if (node.connected) "Connected and ready to message" else "Available through store-and-forward"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .background(LatticeColors.Canvas)
            .clickable(interactionSource = interaction, indication = null) {
                haptics.lightImpact()
                onClick()
            }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 14.dp),
            verticalAlignment = Alignment.Top
        ) {
            InitialsAvatar(
                name = node.nickname,
                tone = tone,
                size = 48.dp,
                online = node.connected
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = node.nickname,
                        style = LatticeType.ItemTitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (node.trustLevel >= 2) {
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(
                            imageVector = Icons.Default.VerifiedUser,
                            contentDescription = "Verified contact",
                            tint = LatticeColors.Cyan,
                            modifier = Modifier.size(13.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    StatusPill(
                        text = when {
                            node.connected -> "Connected"
                            node.hasLiveSignal -> "Nearby"
                            else -> "Cached"
                        },
                        tone = when {
                            node.connected -> LatticeColors.Presence
                            node.hasLiveSignal -> LatticeColors.Amber
                            else -> LatticeColors.TextTertiary
                        }
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = preview,
                    style = LatticeType.BodySecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(5.dp))
                if (delivery != null) {
                    DeliveryIndicator(state = delivery, compact = true)
                } else {
                    Text(
                        text = if (node.connected) {
                            "Ready to message"
                        } else {
                            "Will send when a nearby device is available"
                        },
                        style = LatticeType.Caption.copy(fontSize = 10.5.sp),
                        color = LatticeColors.TextTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = if (latest != null) {
                    formatClockTime(latest.timestampMs)
                } else {
                    formatRelativeTime(node.lastSeenAt)
                },
                style = LatticeType.Caption,
                color = LatticeColors.TextTertiary,
                modifier = Modifier.padding(top = 3.dp)
            )
        }

        HairlineDivider(modifier = Modifier.padding(start = 60.dp))
    }
}

@Composable
private fun NodeAvatar(tone: Color, content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(tone.copy(alpha = 0.09f)),
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

@Composable
private fun MetricSeparator() {
    Text(
        text = "•",
        style = LatticeType.MonoMetric,
        color = LatticeColors.TextTertiary.copy(alpha = 0.55f),
        modifier = Modifier.padding(horizontal = 8.dp)
    )
}

@Composable
private fun EmptyState(searching: Boolean) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 36.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(LatticeColors.PurpleGhost),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.Bluetooth,
                contentDescription = null,
                tint = LatticeColors.Purple,
                modifier = Modifier.size(22.dp)
            )
        }
        Spacer(modifier = Modifier.height(14.dp))
        Text(
            text = if (searching) "No matching nodes" else "No nodes nearby yet",
            style = LatticeType.ItemTitle
        )
        Spacer(modifier = Modifier.height(5.dp))
        Text(
            text = if (searching) {
                "Try a different name or clear the search."
            } else {
                "Keep Bluetooth on and bring another Lattice device within range."
            },
            style = LatticeType.BodySecondary,
            color = LatticeColors.TextSecondary,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = "SCANNING • BLE 2.4 GHZ",
            style = LatticeType.MonoMetric,
            color = LatticeColors.TextTertiary
        )
    }
}
