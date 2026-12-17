package mesh.ui.lattice

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.border
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import mesh.ui.bytesToHex
import kotlin.math.roundToInt

/**
 * Inbox & node feed.
 *
 * Conversation hierarchy comes first: name, preview, availability and a
 * plain-language delivery state. Rows are separated by hairlines rather than
 * nested cards, and packet telemetry stays in the thread's Message details.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun InboxScreen(
    nodes: List<LiveNode>,
    messages: List<UiMessage>,
    groups: List<GroupChatSummary>,
    search: String,
    onSearchChange: (String) -> Unit,
    onOpenGroup: (String) -> Unit,
    onOpenNode: (LiveNode) -> Unit,
    onPing: (LiveNode) -> Unit,
    onRouteCheck: (LiveNode) -> Unit,
    onIsolate: (LiveNode) -> Unit,
    onOpenRadar: () -> Unit,
    onOpenSettings: () -> Unit,
    onRefresh: () -> Unit = {},
    threadMeta: Map<String, LatticeThreadMeta> = emptyMap(),
    onOpenNodeInfo: (LiveNode) -> Unit = {},
    onOpenGroupInfo: (String) -> Unit = {},
    onToggleNodePin: (LiveNode) -> Unit = {},
    onToggleGroupPin: (String) -> Unit = {},
    onClearNode: (LiveNode) -> Unit = {},
    onClearGroup: (String) -> Unit = {},
    onDeleteNode: (LiveNode) -> Unit = {},
    onDeleteGroup: (String) -> Unit = {}
) {
    fun nodeActivity(node: LiveNode): UiMessage? {
        val key = bytesToHex(node.peerEd)
        val cleared = threadMeta[LatticeChatMetaStore.nodeKey(key)]?.clearedAtMs ?: 0L
        return messages.lastOrNull {
            it.senderEd.contentEquals(node.peerEd) && it.timestampMs > cleared &&
                LatticePayload.activityPreview(it.body) != null
        }
    }
    val searched = remember(nodes, search) {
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
    val filtered = searched.filter { node ->
        val meta = threadMeta[LatticeChatMetaStore.nodeKey(bytesToHex(node.peerEd))]
            ?: LatticeThreadMeta()
        meta.deletedAtMs == 0L || (nodeActivity(node)?.timestampMs ?: 0L) > meta.deletedAtMs
    }.sortedWith(
        compareByDescending<LiveNode> {
            threadMeta[LatticeChatMetaStore.nodeKey(bytesToHex(it.peerEd))]?.pinned == true
        }.thenByDescending { nodeActivity(it)?.timestampMs ?: 0L }
    )
    val filteredGroups = groups.filter { group ->
        val matches = search.isBlank() || group.name.contains(search, ignoreCase = true) ||
            group.latestActivity?.body?.contains(search, ignoreCase = true) == true ||
            group.memberNames.any { it.contains(search, ignoreCase = true) }
        val meta = threadMeta[LatticeChatMetaStore.groupKey(group.id)] ?: LatticeThreadMeta()
        val activity = group.latestActivity?.takeIf { it.timestampMs > meta.clearedAtMs }
        matches && (meta.deletedAtMs == 0L || (activity?.timestampMs ?: 0L) > meta.deletedAtMs)
    }.sortedWith(
        compareByDescending<GroupChatSummary> {
            threadMeta[LatticeChatMetaStore.groupKey(it.id)]?.pinned == true
        }.thenByDescending {
            it.latestActivity?.takeIf { activity ->
                activity.timestampMs > (threadMeta[LatticeChatMetaStore.groupKey(it.id)]?.clearedAtMs ?: 0L)
            }?.timestampMs ?: 0L
        }
    )
    var nodeActions by remember { mutableStateOf<LiveNode?>(null) }
    var groupActions by remember { mutableStateOf<GroupChatSummary?>(null) }

    val directPeers = nodes.count { it.connected }
    val nearbyPeers = nodes.count { it.hasLiveSignal }
    val waitingMessages = messages.count { it.isOutgoing && !it.confirmed }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            InboxHeader(onOpenSettings = onOpenSettings, onRefresh = onRefresh)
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
                items(
                    items = filteredGroups,
                    key = { "group-${it.id}" }
                ) { group ->
                    GroupRow(
                        group = group,
                        pinned = threadMeta[LatticeChatMetaStore.groupKey(group.id)]?.pinned == true,
                        clearedAtMs = threadMeta[LatticeChatMetaStore.groupKey(group.id)]?.clearedAtMs ?: 0L,
                        onOpen = { onOpenGroup(group.id) },
                        onLongPress = { groupActions = group }
                    )
                }

                if (filtered.isEmpty() && filteredGroups.isEmpty()) {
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
                            onIsolate = onIsolate,
                            pinned = threadMeta[
                                LatticeChatMetaStore.nodeKey(bytesToHex(node.peerEd))
                            ]?.pinned == true,
                            clearedAtMs = threadMeta[
                                LatticeChatMetaStore.nodeKey(bytesToHex(node.peerEd))
                            ]?.clearedAtMs ?: 0L,
                            onLongPress = { nodeActions = node }
                        )
                    }
                }
            }
        }

        nodeActions?.let { node ->
            val key = LatticeChatMetaStore.nodeKey(bytesToHex(node.peerEd))
            ChatActionsDialog(
                title = node.nickname,
                infoLabel = "Contact info",
                pinned = threadMeta[key]?.pinned == true,
                onDismiss = { nodeActions = null },
                onInfo = { onOpenNodeInfo(node) },
                onTogglePin = { onToggleNodePin(node) },
                onClear = { onClearNode(node) },
                onDelete = { onDeleteNode(node) }
            )
        }
        groupActions?.let { group ->
            val key = LatticeChatMetaStore.groupKey(group.id)
            ChatActionsDialog(
                title = group.name,
                infoLabel = "Group info",
                pinned = threadMeta[key]?.pinned == true,
                onDismiss = { groupActions = null },
                onInfo = { onOpenGroupInfo(group.id) },
                onTogglePin = { onToggleGroupPin(group.id) },
                onClear = { onClearGroup(group.id) },
                onDelete = { onDeleteGroup(group.id) }
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChatActionsDialog(
    title: String,
    infoLabel: String,
    pinned: Boolean,
    onDismiss: () -> Unit,
    onInfo: () -> Unit,
    onTogglePin: () -> Unit,
    onClear: () -> Unit,
    onDelete: () -> Unit
) {
    fun run(action: () -> Unit) {
        onDismiss()
        action()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Column {
                TextButton(onClick = { run(onInfo) }) { Text(infoLabel) }
                TextButton(onClick = { run(onTogglePin) }) {
                    Text(if (pinned) "Unpin chat" else "Pin chat")
                }
                TextButton(onClick = { run(onClear) }) { Text("Clear chat history") }
                TextButton(onClick = { run(onDelete) }) {
                    Text("Delete chat", color = LatticeColors.Danger)
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

// ---------------------------------------------------------------------------
//  Header and search
// ---------------------------------------------------------------------------

@Composable
private fun InboxHeader(onOpenSettings: () -> Unit, onRefresh: () -> Unit) {
    var refreshing by remember { mutableStateOf(false) }
    LaunchedEffect(refreshing) {
        if (refreshing) {
            delay(1_200L)
            refreshing = false
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        LatticeBrand()
        Spacer(modifier = Modifier.weight(1f))
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(LatticeShapes.CardSmall)
                .clickable(enabled = !refreshing) {
                    refreshing = true
                    onRefresh()
                },
            contentAlignment = Alignment.Center
        ) {
            if (refreshing) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = LatticeColors.Accent
                )
            } else {
                LatticeIcon(
                    glyph = LatticeGlyph.REFRESH,
                    contentDescription = "Refresh conversations",
                    tint = LatticeColors.TextSecondary,
                    gradient = false,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(LatticeShapes.CardSmall)
                .clickable { onOpenSettings() },
            contentAlignment = Alignment.Center
        ) {
            LatticeIcon(
                glyph = LatticeGlyph.SETTINGS,
                contentDescription = "Open settings",
                tint = LatticeColors.TextSecondary,
                gradient = false,
                modifier = Modifier.size(24.dp)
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
            .clip(LatticeShapes.Button)
            .background(LatticeColors.Panel)
            .border(1.dp, LatticeColors.Border, LatticeShapes.Button)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        LatticeIcon(
            glyph = LatticeGlyph.SEARCH,
            contentDescription = null,
            tint = LatticeColors.TextTertiary,
            gradient = false,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Box(modifier = Modifier.weight(1f)) {
            if (value.isEmpty()) {
                Text(
                    text = "Search conversations and contacts",
                    style = LatticeType.BodySecondary,
                    color = LatticeColors.TextTertiary,
                    maxLines = 1
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = LatticeType.Body.copy(color = LatticeColors.TextPrimary),
                cursorBrush = SolidColor(LatticeColors.Accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (value.isNotEmpty()) {
            LatticeIcon(
                glyph = LatticeGlyph.CLOSE,
                contentDescription = "Clear search",
                tint = LatticeColors.TextTertiary,
                gradient = false,
                modifier = Modifier
                    .size(20.dp)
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
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GroupRow(
    group: GroupChatSummary,
    pinned: Boolean,
    clearedAtMs: Long,
    onOpen: () -> Unit,
    onLongPress: () -> Unit
) {
    val latest = group.latestActivity?.takeIf { it.timestampMs > clearedAtMs }
    val expected = group.memberCount.coerceAtLeast(1)
    val held = group.carriers.coerceIn(0, expected)
    val progress = if (latest != null) held.toFloat() / expected.toFloat() else 0f
    val syncing = latest != null && progress < 1f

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
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onClick = {
                    haptics.lightImpact()
                    onOpen()
                },
                onLongClick = {
                    haptics.lightImpact()
                    onLongPress()
                }
            )
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            NodeAvatar(tone = LatticeColors.Accent) {
                LatticeIcon(
                    glyph = LatticeGlyph.GROUPS,
                    contentDescription = null,
                    active = true,
                    modifier = Modifier.size(24.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = group.name,
                        style = LatticeType.ItemTitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (pinned) {
                        Spacer(modifier = Modifier.width(5.dp))
                        LatticeIcon(
                            glyph = LatticeGlyph.PIN,
                            contentDescription = "Pinned chat",
                            tint = LatticeColors.Accent,
                            gradient = false,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                    if (latest != null) {
                        Spacer(modifier = Modifier.width(8.dp))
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
                        val summary = LatticePayload.activityPreview(it.body) ?: "Updated live location"
                        (if (it.isOutgoing) "You: " else "") + summary
                    } ?: "No messages yet · tap to start the group chat",
                    style = LatticeType.BodySecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // The only accent in the row is the replication progress itself.
        if (latest != null) {
            Box(
                modifier = Modifier
                    .padding(start = 60.dp)
                    .fillMaxWidth()
                    .height(2.dp)
                    .background(LatticeColors.Border)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(progress.coerceIn(0f, 1f))
                        .background(
                            if (syncing) LatticeColors.BrandBrush
                            else androidx.compose.ui.graphics.SolidColor(LatticeColors.Presence)
                        )
                )
            }
            Text(
                text = if (syncing) {
                    if (expected == 1) {
                        "Waiting for the member to receive this message · delivering in the background"
                    } else {
                        "$held of $expected members have this message · delivering in the background"
                    }
                } else {
                    if (expected == 1) {
                        "Delivered to the member"
                    } else {
                        "Delivered to all $expected members"
                    }
                },
                style = LatticeType.Caption.copy(fontSize = 11.sp),
                color = if (syncing) LatticeColors.AccentSoft else LatticeColors.TextTertiary,
                modifier = Modifier.padding(start = 60.dp, top = 7.dp, bottom = 14.dp)
            )
        } else {
            Text(
                text = "${memberCountLabel(expected)} · start the conversation",
                style = LatticeType.Caption.copy(fontSize = 11.sp),
                color = LatticeColors.TextTertiary,
                modifier = Modifier.padding(start = 60.dp, top = 7.dp, bottom = 14.dp)
            )
        }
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
    onIsolate: (LiveNode) -> Unit,
    pinned: Boolean,
    clearedAtMs: Long,
    onLongPress: () -> Unit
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
                    color = LatticeColors.Accent,
                    enabled = node.connected,
                    modifier = Modifier.weight(1f)
                ) {
                    scope.launch { offset.animateTo(0f, LatticeMotion.InertialFling) }
                    haptics.softTap()
                    onPing(node)
                }
                SwipeAction(
                    label = "Route",
                    color = LatticeColors.AccentSoft,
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
            NodeRow(
                node = node,
                messages = messages,
                pinned = pinned,
                clearedAtMs = clearedAtMs,
                onClick = { onOpen(node) },
                onLongPress = onLongPress
            )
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NodeRow(
    node: LiveNode,
    messages: List<UiMessage>,
    pinned: Boolean,
    clearedAtMs: Long,
    onClick: () -> Unit,
    onLongPress: () -> Unit
) {
    val tone = when {
        node.connected -> LatticeColors.Accent
        node.hasLiveSignal -> LatticeColors.AccentSoft
        else -> LatticeColors.TextSecondary
    }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.985f else 1f,
        animationSpec = LatticeMotion.ElasticSqueeze,
        label = "nodeSqueeze"
    )
    val haptics = rememberLatticeHaptics()
    // Expiry only flips after 24 h, so a coarse minute tick is enough; a
    // per-second loop on every row caused needless list recomposition.
    val nowMs by produceState(initialValue = System.currentTimeMillis()) {
        while (true) {
            delay(60_000L)
            value = System.currentTimeMillis()
        }
    }

    val nodeMessages = remember(messages, node.peerEd, clearedAtMs) {
        if (node.peerEd.isEmpty()) emptyList()
        else messages.filter {
            it.senderEd.contentEquals(node.peerEd) && it.timestampMs > clearedAtMs
        }
    }
    val latest = nodeMessages.lastOrNull {
        LatticePayload.activityPreview(it.body) != null
    }
    val latestOutgoing = nodeMessages.lastOrNull {
        it.isOutgoing && LatticePayload.isRenderable(it.body)
    }
    val delivery = latestOutgoing?.let {
        when {
            it.confirmed -> DeliveryState.DELIVERED
            it.timestampMs + DTN_BUNDLE_LIFETIME_MS <= nowMs -> DeliveryState.EXPIRED
            node.connected -> DeliveryState.SENDING
            else -> DeliveryState.WAITING
        }
    }
    val preview = latest?.let {
        val summary = LatticePayload.activityPreview(it.body) ?: "Updated live location"
        (if (it.isOutgoing) "You: " else "") + summary
    } ?: if (node.connected) "Connected and ready to message" else "Available through store-and-forward"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .background(LatticeColors.Canvas)
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onClick = {
                    haptics.lightImpact()
                    onClick()
                },
                onLongClick = {
                    haptics.lightImpact()
                    onLongPress()
                }
            )
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 15.dp),
            verticalAlignment = Alignment.CenterVertically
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
                        modifier = Modifier.weight(1f)
                    )
                    if (pinned) {
                        Spacer(modifier = Modifier.width(5.dp))
                        LatticeIcon(
                            glyph = LatticeGlyph.PIN,
                            contentDescription = "Pinned chat",
                            tint = LatticeColors.Accent,
                            gradient = false,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                    if (node.trustLevel >= 2) {
                        Spacer(modifier = Modifier.width(4.dp))
                        LatticeIcon(
                            glyph = LatticeGlyph.VERIFIED,
                            contentDescription = "Verified contact",
                            tint = LatticeColors.Accent,
                            gradient = false,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (latest != null) {
                            formatClockTime(latest.timestampMs)
                        } else {
                            formatRelativeTime(node.lastSeenAt, nowMs)
                        },
                        style = LatticeType.Caption.copy(fontSize = 10.sp),
                        color = LatticeColors.TextTertiary
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = preview,
                    style = LatticeType.BodySecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(modifier = Modifier.weight(1f)) {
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
                    Spacer(modifier = Modifier.width(8.dp))
                    StatusPill(
                        text = when {
                            node.connected -> "Connected"
                            node.hasLiveSignal -> "Nearby"
                            else -> "Cached"
                        },
                        tone = when {
                            node.connected -> LatticeColors.Presence
                            node.hasLiveSignal -> LatticeColors.Accent
                            else -> LatticeColors.TextTertiary
                        }
                    )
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
            .clip(LatticeShapes.Card)
            .background(LatticeColors.Panel)
            .border(1.dp, tone.copy(alpha = 0.28f), LatticeShapes.Card),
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
                .clip(LatticeShapes.Card)
                .background(LatticeColors.Panel)
                .border(1.dp, LatticeColors.Border, LatticeShapes.Card),
            contentAlignment = Alignment.Center
        ) {
            LatticeIcon(
                glyph = LatticeGlyph.RADAR,
                contentDescription = null,
                active = true,
                modifier = Modifier.size(24.dp)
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
