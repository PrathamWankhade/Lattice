package mesh.ui.lattice

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import mesh.transport.FragmentProgressInfo
import mesh.transport.LiveNode
import mesh.transport.UiMessage
import kotlin.math.roundToInt

/** The hop budget every bundle starts with. */
private const val meshMaxHops = 7

/**
 * Conversation workspace.
 *
 * DTN state stays attached to its message as quiet metadata. There are no
 * separate packet cards competing with the conversation itself.
 */
@Composable
fun ThreadScreen(
    title: String,
    node: LiveNode?,
    messages: List<UiMessage>,
    onBack: () -> Unit,
    onSend: (String) -> Unit,
    resolveSender: (ByteArray) -> String? = { null },
    carriersFor: (String) -> Int = { 0 },
    fragment: FragmentProgressInfo? = null,
    modifier: Modifier = Modifier
) {
    val isGroup = node == null
    val tone = when {
        isGroup -> LatticeColors.Purple
        node!!.connected -> LatticeColors.Cyan
        else -> LatticeColors.Amber
    }
    val statusText = when {
        isGroup -> "Mesh broadcast · multi-hop"
        node!!.connected -> "Direct link · connected"
        else -> "Store-and-forward · awaiting contact"
    }

    val nowMs by produceState(initialValue = System.currentTimeMillis()) {
        while (true) {
            delay(LatticeMotion.ELAPSED_TICK_MS)
            value = System.currentTimeMillis()
        }
    }

    val carrierCount = remember(messages.size, messages.lastOrNull()?.id) {
        messages.lastOrNull { it.isOutgoing }?.let { carriersFor(it.id) } ?: 0
    }

    val haptics = rememberLatticeHaptics()
    var draft by remember { mutableStateOf("") }
    val listState = rememberLazyListState()

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            delay(60)
            val total = listState.layoutInfo.totalItemsCount
            if (total > 0) listState.animateScrollToItem(total - 1)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(LatticeColors.Canvas)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .clickable {
                            haptics.softTap()
                            onBack()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = LatticeColors.TextPrimary,
                        modifier = Modifier.size(21.dp)
                    )
                }
                Spacer(modifier = Modifier.width(2.dp))
                if (node != null) {
                    InitialsAvatar(
                        name = node.nickname,
                        tone = tone,
                        size = 42.dp,
                        online = node.connected
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(LatticeColors.Purple.copy(alpha = 0.16f))
                            .border(1.dp, LatticeColors.Purple.copy(alpha = 0.32f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Groups,
                            contentDescription = null,
                            tint = LatticeColors.Purple,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = LatticeType.Header.copy(fontSize = 17.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(1.dp))
                    Text(
                        text = statusText,
                        style = LatticeType.Caption,
                        color = LatticeColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (!isGroup && node?.hasLiveSignal == true) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(LatticeColors.SurfaceMid)
                            .border(1.dp, LatticeColors.Border, CircleShape)
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = "${node.rssi} dBm",
                            style = LatticeType.MonoMetric.copy(fontSize = 10.5.sp),
                            color = tone,
                            maxLines = 1
                        )
                    }
                }
            }
            HairlineDivider()
            ShimmerLine(
                active = messages.any { it.isOutgoing && !it.confirmed },
                modifier = Modifier.fillMaxWidth()
            )
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "privacy-note") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = null,
                        tint = LatticeColors.TextTertiary,
                        modifier = Modifier.size(11.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = "End-to-end encrypted • works without internet",
                        style = LatticeType.Caption,
                        color = LatticeColors.TextTertiary
                    )
                }
            }

            if (!isGroup && node != null) {
                item(key = "manifest") {
                    PacketManifest(
                        node = node,
                        latestId = messages.lastOrNull()?.id,
                        latestTs = messages.lastOrNull()?.timestampMs,
                        nowMs = nowMs,
                        carriers = carrierCount,
                        fragment = fragment
                    )
                }
            }

            if (messages.isEmpty()) {
                item(key = "empty-thread") {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 42.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(text = "Start the conversation", style = LatticeType.ItemTitle)
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = if (isGroup) {
                                "Your message will reach every connected node."
                            } else {
                                "If this node is offline, Lattice will deliver your message on your next contact."
                            },
                            style = LatticeType.BodySecondary,
                            color = LatticeColors.TextTertiary,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            } else {
                items(items = messages, key = { it.id + it.timestampMs }) { message ->
                    MessageBubble(
                        message = message,
                        nowMs = nowMs,
                        senderName = if (isGroup && !message.isOutgoing) {
                            resolveSender(message.senderEd)
                        } else {
                            null
                        }
                    )
                }
            }
        }

        Composer(
            draft = draft,
            onDraftChange = { draft = it },
            tone = tone,
            onSend = {
                val text = draft.trim()
                if (text.isNotEmpty()) {
                    haptics.softTap()
                    onSend(text)
                    draft = ""
                }
            }
        )
    }
}

