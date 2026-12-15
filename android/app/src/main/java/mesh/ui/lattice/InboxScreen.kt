package mesh.ui.lattice

import androidx.activity.compose.BackHandler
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
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.GpsFixed
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.HourglassBottom
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RocketLaunch
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Storage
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
 * Conversation hierarchy comes first: name, preview, then a single line of
 * hardware metadata. Rows are separated by hairlines rather than nested cards.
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
    onOpenIdentity: () -> Unit,
    onOpenProvisioning: () -> Unit,
    onScanQr: () -> Unit,
    onRefresh: () -> Unit,
    onRunGc: () -> Unit,
    onOpenRadar: () -> Unit,
    strategy: String,
    powerLabel: String,
    emergency: Boolean,
    onCycleStrategy: () -> Unit,
    onToggleEmergency: () -> Unit,
    onOpenLogs: () -> Unit,
    onOpenCustody: () -> Unit,
    onOpenSettings: () -> Unit,
    /** Nodes in the mesh group, counting this device. */
    groupMembers: Int = 0,
    /** Nodes that already hold the latest group message, counting this device. */
    groupCarriers: Int = 0,
    /** How many hops the group message has travelled. */
    groupHops: Int = 1
) {
    var menuOpen by remember { mutableStateOf(false) }
    // Back closes the menu instead of falling through to the activity.
    BackHandler(enabled = menuOpen) { menuOpen = false }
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

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            InboxHeader(
                onOpenRadar = onOpenRadar,
                menuOpen = menuOpen,
                onToggleMenu = { menuOpen = !menuOpen }
            )
            SearchField(value = search, onValueChange = onSearchChange)

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 108.dp)
            ) {
                item(key = "group") {
                    GroupRow(
                        messages = messages,
                        memberCount = if (groupMembers > 0) groupMembers else nodes.size + 1,
                        carriers = groupCarriers,
                        hops = groupHops,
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

        if (menuOpen) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable { menuOpen = false }
            )
            SystemMenu(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(end = 16.dp, top = 62.dp),
                onDismiss = { menuOpen = false },
                onOpenIdentity = { menuOpen = false; onOpenIdentity() },
                onOpenProvisioning = { menuOpen = false; onOpenProvisioning() },
                onScanQr = { menuOpen = false; onScanQr() },
                onRefresh = { menuOpen = false; onRefresh() },
                onRunGc = { menuOpen = false; onRunGc() },
                strategy = strategy,
                powerLabel = powerLabel,
                emergency = emergency,
                onCycleStrategy = { onCycleStrategy() },
                onToggleEmergency = { onToggleEmergency() },
                onOpenLogs = { menuOpen = false; onOpenLogs() },
                onOpenCustody = { menuOpen = false; onOpenCustody() },
                onOpenSettings = { menuOpen = false; onOpenSettings() }
            )
        }
    }
}

// ---------------------------------------------------------------------------
//  Header, system menu, discovery FAB
// ---------------------------------------------------------------------------

