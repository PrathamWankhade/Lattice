package mesh.ui.lattice

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import mesh.transport.LiveNode
import mesh.ui.bytesToHex
import kotlin.math.roundToInt

/**
 * Groups destination: lists every group the user belongs to (the built-in
 * mesh-wide broadcast group plus locally created groups) and opens each
 * group's own conversation.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun GroupsScreen(
    groups: List<GroupChatSummary>,
    nodes: List<LiveNode>,
    onOpenGroup: (String) -> Unit,
    onNewGroup: () -> Unit,
    threadMeta: Map<String, LatticeThreadMeta> = emptyMap(),
    onOpenGroupInfo: (String) -> Unit = {},
    onToggleGroupPin: (String) -> Unit = {},
    onClearGroup: (String) -> Unit = {},
    onDeleteGroup: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    var actionsGroup by remember { mutableStateOf<GroupChatSummary?>(null) }
    val visibleGroups = groups.filter { group ->
        val meta = threadMeta[LatticeChatMetaStore.groupKey(group.id)] ?: LatticeThreadMeta()
        meta.deletedAtMs == 0L ||
            (group.latestActivity?.timestampMs ?: 0L) > meta.deletedAtMs
    }.sortedWith(
        compareByDescending<GroupChatSummary> {
            threadMeta[LatticeChatMetaStore.groupKey(it.id)]?.pinned == true
        }.thenByDescending {
            it.latestActivity?.timestampMs ?: it.latest?.timestampMs ?: 0L
        }
    )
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
                LatticeIcon(
                    glyph = LatticeGlyph.GROUPS,
                    contentDescription = null,
                    active = true,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 124.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "new-group") {
                NewGroupCard(onClick = onNewGroup)
            }

            if (visibleGroups.isEmpty()) {
                item(key = "empty-groups") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .latticeSurface(shape = LatticeShapes.Card)
                            .padding(18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "No groups yet",
                            style = LatticeType.ItemTitle,
                            color = LatticeColors.TextPrimary
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Create a group to start a private chat with selected devices.",
                            style = LatticeType.BodySecondary,
                            color = LatticeColors.TextTertiary,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            } else {
                items(items = visibleGroups, key = { it.id }) { group ->
                    GroupCard(
                        group = group,
                        pinned = threadMeta[LatticeChatMetaStore.groupKey(group.id)]?.pinned == true,
                        onOpen = { onOpenGroup(group.id) },
                        onLongPress = { actionsGroup = group }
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
                        LatticeIcon(
                            glyph = LatticeGlyph.LOCK,
                            contentDescription = null,
                            tint = LatticeColors.TextTertiary,
                            gradient = false,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(7.dp))
                        Text(
                            text = "Separate conversations per group",
                            style = LatticeType.ItemTitle.copy(fontSize = 14.sp)
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Each group keeps its own chat and member list. Group messages are carried by nearby devices and delivered when members reconnect; the delivery bar reflects the members this device has seen carry the latest message.",
                        style = LatticeType.BodySecondary,
                        color = LatticeColors.TextSecondary
                    )
                }
            }
        }
    }

    actionsGroup?.let { group ->
        ChatActionsDialog(
            title = group.name,
            infoLabel = "Group info",
            pinned = threadMeta[LatticeChatMetaStore.groupKey(group.id)]?.pinned == true,
            onDismiss = { actionsGroup = null },
            onInfo = { onOpenGroupInfo(group.id) },
            onTogglePin = { onToggleGroupPin(group.id) },
            onClear = { onClearGroup(group.id) },
            onDelete = { onDeleteGroup(group.id) }
        )
    }
}

@Composable
private fun NewGroupCard(onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .latticeSurface(
                shape = LatticeShapes.Card,
                borderColor = LatticeColors.Accent.copy(alpha = 0.28f)
            )
            .clickable { onClick() }
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(CircleShape)
                .background(LatticeColors.AccentGhost),
            contentAlignment = Alignment.Center
        ) {
            LatticeIcon(
                glyph = LatticeGlyph.ADD,
                contentDescription = null,
                active = true,
                gradient = true,
                modifier = Modifier.size(22.dp)
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "New group",
                style = LatticeType.ItemTitle.copy(fontSize = 15.sp),
                color = LatticeColors.TextPrimary
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "Name a group and choose the devices to include",
                style = LatticeType.BodySecondary.copy(fontSize = 12.sp),
                color = LatticeColors.TextTertiary
            )
        }
        LatticeIcon(
            glyph = LatticeGlyph.CHEVRON,
            contentDescription = null,
            tint = LatticeColors.TextTertiary,
            gradient = false,
            modifier = Modifier.size(18.dp)
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GroupCard(
    group: GroupChatSummary,
    pinned: Boolean,
    onOpen: () -> Unit,
    onLongPress: () -> Unit
) {
    val latest = group.latest
    val expected = group.memberCount.coerceAtLeast(1)
    val held = group.carriers.coerceIn(0, expected)
    val progress = if (latest != null) held.toFloat() / expected.toFloat() else 0f
    val complete = latest != null && held >= expected
    val memberLine = buildString {
        append(memberCountLabel(expected))
        if (group.memberNames.isNotEmpty()) {
            append(" · ")
            append(group.memberNames.take(2).joinToString(", "))
            if (group.memberNames.size > 2) append(" +${group.memberNames.size - 2}")
        } else if (group.id == LatticeGroupStore.DEFAULT_GROUP_ID) {
            append(" · mesh broadcast")
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .latticeSurface(
                shape = LatticeShapes.Card,
                color = LatticeColors.SurfaceLow,
                borderColor = LatticeColors.Purple.copy(alpha = 0.22f)
            )
            .combinedClickable(onClick = onOpen, onLongClick = onLongPress)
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
                LatticeIcon(
                    glyph = LatticeGlyph.GROUPS,
                    contentDescription = null,
                    tint = LatticeColors.Purple,
                    gradient = false,
                    modifier = Modifier.size(24.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = group.name,
                        style = LatticeType.ItemTitle,
                        color = LatticeColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (pinned) {
                        Spacer(modifier = Modifier.width(5.dp))
                        LatticeIcon(
                            glyph = LatticeGlyph.PIN,
                            contentDescription = "Pinned group",
                            tint = LatticeColors.Accent,
                            gradient = false,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(7.dp))
                    StatusPill(
                        text = if (group.id == LatticeGroupStore.DEFAULT_GROUP_ID) "Mesh group" else "Group",
                        tone = LatticeColors.Purple
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = memberLine,
                    style = LatticeType.Caption,
                    color = LatticeColors.TextTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))
        Text(
            text = latest?.let {
                (if (it.isOutgoing) "You: " else "") +
                    (LatticePayload.activityPreview(it.body) ?: "Updated live location")
            } ?: "No messages yet. Tap to start this group's conversation.",
            style = LatticeType.BodySecondary,
            color = if (latest != null) LatticeColors.TextSecondary else LatticeColors.TextTertiary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )

        if (latest != null) {
            Spacer(modifier = Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Delivery",
                    style = LatticeType.Caption.copy(fontSize = 11.sp),
                    color = LatticeColors.TextTertiary
                )
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = if (complete) {
                        "All members received"
                    } else {
                        "$held of $expected received"
                    },
                    style = LatticeType.Caption.copy(fontSize = 11.sp),
                    color = if (complete) LatticeColors.Presence else LatticeColors.Cyan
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
                            if (complete) LatticeColors.Presence else LatticeColors.Cyan
                        )
                )
            }
            Spacer(modifier = Modifier.height(7.dp))
            Text(
                text = if (complete) {
                    "Delivered"
                } else {
                    "${(progress * 100f).roundToInt()}% complete · continues in the background"
                },
                style = LatticeType.Caption.copy(fontSize = 10.sp),
                color = LatticeColors.TextTertiary
            )
        } else {
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "Tap to open the group chat",
                style = LatticeType.Caption.copy(fontSize = 11.sp),
                color = LatticeColors.TextTertiary
            )
        }
    }
}

/**
 * Modal bottom sheet for creating a named group with a selected subset of
 * discovered devices. The group is persisted locally and gets its own chat.
 */
