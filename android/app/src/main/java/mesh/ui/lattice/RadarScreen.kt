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
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.DrawStyle
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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
import kotlinx.coroutines.delay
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
    NodePresence.NEARBY -> LatticeColors.Accent
    NodePresence.CACHED -> LatticeColors.TextTertiary
}

/**
 * Interactive mesh topology on a geometric coordinate grid. Distance reflects
 * signal strength, line style reflects custody state, and every node remains
 * selectable. The graph is functional data visualization, not decorative radar.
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
    fragments: List<FragmentProgressInfo> = emptyList(),
    active: Boolean = true
) {
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var selected by remember { mutableStateOf<LiveNode?>(null) }

    LaunchedEffect(nodes) {
        val current = selected ?: return@LaunchedEffect
        selected = nodes.firstOrNull {
            it.peerEd.isNotEmpty() && it.peerEd.contentEquals(current.peerEd)
        }
    }

    // Motion only runs while the Network page is actually on screen, nodes are
    // present and the user has not asked for reduced motion. Leaving the tab
    // stops the frame loop entirely instead of burning CPU in the background.
    val animationsEnabled = rememberLatticeAnimationsEnabled()
    val animate = active && animationsEnabled && nodes.isNotEmpty()
    val pulse: Float
    val particle: Float
    if (animate) {
        val transition = rememberInfiniteTransition(label = "meshGrid")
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
        pulse = animatedPulse
        particle = animatedParticle
    } else {
        pulse = 0.5f
        particle = 0f
    }
    val dotLayout = remember(nodes, canvasSize) { computeLayout(nodes, canvasSize) }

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

            // A restrained 32 dp drafting grid replaces the generic radar rings.
            // Tokens follow the active palette so the blueprint stays readable on
            // both true black and true white, instead of hard-coded white ink.
            val gridInk = LatticeColors.TextPrimary.copy(alpha = 0.045f)
            val gridStep = 32.dp.toPx()
            var gridX = 0f
            while (gridX <= size.width) {
                drawLine(
                    color = gridInk,
                    start = Offset(gridX, 0f),
                    end = Offset(gridX, size.height),
                    strokeWidth = 1f
                )
                gridX += gridStep
            }
            var gridY = 0f
            while (gridY <= size.height) {
                drawLine(
                    color = gridInk,
                    start = Offset(0f, gridY),
                    end = Offset(size.width, gridY),
                    strokeWidth = 1f
                )
                gridY += gridStep
            }

            // Nested coordinate frames communicate relative signal distance.
            // With no nodes the canvas stays quiet so the empty state owns the
            // centre of the page.
            if (dotLayout.isNotEmpty()) {
                for (index in 1..4) {
                    val half = maxRadius * (index / 4f)
                    drawRect(
                        color = LatticeColors.TextPrimary.copy(
                            alpha = if (index == 4) 0.11f else 0.06f
                        ),
                        topLeft = Offset(center.x - half, center.y - half),
                        size = Size(half * 2f, half * 2f),
                        style = Stroke(width = 1f)
                    )
                }
                drawLine(
                    color = LatticeColors.Border.copy(alpha = 0.35f),
                    start = Offset(center.x - maxRadius, center.y),
                    end = Offset(center.x + maxRadius, center.y),
                    strokeWidth = 1f
                )
                drawLine(
                    color = LatticeColors.Border.copy(alpha = 0.35f),
                    start = Offset(center.x, center.y - maxRadius),
                    end = Offset(center.x, center.y + maxRadius),
                    strokeWidth = 1f
                )
            }

            dotLayout.forEachIndexed { index, dot ->
                val tone = toneOf(dot.node)
                val connected = dot.node.connected
                drawLine(
                    color = tone.copy(alpha = if (connected) 0.36f else 0.18f),
                    start = center,
                    end = dot.position,
                    strokeWidth = if (connected) 1.2f else 1f,
                    pathEffect = if (connected) null else PathEffect.dashPathEffect(
                        floatArrayOf(7f, 9f)
                    )
                )
                if (connected) {
                    val progress = (particle + index * 0.17f) % 1f
                    val packet = Offset(
                        center.x + (dot.position.x - center.x) * progress,
                        center.y + (dot.position.y - center.y) * progress
                    )
                    drawRect(
                        color = tone,
                        topLeft = Offset(packet.x - 2f, packet.y - 2f),
                        size = Size(4f, 4f)
                    )
                }
            }

            dotLayout.forEach { dot ->
                val tone = toneOf(dot.node)
                val selectedNode = selected?.peerEd?.isNotEmpty() == true &&
                    selected?.peerEd?.contentEquals(dot.node.peerEd) == true
                if (selectedNode) {
                    drawRect(
                        color = tone.copy(alpha = 0.10f),
                        topLeft = Offset(dot.position.x - 24.dp.toPx(), dot.position.y - 24.dp.toPx()),
                        size = Size(48.dp.toPx(), 48.dp.toPx())
                    )
                }
                val breath = if (animate) {
                    ((pulse + dot.angleRadians / (2f * PI.toFloat())) % 1f)
                        .coerceIn(0f, 1f)
                } else {
                    0.55f
                }
                if (animate || selectedNode) {
                    drawDiamond(
                        center = dot.position,
                        radius = (12f + breath * 6f).dp.toPx(),
                        brush = SolidColor(tone.copy(alpha = (1f - breath) * 0.30f)),
                        style = Stroke(width = 1f)
                    )
                }
                drawDiamond(
                    center = dot.position,
                    radius = 8.dp.toPx(),
                    brush = SolidColor(tone)
                )
                drawDiamond(
                    center = dot.position,
                    radius = 4.dp.toPx(),
                    brush = SolidColor(LatticeColors.Canvas)
                )
                if (dot.node.connected) {
                    drawRect(
                        color = tone,
                        topLeft = Offset(dot.position.x - 1.5.dp.toPx(), dot.position.y - 1.5.dp.toPx()),
                        size = Size(3.dp.toPx(), 3.dp.toPx())
                    )
                }
            }

            // This device: the brand mark is a filled diamond with an open centre.
            // Drawn only when there are nodes on the canvas; in the empty state the
            // onboarding-style empty card sits in the centre and must not collide
            // with a second, orange diamond behind its text.
            if (dotLayout.isNotEmpty()) {
                val brand = Brush.linearGradient(
                    colors = LatticeColors.Gradient,
                    start = center - Offset(16.dp.toPx(), 16.dp.toPx()),
                    end = center + Offset(16.dp.toPx(), 16.dp.toPx())
                )
                if (animate) {
                    drawDiamond(
                        center = center,
                        radius = (16f + pulse * 8f).dp.toPx(),
                        brush = SolidColor(
                            LatticeColors.Accent.copy(alpha = (1f - pulse).coerceIn(0f, 1f) * 0.34f)
                        ),
                        style = Stroke(width = 1f)
                    )
                }
                drawDiamond(center = center, radius = 12.dp.toPx(), brush = brand)
                drawDiamond(
                    center = center,
                    radius = 6.dp.toPx(),
                    brush = SolidColor(LatticeColors.Canvas)
                )
                drawDiamond(center = center, radius = 2.5.dp.toPx(), brush = brand)
            }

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
                val labelY = (dot.position.y + dy * 20f + 4f)
                    .coerceIn(14f, size.height - 22f)
                labelPaint.color = LatticeColors.TextPrimary.toArgb()
                drawContext.canvas.nativeCanvas.drawText(text, labelX, labelY, labelPaint)
            }

            if (dotLayout.isNotEmpty()) {
                drawRegistrationMark(size.width - 40f, size.height - 198f)
            }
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
                .padding(start = 20.dp, top = 88.dp)
        )

        if (nodes.isEmpty()) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                LatticeIcon(
                    glyph = LatticeGlyph.RADAR,
                    contentDescription = null,
                    active = true,
                    modifier = Modifier.size(32.dp)
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(text = "No nearby devices", style = LatticeType.ItemTitle)
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Keep Bluetooth on and bring another Lattice device within range.",
                    style = LatticeType.BodySecondary,
                    color = LatticeColors.TextTertiary,
                    textAlign = TextAlign.Center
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
                    text = if (nodes.isEmpty()) "SCANNING FOR NEARBY NODES" else "SELECT A NODE TO INSPECT",
                    style = LatticeType.MonoLabel.copy(fontSize = 9.sp),
                    color = LatticeColors.TextTertiary,
                    modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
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
    var refreshing by remember { mutableStateOf(false) }
    LaunchedEffect(refreshing) {
        if (refreshing) {
            delay(1_500L)
            refreshing = false
        }
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(LatticeColors.Canvas.copy(alpha = 0.94f))
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(LatticeShapes.CardSmall)
                .clickable { onClose() },
            contentAlignment = Alignment.Center
        ) {
            LatticeIcon(
                glyph = LatticeGlyph.BACK,
                contentDescription = "Close network",
                tint = LatticeColors.TextPrimary,
                gradient = false
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "MESH / LIVE TOPOLOGY",
                style = LatticeType.MonoLabel.copy(fontSize = 9.sp, letterSpacing = 1.2.sp),
                color = LatticeColors.TextSecondary
            )
            Spacer(modifier = Modifier.height(3.dp))
            Text(text = "Network", style = LatticeType.Header.copy(fontSize = 22.sp))
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = when {
                    directPeers > 0 -> "$directPeers connected · $nearbyPeers nearby"
                    nearbyPeers > 0 -> "$nearbyPeers nearby · no direct link yet"
                    else -> "Scanning for nearby devices"
                },
                style = LatticeType.Caption.copy(fontSize = 11.sp),
                color = LatticeColors.TextTertiary
            )
        }
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(LatticeShapes.CardSmall)
                .background(LatticeColors.AccentGhost)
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
                    contentDescription = "Scan again",
                    active = true,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
    }
}

@Composable
private fun RadarLegend(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(LatticeShapes.CardSmall)
            .background(LatticeColors.Panel.copy(alpha = 0.92f))
            .padding(horizontal = 10.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        LegendEntry("Connected", LatticeColors.Presence)
        LegendEntry("Nearby", LatticeColors.Accent)
        LegendEntry("Cached", LatticeColors.TextTertiary)
    }
}

@Composable
private fun LegendEntry(label: String, tone: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(modifier = Modifier.size(5.dp).background(tone))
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
                color = LatticeColors.Panel,
                borderColor = tone.copy(alpha = 0.28f)
            )
            .padding(16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            InitialsAvatar(
                name = node.nickname,
                tone = tone,
                size = 44.dp,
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
                        LatticeIcon(
                            glyph = LatticeGlyph.VERIFIED,
                            contentDescription = "Verified peer",
                            tint = LatticeColors.Accent,
                            gradient = false,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "${presence.label} · ${signalLabel(node)}",
                    style = LatticeType.Caption,
                    color = tone
                )
            }
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(LatticeShapes.CardSmall)
                    .clickable { onDismiss() },
                contentAlignment = Alignment.Center
            ) {
                LatticeIcon(
                    glyph = LatticeGlyph.CLOSE,
                    contentDescription = "Close details",
                    tint = LatticeColors.TextTertiary,
                    gradient = false,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            MiniMetric("Connection", if (node.connected) "Direct" else "Store & forward")
            MiniMetric("Identity", if (node.trustLevel >= 2) "Verified" else "Not verified")
            MiniMetric("Last seen", formatRelativeTime(node.lastSeenAt))
        }

        Spacer(modifier = Modifier.height(12.dp))
        LatticePrimaryButton(
            label = if (canMessage) "Message ${node.nickname}" else "Waiting for identity",
            glyph = LatticeGlyph.CHATS,
            enabled = canMessage,
            onClick = onOpen,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun MiniMetric(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Text(
            text = label.uppercase(),
            style = LatticeType.MonoLabel.copy(fontSize = 8.5.sp),
            color = LatticeColors.TextTertiary
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = value,
            style = LatticeType.Caption.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
            color = LatticeColors.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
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
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(LatticeShapes.CardSmall)
            .background(LatticeColors.Panel)
    ) {
        HairlineDivider()
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            MiniMetric("Nearby", "${nodes.size}", Modifier.weight(1f))
            MiniMetric("Waiting", "${health.queued}", Modifier.weight(1f))
            MiniMetric("Power", duty?.label ?: "—", Modifier.weight(1.25f))
            MiniMetric(
                "Links",
                "${convergence.count { it.available }}/${convergence.size}",
                Modifier.weight(1f)
            )
            if (fragments.isNotEmpty()) {
                MiniMetric("Transfers", "${fragments.size}", Modifier.weight(1f))
            }
        }
        HairlineDivider()
    }
}

private fun signalLabel(node: LiveNode): String = when {
    !node.hasLiveSignal -> "cached"
    node.rssi >= -65 -> "strong signal"
    node.rssi >= -80 -> "good signal"
    else -> "weak signal"
}

private fun DrawScope.drawDiamond(
    center: Offset,
    radius: Float,
    brush: Brush,
    style: DrawStyle = Fill
) {
    val path = Path().apply {
        moveTo(center.x, center.y - radius)
        lineTo(center.x + radius, center.y)
        lineTo(center.x, center.y + radius)
        lineTo(center.x - radius, center.y)
        close()
    }
    drawPath(path = path, brush = brush, style = style)
}

private fun DrawScope.drawRegistrationMark(centerX: Float, centerY: Float) {
    val arm = 14f
    val tone = LatticeColors.TextTertiary.copy(alpha = 0.55f)
    drawLine(tone, Offset(centerX - arm, centerY), Offset(centerX + arm, centerY), 1f)
    drawLine(tone, Offset(centerX, centerY - arm), Offset(centerX, centerY + arm), 1f)
    drawRect(
        color = tone,
        topLeft = Offset(centerX - 4f, centerY - 4f),
        size = Size(8f, 8f),
        style = Stroke(1f)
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
