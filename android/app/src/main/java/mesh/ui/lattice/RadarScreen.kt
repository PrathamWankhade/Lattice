package mesh.ui.lattice

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.res.ResourcesCompat
import mesh.app.R
import mesh.transport.DutyPlanInfo
import mesh.transport.FragmentProgressInfo
import mesh.transport.LinkCapabilityInfo
import mesh.transport.LiveNode
import mesh.transport.MeshHealthInfo
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

private data class RadarDot(
    val node: LiveNode,
    val position: Offset,
    val angleRadians: Float
)

private enum class NodePresence(val label: String) {
    CONNECTED("Connected"),
    NEARBY("Nearby"),
    CACHED("Cached")
}

private fun presenceOf(node: LiveNode): NodePresence = when {
    node.connected -> NodePresence.CONNECTED
    node.hasLiveSignal -> NodePresence.NEARBY
    else -> NodePresence.CACHED
}

private fun toneOf(node: LiveNode): Color = when (presenceOf(node)) {
    NodePresence.CONNECTED -> LatticeColors.Presence
    NodePresence.NEARBY -> LatticeColors.Amber
    NodePresence.CACHED -> LatticeColors.TextTertiary
}

/**
 * Network explorer.
 *
 * The radar is a map, not a decorative animation: distance reflects signal
 * strength, colour reflects link state, tapping selects a device and the
 * selected device's human-readable details appear in a sheet at the bottom.
 */