@Composable
fun CreateGroupOverlay(
    visible: Boolean,
    nodes: List<LiveNode>,
    onDismiss: () -> Unit,
    onCreate: (name: String, memberKeys: List<String>) -> Unit
) {
    var name by remember(visible) { mutableStateOf("") }
    var selectedKeys by remember(visible) { mutableStateOf(emptySet<String>()) }
    val keyboard = LocalSoftwareKeyboardController.current
    val canCreate = name.trim().isNotEmpty() && selectedKeys.isNotEmpty()

    androidx.compose.runtime.LaunchedEffect(visible) {
        if (!visible) keyboard?.hide()
    }

    Box(modifier = Modifier.fillMaxSize()) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(tween(240)),
            exit = fadeOut(tween(200))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LatticeColors.Scrim.copy(alpha = 0.62f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { onDismiss() }
            )
        }

        AnimatedVisibility(
            visible = visible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(
                animationSpec = tween(LatticeMotion.SHEET_MS, easing = LatticeMotion.FluidEase)
            ) { it } + fadeIn(tween(180)),
            exit = slideOutVertically(
                animationSpec = tween(260, easing = LatticeMotion.FluidExitEase)
            ) { it / 3 } + fadeOut(tween(160))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.88f)
                    .clip(LatticeShapes.Sheet)
                    .background(LatticeColors.Panel)
                    .border(1.dp, LatticeColors.Border, LatticeShapes.Sheet)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {}
                    .imePadding()
                    .navigationBarsPadding()
            ) {
                Box(
                    modifier = Modifier
                        .padding(top = 10.dp)
                        .align(Alignment.CenterHorizontally)
                        .width(38.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(LatticeColors.BorderStrong)
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 20.dp, end = 12.dp, top = 14.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "NEW GROUP",
                            style = LatticeType.MonoLabel.copy(letterSpacing = 1.4.sp),
                            color = LatticeColors.Accent
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Create a group",
                            style = LatticeType.Display.copy(fontSize = 24.sp, lineHeight = 29.sp),
                            color = LatticeColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .clickable { onDismiss() },
                        contentAlignment = Alignment.Center
                    ) {
                        LatticeIcon(
                            glyph = LatticeGlyph.CLOSE,
                            contentDescription = "Close new group",
                            tint = LatticeColors.TextSecondary,
                            gradient = false,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 4.dp)
                        .clip(LatticeShapes.Button)
                        .background(LatticeColors.SurfaceMid)
                        .border(1.dp, LatticeColors.Border, LatticeShapes.Button)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        if (name.isEmpty()) {
                            Text(
                                text = "Group name",
                                style = LatticeType.BodySecondary,
                                color = LatticeColors.TextTertiary,
                                maxLines = 1
                            )
                        }
                        BasicTextField(
                            value = name,
                            onValueChange = { name = it.take(48) },
                            singleLine = true,
                            textStyle = LatticeType.Body.copy(color = LatticeColors.TextPrimary),
                            cursorBrush = SolidColor(LatticeColors.Accent),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    if (name.isNotEmpty()) {
                        LatticeIcon(
                            glyph = LatticeGlyph.CLOSE,
                            contentDescription = "Clear group name",
                            tint = LatticeColors.TextTertiary,
                            gradient = false,
                            modifier = Modifier
                                .size(18.dp)
                                .clickable { name = "" }
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "SELECT MEMBERS",
                        style = LatticeType.MonoLabel.copy(letterSpacing = 1.3.sp),
                        color = LatticeColors.TextTertiary
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    if (selectedKeys.isNotEmpty()) {
                        Text(
                            text = "${selectedKeys.size} selected",
                            style = LatticeType.MonoLabel.copy(letterSpacing = 0.6.sp),
                            color = LatticeColors.Accent
                        )
                    }
                }

                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(bottom = 8.dp)
                ) {
                    if (nodes.isEmpty()) {
                        item(key = "no-devices") {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 24.dp, vertical = 26.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = "No devices discovered yet",
                                    style = LatticeType.ItemTitle,
                                    color = LatticeColors.TextPrimary
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "Bring another Lattice device within Bluetooth range, then reopen this sheet to add members.",
                                    style = LatticeType.BodySecondary,
                                    color = LatticeColors.TextTertiary,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    } else {
                        items(
                            items = nodes,
                            key = { node -> bytesToHex(node.peerEd).ifEmpty { node.address.ifEmpty { node.nickname } } }
                        ) { node ->
                            val key = bytesToHex(node.peerEd)
                            val selectable = key.isNotEmpty()
                            val selected = key in selectedKeys
                            CreateGroupMemberRow(
                                node = node,
                                selected = selected,
                                enabled = selectable,
                                onClick = {
                                    if (selectable) {
                                        selectedKeys = if (selected) {
                                            selectedKeys - key
                                        } else {
                                            selectedKeys + key
                                        }
                                    }
                                }
                            )
                        }
                    }
                }

                Text(
                    text = if (canCreate) {
                        "This group gets its own chat and member list."
                    } else {
                        "Add a group name and select at least one device."
                    },
                    style = LatticeType.Caption.copy(fontSize = 11.sp),
                    color = LatticeColors.TextTertiary,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)
                )

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 12.dp)
                        .height(50.dp)
                        .clip(LatticeShapes.Button)
                        .background(
                            if (canCreate) LatticeColors.BrandBrush
                            else SolidColor(LatticeColors.SurfaceMid)
                        )
                        .clickable(enabled = canCreate) {
                            onCreate(name.trim(), selectedKeys.toList())
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "CREATE GROUP",
                        style = LatticeType.MonoLabel.copy(
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.2.sp
                        ),
                        color = if (canCreate) LatticeColors.OnGradient else LatticeColors.TextTertiary
                    )
                }
            }
        }
    }
}