@Composable
private fun InboxHeader(
    onOpenRadar: () -> Unit,
    menuOpen: Boolean,
    onToggleMenu: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 18.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "LATTICE",
            style = LatticeType.Display.copy(
                fontWeight = FontWeight.Bold,
                fontSize = 24.sp,
                letterSpacing = (-0.6).sp
            ),
            color = LatticeColors.TextPrimary
        )
        Spacer(modifier = Modifier.weight(1f))
        Box(
            modifier = Modifier
                .size(40.dp)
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
        Spacer(modifier = Modifier.width(14.dp))
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .clickable { onToggleMenu() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.Settings,
                contentDescription = if (menuOpen) "Close menu" else "Open system menu",
                tint = LatticeColors.TextSecondary,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun SystemMenu(
    modifier: Modifier = Modifier,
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
    onOpenSettings: () -> Unit
) {
    Column(
        modifier = modifier
            .width(248.dp)
            .latticeSurface(
                shape = LatticeShapes.CardSmall,
                color = LatticeColors.SurfaceHigh,
                borderColor = LatticeColors.BorderStrong
            )
            .padding(5.dp)
    ) {
        MenuInfoRow("ROUTING", strategy.uppercase(), LatticeColors.Purple)
        MenuInfoRow("POWER", powerLabel, LatticeColors.Cyan)
        MenuRow(
            icon = Icons.Default.Hub,
            label = "Cycle routing strategy",
            tone = LatticeColors.Purple,
            onClick = onCycleStrategy
        )
        MenuRow(
            icon = Icons.Default.BatteryAlert,
            label = if (emergency) "Emergency boost: ON" else "Emergency boost: OFF",
            tone = LatticeColors.Amber,
            onClick = onToggleEmergency
        )
        MenuRow(
            icon = Icons.Default.Inventory2,
            label = "Custody queue",
            tone = LatticeColors.Amber,
            onClick = onOpenCustody
        )
        MenuRow(
            icon = Icons.Default.VerifiedUser,
            label = "Transmission log",
            tone = LatticeColors.Cyan,
            onClick = onOpenLogs
        )
        HairlineDivider(modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp))
        MenuRow(
            icon = Icons.Default.Key,
            label = "Identity & keys",
            tone = LatticeColors.Purple,
            onClick = onOpenIdentity
        )
        MenuRow(
            icon = Icons.Default.RocketLaunch,
            label = "Provisioning",
            tone = LatticeColors.Cyan,
            onClick = onOpenProvisioning
        )
        MenuRow(
            icon = Icons.Default.QrCodeScanner,
            label = "Verify QR",
            tone = LatticeColors.Cyan,
            onClick = onScanQr
        )
        MenuRow(
            icon = Icons.Default.Refresh,
            label = "Refresh nodes",
            tone = LatticeColors.TextSecondary,
            onClick = onRefresh
        )
        MenuRow(
            icon = Icons.Default.DeleteSweep,
            label = "Run DTN GC",
            tone = LatticeColors.TextSecondary,
            onClick = onRunGc
        )
        MenuRow(
            icon = Icons.Default.Settings,
            label = "All settings",
            tone = LatticeColors.TextSecondary,
            onClick = onOpenSettings
        )
        MenuRow(
            icon = Icons.Default.Close,
            label = "Close menu",
            tone = LatticeColors.TextTertiary,
            onClick = onDismiss
        )
    }
}

@Composable
private fun MenuInfoRow(label: String, value: String, tone: Color) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 11.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = LatticeType.MonoMetric.copy(fontSize = 9.sp),
            color = LatticeColors.TextTertiary
        )
        Spacer(modifier = Modifier.weight(1f))
        Text(
            text = value,
            style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
            color = tone,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun MenuRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    tone: Color,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(LatticeShapes.CardSmall)
            .clickable { onClick() }
            .padding(horizontal = 11.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(CircleShape)
                .background(tone.copy(alpha = 0.10f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tone,
                modifier = Modifier.size(16.dp)
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        Text(text = label, style = LatticeType.Caption, color = LatticeColors.TextPrimary)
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
                    text = "Search nodes, networks, or packets...",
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
    hops: Int,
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
                        text = "Mesh Group",
                        style = LatticeType.Caption,
                        color = LatticeColors.TextTertiary
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = latest?.let {
                        (if (it.isOutgoing) "You: " else "") + it.body
                    } ?: "Message every connected node",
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
            text = "${(progress * 100f).roundToInt()}% " +
                "${if (syncing) "Syncing" else "Synced"} via $hops Hop${if (hops == 1) "" else "s"}",
            style = LatticeType.MonoMetric,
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
    val pending = nodeMessages.filter { it.isOutgoing && !it.confirmed }
    val preview = latest?.let {
        (if (it.isOutgoing) "You: " else "") + it.body
    } ?: if (node.connected) "Connected and ready to message" else "Available through store-and-forward"
    val remaining = latest?.let {
        it.timestampMs + DTN_BUNDLE_LIFETIME_MS - nowMs
    } ?: DTN_BUNDLE_LIFETIME_MS
    val ttl = formatTtl(remaining).replace("h:", "h ").replace("m:", "m ")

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
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (node.connected) "Direct Relay" else "DTN Router",
                        style = LatticeType.Caption,
                        color = LatticeColors.TextTertiary
                    )
                }
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = preview,
                    style = LatticeType.BodySecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(5.dp))
                // Mesh telemetry stays as one quiet hardware line under the
                // preview, so the row reads like a messenger list first and a
                // DTN instrument second.
                if (node.connected) {
                    Text(
                        text = "RSSI ${if (node.hasLiveSignal) "${node.rssi} dBm" else "—"} · " +
                            "MTU 512B · " +
                            if (node.trustLevel >= 2) "Verified ✓" else "TOFU",
                        style = LatticeType.MonoMetric.copy(fontSize = 10.5.sp),
                        color = LatticeColors.TextTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.HourglassBottom,
                            contentDescription = null,
                            tint = LatticeColors.Amber,
                            modifier = Modifier.size(11.dp)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = "TTL: $ttl before packet drop",
                            style = LatticeType.MonoMetric.copy(fontSize = 10.5.sp),
                            color = LatticeColors.Amber,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.width(10.dp))
            Column(
                horizontalAlignment = Alignment.End,
                modifier = Modifier.padding(top = 3.dp)
            ) {
                Text(
                    text = if (latest != null) {
                        formatClockTime(latest.timestampMs)
                    } else {
                        formatRelativeTime(node.lastSeenAt)
                    },
                    style = LatticeType.Caption,
                    color = LatticeColors.TextTertiary
                )
                if (pending.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(if (node.connected) LatticeColors.Cyan else LatticeColors.Amber)
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "${pending.size}",
                            style = LatticeType.Caption.copy(
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            ),
                            color = Color.Black
                        )
                    }
                }
            }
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