@Composable
fun RadarScreen(
    nodes: List<LiveNode>,
    onOpenNode: (LiveNode) -> Unit,
    onClose: () -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    health: MeshHealthInfo = MeshHealthInfo(),
    duty: DutyPlanInfo? = null,
    convergence: List<LinkCapabilityInfo> = emptyList(),
    fragments: List<FragmentProgressInfo> = emptyList()
) {
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var selected by remember { mutableStateOf<LiveNode?>(null) }

    // Keep the inspector fresh as RSSI and link state change.
    LaunchedEffect(nodes) {
        val current = selected ?: return@LaunchedEffect
        selected = nodes.firstOrNull {
            it.peerEd.isNotEmpty() && it.peerEd.contentEquals(current.peerEd)
        }
    }

    val animationsEnabled = rememberLatticeAnimationsEnabled()
    val transition = rememberInfiniteTransition(label = "radar")
    val animatedPulse by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(2_600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "pulse"
    )
    val animatedParticle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1_900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "particle"
    )
    val pulse = if (animationsEnabled) animatedPulse else 0f
    val particle = if (animationsEnabled) animatedParticle else 0f

    val dotLayout = remember(nodes, canvasSize) {
        computeLayout(nodes, canvasSize)
    }

    val context = LocalContext.current
    val labelPaint = remember {
        Paint().apply {
            isAntiAlias = true
            typeface = ResourcesCompat.getFont(context, R.font.inter_variable) ?: Typeface.SANS_SERIF
        }
    }

    val directPeers = nodes.count { it.connected }
    val nearbyPeers = nodes.count { it.hasLiveSignal }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(LatticeColors.Canvas)
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { canvasSize = it }
                .pointerInput(dotLayout) {
                    detectTapGestures { tap ->
                        val hit = dotLayout.minByOrNull {
                            (it.position - tap).getDistance()
                        }
                        val hitRadius = 40.dp.toPx()
                        if (hit != null && (hit.position - tap).getDistance() <= hitRadius) {
                            selected = hit.node
                        }
                    }
                }
        ) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val maxRadius = min(size.width, size.height) * 0.38f

            // Faint coordinate rings.
            for (i in 1..6) {
                drawCircle(
                    color = Color.White.copy(alpha = 0.06f),
                    radius = maxRadius * (i / 6f),
                    center = center,
                    style = Stroke(width = 1f)
                )
            }

            // Data strands. Only a live link animates a packet; cached peers
            // are connected with a quiet dashed line.
            dotLayout.forEachIndexed { index, dot ->
                val tone = toneOf(dot.node)
                val connected = dot.node.connected
                drawLine(
                    color = tone.copy(alpha = if (connected) 0.34f else 0.16f),
                    start = center,
                    end = dot.position,
                    strokeWidth = if (connected) 1.2f else 1f,
                    pathEffect = if (connected) null else PathEffect.dashPathEffect(
                        floatArrayOf(8f, 9f)
                    )
                )
                if (connected) {
                    val t = (particle + index * 0.17f) % 1f
                    val p = Offset(
                        center.x + (dot.position.x - center.x) * t,
                        center.y + (dot.position.y - center.y) * t
                    )
                    drawCircle(color = tone, radius = 2.2f, center = p)
                    val trailA = (t - 0.05f).coerceAtLeast(0f)
                    val trail = Offset(
                        center.x + (dot.position.x - center.x) * trailA,
                        center.y + (dot.position.y - center.y) * trailA
                    )
                    drawCircle(color = tone.copy(alpha = 0.4f), radius = 1.2f, center = trail)
                }
            }

            // Node glyphs: soft halo, breathing ring, bright core.
            dotLayout.forEach { dot ->
                val tone = toneOf(dot.node)
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(tone.copy(alpha = 0.28f), Color.Transparent),
                        center = dot.position,
                        radius = 30.dp.toPx()
                    ),
                    radius = 30.dp.toPx(),
                    center = dot.position
                )
                val breath = ((pulse + dot.angleRadians / (2f * PI.toFloat())) % 1f)
                    .coerceIn(0f, 1f)
                drawCircle(
                    color = tone.copy(alpha = (1f - breath) * 0.28f),
                    radius = (11f + breath * 9f).dp.toPx(),
                    center = dot.position,
                    style = Stroke(width = 1f)
                )
                drawCircle(color = tone, radius = 7.dp.toPx(), center = dot.position)
                drawCircle(color = LatticeColors.Canvas, radius = 4.dp.toPx(), center = dot.position)
                drawCircle(color = tone, radius = 2.2.dp.toPx(), center = dot.position)
            }

            // Central device.
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(LatticeColors.Cyan.copy(alpha = 0.35f), Color.Transparent),
                    center = center,
                    radius = 34.dp.toPx()
                ),
                radius = 34.dp.toPx(),
                center = center
            )
            drawCircle(
                color = LatticeColors.Cyan.copy(alpha = (1f - pulse) * 0.35f),
                radius = (11f + pulse * 11f).dp.toPx(),
                center = center,
                style = Stroke(width = 1f)
            )
            drawCircle(color = LatticeColors.Cyan, radius = 8.dp.toPx(), center = center)
            drawCircle(color = LatticeColors.Canvas, radius = 5.dp.toPx(), center = center)
            drawCircle(color = LatticeColors.Cyan, radius = 2.8.dp.toPx(), center = center)

            // Labels.
            labelPaint.textSize = 11.sp.toPx()
            dotLayout.forEach { dot ->
                val dx = cos(dot.angleRadians)
                val dy = sin(dot.angleRadians)
                val text = dot.node.nickname.take(18)
                val textWidth = labelPaint.measureText(text)
                val padX = 8f
                var labelX = if (dx >= 0f) {
                    dot.position.x + 18f
                } else {
                    dot.position.x - 18f - textWidth
                }
                labelX = labelX.coerceIn(padX, (size.width - padX - textWidth).coerceAtLeast(padX))
                val labelY = (dot.position.y + dy * 18f + 4f)
                    .coerceIn(14f, size.height - 22f)

                labelPaint.color = LatticeColors.TextPrimary.toArgb()
                drawContext.canvas.nativeCanvas.drawText(text, labelX, labelY, labelPaint)
            }

            drawNorthMarker(size.width - 44f, size.height - 198f)
        }

        RadarHeader(
            directPeers = directPeers,
            nearbyPeers = nearbyPeers,
            onClose = onClose,
            onRefresh = onRefresh,
            modifier = Modifier.align(Alignment.TopStart)
        )

        RadarLegend(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = 18.dp, top = 76.dp)
        )

        if (nodes.isEmpty()) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "No nearby devices",
                    style = LatticeType.ItemTitle,
                    color = LatticeColors.TextPrimary
                )
                Spacer(modifier = Modifier.height(5.dp))
                Text(
                    text = "Keep Bluetooth on and bring another Lattice device within range.",
                    style = LatticeType.BodySecondary,
                    color = LatticeColors.TextTertiary
                )
            }
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, bottom = 94.dp)
        ) {
            val current = selected
            if (current != null) {
                NodeInspector(
                    node = current,
                    onOpen = { onOpenNode(current) },
                    onDismiss = { selected = null }
                )
                Spacer(modifier = Modifier.height(8.dp))
            } else {
                Text(
                    text = if (nodes.isEmpty()) "Scanning nearby devices" else "Tap a node to inspect it",
                    style = LatticeType.Caption,
                    color = LatticeColors.TextTertiary,
                    modifier = Modifier.padding(start = 4.dp, bottom = 7.dp)
                )
            }
            MeshHealthStrip(
                health = health,
                nodes = nodes,
                duty = duty,
                convergence = convergence,
                fragments = fragments
            )
        }
    }
}