@Composable
private fun CreateGroupMemberRow(
    node: LiveNode,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val tone = when {
        !enabled -> LatticeColors.TextTertiary
        node.connected -> LatticeColors.Accent
        node.hasLiveSignal -> LatticeColors.AccentSoft
        else -> LatticeColors.TextSecondary
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 20.dp, vertical = 10.dp)
            .then(
                if (enabled) Modifier else Modifier.graphicsLayerAlpha(0.42f)
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        InitialsAvatar(
            name = node.nickname,
            tone = tone,
            size = 42.dp,
            online = node.connected
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = node.nickname,
                style = LatticeType.ItemTitle.copy(fontSize = 15.sp),
                color = LatticeColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = when {
                    node.connected -> "Connected now"
                    node.hasLiveSignal -> "Nearby · connecting"
                    else -> "Store-and-forward · ${formatRelativeTime(node.lastSeenAt)}"
                },
                style = LatticeType.Caption.copy(fontSize = 11.sp),
                color = LatticeColors.TextTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .background(if (selected) LatticeColors.AccentGhost else Color.Transparent)
                .border(
                    width = 1.dp,
                    color = if (selected) LatticeColors.Accent else LatticeColors.BorderStrong,
                    shape = CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            if (selected) {
                LatticeIcon(
                    glyph = LatticeGlyph.CHECK,
                    contentDescription = "Selected",
                    active = true,
                    gradient = true,
                    modifier = Modifier.size(15.dp)
                )
            }
        }
    }
}

private fun Modifier.graphicsLayerAlpha(alpha: Float): Modifier =
    this.then(Modifier.graphicsLayer { this.alpha = alpha })