@Composable
private fun MessageBubble(message: UiMessage, nowMs: Long, senderName: String? = null) {
    val outgoing = message.isOutgoing
    val targetTone = when {
        !outgoing -> LatticeColors.TextSecondary
        message.confirmed -> LatticeColors.Cyan
        else -> LatticeColors.Amber
    }
    val tone by animateColorAsState(
        targetValue = targetTone,
        animationSpec = tween(LatticeMotion.STATUS_MUTATION_MS, easing = LinearEasing),
        label = "bubbleTone"
    )
    // Asymmetric corners: the small corner sits at the sender's bottom edge,
    // the standard messenger bubble silhouette.
    val bubbleShape = RoundedCornerShape(
        topStart = 20.dp,
        topEnd = 20.dp,
        bottomStart = if (outgoing) 20.dp else 6.dp,
        bottomEnd = if (outgoing) 6.dp else 20.dp
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (outgoing) Arrangement.End else Arrangement.Start
    ) {
        Column(horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start) {
            Column(
                modifier = Modifier
                    .widthIn(max = 302.dp)
                    .clip(bubbleShape)
                    .background(
                        if (outgoing) LatticeColors.BubbleOutgoing else LatticeColors.SurfaceMid
                    )
                    .then(
                        if (outgoing) {
                            Modifier.border(
                                1.dp,
                                LatticeColors.Cyan.copy(alpha = 0.18f),
                                bubbleShape
                            )
                        } else {
                            Modifier
                        }
                    )
                    .padding(horizontal = 14.dp, vertical = 9.dp)
            ) {
                if (senderName != null) {
                    Text(
                        text = senderName,
                        style = LatticeType.Caption.copy(fontWeight = FontWeight.SemiBold),
                        color = LatticeColors.Purple
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                }
                Text(
                    text = message.body,
                    style = LatticeType.Body
                )
                // Time (and, for outgoing mail, the receipt state) lives inside
                // the bubble, Signal-style, so the column reads as pure chat.
                Spacer(modifier = Modifier.height(3.dp))
                Row(
                    modifier = Modifier.align(Alignment.End),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = formatClockTime(message.timestampMs),
                        style = LatticeType.Caption.copy(fontSize = 11.sp),
                        color = LatticeColors.TextTertiary
                    )
                    if (outgoing && message.confirmed) {
                        Spacer(modifier = Modifier.width(5.dp))
                        Icon(
                            imageVector = Icons.Default.DoneAll,
                            contentDescription = "Delivered",
                            tint = tone,
                            modifier = Modifier.size(14.dp)
                        )
                    } else if (outgoing) {
                        val remaining =
                            message.timestampMs + DTN_BUNDLE_LIFETIME_MS - nowMs
                        val fraction =
                            (remaining.toFloat() / DTN_BUNDLE_LIFETIME_MS.toFloat())
                                .coerceIn(0f, 1f)
                        Spacer(modifier = Modifier.width(6.dp))
                        TtlRing(fraction = fraction, color = tone, modifier = Modifier.size(12.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = formatRemaining(remaining),
                            style = LatticeType.MonoMetric.copy(fontSize = 10.5.sp),
                            color = if (remaining <= 0L) LatticeColors.Danger else tone
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TtlRing(fraction: Float, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val stroke = 1.2.dp.toPx()
        val radius = (size.minDimension - stroke) / 2f
        drawCircle(color = color.copy(alpha = 0.09f), radius = size.minDimension * 0.7f)
        drawCircle(color = color.copy(alpha = 0.20f), radius = radius, style = Stroke(width = stroke))
        drawArc(
            color = color,
            startAngle = -90f,
            sweepAngle = 360f * fraction,
            useCenter = false,
            topLeft = Offset(stroke / 2f, stroke / 2f),
            size = Size(size.width - stroke, size.height - stroke),
            style = Stroke(width = stroke)
        )
    }
}

private fun formatRemaining(remainingMs: Long): String {
    if (remainingMs <= 0L) return "Expired"
    val totalSeconds = remainingMs / 1_000L
    val hours = totalSeconds / 3_600L
    val minutes = (totalSeconds % 3_600L) / 60L
    return when {
        hours > 0L -> "${hours}h ${minutes}m remaining"
        minutes > 0L -> "${minutes}m remaining"
        else -> "${totalSeconds}s remaining"
    }
}

/**
 * The packet manifest.
 *
 * This is the hardware layer of the conversation: what kind of payload this
 * is, how it is signed, what state the custody is in and how far it has
 * travelled. Everything here is monospace because none of it is prose.
 */
@Composable
private fun PacketManifest(
    node: LiveNode,
    latestId: String?,
    latestTs: Long?,
    nowMs: Long,
    carriers: Int,
    fragment: FragmentProgressInfo? = null
) {
    val remaining = (latestTs ?: nowMs) + DTN_BUNDLE_LIFETIME_MS - nowMs
    val hops = if (node.connected) 1 else 2
    val direct = node.connected
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(LatticeColors.Amber.copy(alpha = 0.04f))
            .border(1.dp, LatticeColors.Amber.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "[PACKET MANIFEST ID: ${if (latestId != null) shortPacketId(latestId) else "#——"}]",
                style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
                color = LatticeColors.Amber,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "TYPE: ${if (direct) "Direct Link Payload" else "Store-and-Forward Data Payload"}",
            style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
            color = LatticeColors.TextTertiary
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = "CRYPTO: Ed25519 Signed",
            style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
            color = LatticeColors.TextTertiary
        )
        Spacer(modifier = Modifier.height(3.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "STATUS: ${if (direct) "Live Link • Awaiting Receipt" else "Awaiting Next Contact Encounter"}",
                style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
                color = LatticeColors.Amber,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(8.dp))
            StatusArc(color = LatticeColors.Amber, modifier = Modifier.size(12.dp))
        }
        Spacer(modifier = Modifier.height(7.dp))
        Text(
            text = "HOPS $hops/${meshMaxHops} • MTU 512B • PRIORITY ${if (direct) "NORMAL" else "BULK"}",
            style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
            color = LatticeColors.TextTertiary
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = "CUSTODY ${if (direct) "DIRECT" else "STORE-AND-FORWARD"} • TTL ${formatTtl(remaining)}",
            style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
            color = LatticeColors.Amber
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = "CARRIED BY $carriers ${if (carriers == 1) "PEER" else "PEERS"}",
            style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
            color = LatticeColors.TextTertiary
        )
        if (fragment != null) {
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = "FRAGMENTS ${fragment.received.size}/${fragment.total} RECEIVED • " +
                    "${fragment.missing.size} MISSING",
                style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
                color = LatticeColors.Cyan
            )
        }
    }
}

/**
 * A static three-quarter ring.
 *
 * The blueprint draws one next to the manifest status. It is deliberately not
 * animated: the interface uses a 1 px shimmer instead of spinners.
 */
@Composable
private fun StatusArc(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val stroke = 1.8.dp.toPx()
        val radius = (size.minDimension - stroke) / 2f
        drawArc(
            color = color,
            startAngle = -40f,
            sweepAngle = 280f,
            useCenter = false,
            topLeft = Offset(stroke / 2f, stroke / 2f),
            size = Size(size.width - stroke, size.height - stroke),
            style = Stroke(width = stroke)
        )
    }
}

@Composable
private fun Composer(draft: String, onDraftChange: (String) -> Unit, tone: Color, onSend: () -> Unit) {
    val enabled = draft.isNotBlank()
    val onTone = if (tone == LatticeColors.Purple) Color.White else Color.Black
    Column(modifier = Modifier.fillMaxWidth().background(LatticeColors.Canvas)) {
        HairlineDivider()
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(24.dp))
                    .background(LatticeColors.SurfaceMid)
                    .border(1.dp, LatticeColors.Border, RoundedCornerShape(24.dp))
                    .padding(horizontal = 17.dp, vertical = 12.dp)
            ) {
                if (draft.isEmpty()) {
                    Text(
                        text = "Message",
                        style = LatticeType.Body,
                        color = LatticeColors.TextTertiary
                    )
                }
                BasicTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    textStyle = LatticeType.Body,
                    cursorBrush = SolidColor(LatticeColors.Cyan),
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Spacer(modifier = Modifier.width(10.dp))
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(CircleShape)
                    .background(if (enabled) tone else LatticeColors.SurfaceHigh)
                    .clickable(enabled = enabled) { onSend() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.Send,
                    contentDescription = "Send message",
                    tint = if (enabled) onTone else LatticeColors.TextTertiary,
                    modifier = Modifier.size(19.dp)
                )
            }
        }
    }
}
