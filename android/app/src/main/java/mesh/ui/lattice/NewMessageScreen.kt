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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.LaunchedEffect
import mesh.transport.LiveNode
import mesh.transport.UiMessage

/**
 * New message composer chooser.
 *
 * Replaces the old shortcut that merely jumped to the People tab: a rounded
 * bottom sheet with a search field, circular avatars and presence at a glance.
 * Picking a contact opens the conversation directly; the group broadcast starts
 * the mesh-wide thread.
 */
@Composable
fun NewMessageOverlay(
    visible: Boolean,
    nodes: List<LiveNode>,
    messages: List<UiMessage>,
    groups: List<GroupChatSummary>,
    onDismiss: () -> Unit,
    onPickNode: (LiveNode) -> Unit,
    onPickGroup: (String) -> Unit,
    onNewGroup: () -> Unit
) {
    var query by remember(visible) { mutableStateOf("") }
    val keyboard = LocalSoftwareKeyboardController.current

    val filtered = remember(nodes, query) {
        val q = query.trim()
        if (q.isEmpty()) {
            nodes
        } else {
            nodes.filter { node ->
                node.nickname.contains(q, ignoreCase = true) ||
                    node.address.contains(q, ignoreCase = true) ||
                    hexShort(node.peerEd).contains(q, ignoreCase = true)
            }
        }
    }

    LaunchedEffect(visible) {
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
                            text = "NEW MESSAGE",
                            style = LatticeType.MonoLabel.copy(letterSpacing = 1.4.sp),
                            color = LatticeColors.Accent
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Start a conversation",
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
                            contentDescription = "Close new message",
                            tint = LatticeColors.TextSecondary,
                            gradient = false,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }

                NewMessageSearchField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)
                )

                Spacer(modifier = Modifier.height(8.dp))

                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(bottom = 20.dp)
                ) {
                    item(key = "groups-label") {
                        Text(
                            text = "GROUPS",
                            style = LatticeType.MonoLabel.copy(letterSpacing = 1.3.sp),
                            color = LatticeColors.TextTertiary,
                            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 6.dp)
                        )
                    }
                    items(
                        items = groups,
                        key = { "group-${it.id}" }
                    ) { group ->
                        NewMessageGroupRow(
                            title = group.name,
                            subtitle = "${memberCountLabel(group.memberCount)} · group chat",
                            iconGlyph = LatticeGlyph.GROUPS,
                            onClick = { onPickGroup(group.id) }
                        )
                    }
                    item(key = "new-group") {
                        NewMessageGroupRow(
                            title = "New group",
                            subtitle = "Create a group chat with selected devices",
                            iconGlyph = LatticeGlyph.ADD,
                            onClick = onNewGroup
                        )
                    }
                    item(key = "people-label") {
                        Text(
                            text = "DEVICES & CONTACTS",
                            style = LatticeType.MonoLabel.copy(letterSpacing = 1.3.sp),
                            color = LatticeColors.TextTertiary,
                            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 4.dp)
                        )
                    }
                    if (filtered.isEmpty()) {
                        item(key = "empty") {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 24.dp, vertical = 30.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = if (query.isBlank()) "No devices yet" else "No matching devices",
                                    style = LatticeType.ItemTitle,
                                    color = LatticeColors.TextPrimary
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = if (query.isBlank()) {
                                        "Bring another Lattice device within Bluetooth range to start chatting."
                                    } else {
                                        "Try another name or clear the search."
                                    },
                                    style = LatticeType.BodySecondary,
                                    color = LatticeColors.TextTertiary,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                                )
                            }
                        }
                    } else {
                        items(
                            items = filtered,
                            key = { it.address.ifEmpty { hexShort(it.peerEd, 16) } }
                        ) { node ->
                            NewMessageContactRow(
                                node = node,
                                messages = messages,
                                onClick = { onPickNode(node) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NewMessageSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(CircleShape)
            .background(LatticeColors.SurfaceMid)
            .border(1.dp, LatticeColors.Border, CircleShape)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        LatticeIcon(
            glyph = LatticeGlyph.SEARCH,
            contentDescription = null,
            tint = LatticeColors.TextTertiary,
            gradient = false,
            modifier = Modifier.size(19.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Box(modifier = Modifier.weight(1f)) {
            if (value.isEmpty()) {
                Text(
                    text = "Search devices or contacts",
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
                    .size(18.dp)
                    .clickable { onValueChange("") }
            )
        }
    }
}

@Composable
private fun NewMessageGroupRow(
    title: String,
    subtitle: String,
    iconGlyph: LatticeGlyph,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 20.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(46.dp)
                .clip(CircleShape)
                .background(LatticeColors.AccentGhost)
                .border(1.dp, LatticeColors.Accent.copy(alpha = 0.34f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            LatticeIcon(
                glyph = iconGlyph,
                contentDescription = null,
                active = true,
                gradient = true,
                modifier = Modifier.size(22.dp)
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = LatticeType.ItemTitle.copy(fontSize = 15.sp),
                color = LatticeColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = LatticeType.BodySecondary.copy(fontSize = 13.sp),
                color = LatticeColors.TextTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        LatticeIcon(
            glyph = LatticeGlyph.CHEVRON,
            contentDescription = null,
            tint = LatticeColors.TextTertiary,
            gradient = false,
            modifier = Modifier.size(18.dp)
        )
    }
}

@Composable
private fun NewMessageContactRow(
    node: LiveNode,
    messages: List<UiMessage>,
    onClick: () -> Unit
) {
    val tone = when {
        node.connected -> LatticeColors.Accent
        node.hasLiveSignal -> LatticeColors.AccentSoft
        else -> LatticeColors.TextSecondary
    }
    val latest = remember(messages, node.peerEd) {
        if (node.peerEd.isEmpty()) null
        else messages.lastOrNull { it.senderEd.contentEquals(node.peerEd) }
    }
    val availability = when {
        node.connected -> "Connected now · ready to message"
        node.hasLiveSignal -> "Nearby · connecting"
        else -> "Store-and-forward · ${formatRelativeTime(node.lastSeenAt)}"
    } + (latest?.let { " · ${if (it.isOutgoing) "You: " else ""}${LatticePayload.preview(it.body) ?: "Updated live location"}" }?.take(42) ?: "")

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 20.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        InitialsAvatar(
            name = node.nickname,
            tone = tone,
            size = 46.dp,
            online = node.connected
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = node.nickname,
                    style = LatticeType.ItemTitle.copy(fontSize = 15.sp),
                    color = LatticeColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (node.trustLevel >= 2) {
                    Spacer(modifier = Modifier.width(5.dp))
                    LatticeIcon(
                        glyph = LatticeGlyph.VERIFIED,
                        contentDescription = "Verified contact",
                        tint = LatticeColors.Accent,
                        gradient = false,
                        modifier = Modifier.size(14.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = availability,
                style = LatticeType.Caption.copy(fontSize = 11.sp),
                color = LatticeColors.TextTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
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
                node.hasLiveSignal -> LatticeColors.Accent
                else -> LatticeColors.TextTertiary
            }
        )
    }
}