@Composable
private fun RadarHeader(
    directPeers: Int,
    nearbyPeers: Int,
    onClose: () -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(LatticeColors.Canvas.copy(alpha = 0.90f))
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(LatticeColors.SurfaceLow)
                .clickable { onClose() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = "Close network",
                tint = LatticeColors.TextSecondary,
                modifier = Modifier.size(17.dp)
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = "Network", style = LatticeType.Header.copy(fontSize = 21.sp))
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = when {
                    directPeers > 0 -> "$directPeers connected · $nearbyPeers nearby"
                    nearbyPeers > 0 -> "$nearbyPeers nearby · no direct link yet"
                    else -> "Scanning for nearby devices"
                },
                style = LatticeType.Caption,
                color = LatticeColors.TextTertiary
            )
        }
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(LatticeColors.CyanGhost)
                .clickable { onRefresh() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.Refresh,
                contentDescription = "Scan again",
                tint = LatticeColors.Cyan,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun RadarLegend(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .latticeSurface(
                shape = LatticeShapes.Chip,
                color = LatticeColors.SurfaceLow.copy(alpha = 0.92f)
            )
            .padding(horizontal = 11.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        LegendEntry("Connected", LatticeColors.Presence)
        LegendEntry("Nearby", LatticeColors.Amber)
        LegendEntry("Cached", LatticeColors.TextTertiary)
    }
}

@Composable
private fun LegendEntry(label: String, tone: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(tone)
        )
        Spacer(modifier = Modifier.width(5.dp))
        Text(
            text = label,
            style = LatticeType.Caption.copy(fontSize = 10.sp),
            color = LatticeColors.TextSecondary
        )
    }
}

@Composable
private fun NodeInspector(
    node: LiveNode,
    onOpen: () -> Unit,
    onDismiss: () -> Unit
) {
    val presence = presenceOf(node)
    val tone = toneOf(node)
    val canMessage = node.peerEd.size == 32
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .latticeSurface(
                shape = LatticeShapes.Card,
                color = LatticeColors.SurfaceHigh,
                borderColor = tone.copy(alpha = 0.26f)
            )
            .padding(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            InitialsAvatar(
                name = node.nickname,
                tone = tone,
                size = 44.dp,
                online = node.connected
            )
            Spacer(modifier = Modifier.width(11.dp))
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
                        Spacer(modifier = Modifier.width(5.dp))
                        Icon(
                            imageVector = Icons.Default.VerifiedUser,
                            contentDescription = "Verified peer",
                            tint = LatticeColors.Cyan,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = "${presence.label} · ${signalLabel(node)}",
                    style = LatticeType.Caption,
                    color = tone
                )
            }
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .clickable { onDismiss() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Close details",
                    tint = LatticeColors.TextTertiary,
                    modifier = Modifier.size(15.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(11.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            MiniMetric("Connection", if (node.connected) "Direct" else "Store & forward")
            MiniMetric("Identity", if (node.trustLevel >= 2) "Verified" else "Not verified")
            MiniMetric("Last seen", formatRelativeTime(node.lastSeenAt))
        }

        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(if (canMessage) LatticeColors.Cyan else LatticeColors.SurfaceMid)
                .clickable(enabled = canMessage) { onOpen() },
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.ChatBubbleOutline,
                contentDescription = null,
                tint = if (canMessage) Color.Black else LatticeColors.TextTertiary,
                modifier = Modifier.size(15.dp)
            )
            Spacer(modifier = Modifier.width(7.dp))
            Text(
                text = if (canMessage) "Message ${node.nickname}" else "Waiting for identity",
                style = LatticeType.Caption.copy(fontWeight = FontWeight.SemiBold),
                color = if (canMessage) Color.Black else LatticeColors.TextTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun MiniMetric(label: String, value: String) {
    Column {
        Text(
            text = label,
            style = LatticeType.Caption.copy(fontSize = 9.5.sp),
            color = LatticeColors.TextTertiary
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            style = LatticeType.Caption.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
            color = LatticeColors.TextPrimary,
            maxLines = 1
        )
    }
}

@Composable
private fun MeshHealthStrip(
    health: MeshHealthInfo,
    nodes: List<LiveNode>,
    duty: DutyPlanInfo?,
    convergence: List<LinkCapabilityInfo>,
    fragments: List<FragmentProgressInfo>
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .latticeSurface(
                shape = LatticeShapes.CardSmall,
                color = LatticeColors.SurfaceLow.copy(alpha = 0.95f)
            )
            .padding(horizontal = 13.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        MiniMetric("Nearby", "${nodes.size}")
        Spacer(modifier = Modifier.width(18.dp))
        MiniMetric("Waiting", "${health.queued}")
        Spacer(modifier = Modifier.width(18.dp))
        MiniMetric("Power", duty?.label ?: "—")
        Spacer(modifier = Modifier.width(18.dp))
        MiniMetric(
            "Links",
            "${convergence.count { it.available }}/${convergence.size}"
        )
        if (fragments.isNotEmpty()) {
            Spacer(modifier = Modifier.width(18.dp))
            MiniMetric("Transfers", "${fragments.size}")
        }
    }
}

private fun signalLabel(node: LiveNode): String = when {
    !node.hasLiveSignal -> "cached"
    node.rssi >= -65 -> "strong signal"
    node.rssi >= -80 -> "good signal"
    else -> "weak signal"
}

/**
 * Draw a four-pointed compass star.
 *
 * The canvas is a map of the mesh around this device, not a heading indicator,
 * so the mark is static.
 */
private fun DrawScope.drawNorthMarker(centerX: Float, centerY: Float) {
    val arm = 16f
    val waist = 4.5f
    val path = Path().apply {
        moveTo(centerX, centerY - arm)
        quadraticBezierTo(centerX + waist * 0.35f, centerY - waist, centerX + arm, centerY)
        quadraticBezierTo(centerX + waist * 0.35f, centerY + waist * 0.35f, centerX, centerY + arm)
        quadraticBezierTo(centerX - waist * 0.35f, centerY + waist * 0.35f, centerX - arm, centerY)
        quadraticBezierTo(centerX - waist * 0.35f, centerY - waist, centerX, centerY - arm)
        close()
    }
    drawPath(
        path = path,
        color = LatticeColors.TextTertiary.copy(alpha = 0.55f),
        style = Stroke(width = 1.4f)
    )
}

private fun computeLayout(nodes: List<LiveNode>, size: IntSize): List<RadarDot> {
    if (size.width == 0 || size.height == 0) return emptyList()
    val center = Offset(size.width / 2f, size.height / 2f)
    val maxRadius = min(size.width, size.height) * 0.38f
    val count = max(1, nodes.size)

    return nodes.mapIndexed { index, node ->
        val factor = when {
            !node.hasLiveSignal -> 0.35f
            else -> ((node.rssi + 100f) / 60f).coerceIn(0f, 1f)
        }
        // Strong signal (close) sits nearer the centre.
        val radius = maxRadius * (1f - factor * 0.78f)
        val seed = (node.address + hexShort(node.peerEd, 16)).hashCode() and 0x7fffffff
        val jitter = ((seed % 100) / 100f - 0.5f) * 0.55f
        val angle = (index.toFloat() / count.toFloat()) * 2f * PI.toFloat() + jitter
        RadarDot(
            node = node,
            position = Offset(
                center.x + cos(angle) * radius,
                center.y + sin(angle) * radius
            ),
            angleRadians = angle
        )
    }
}
