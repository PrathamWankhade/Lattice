package mesh.ui.lattice

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.animation.core.LinearEasing
import androidx.core.content.res.ResourcesCompat
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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

/**
 * Screen 2 — Network Radar.
 *
 * A spatial alternative to the inbox. Node distance from the centre maps
 * directly to real-time RSSI, and 1 px animated strands show data paths.
 */
@Composable
fun RadarScreen(
    nodes: List<LiveNode>,
    onSelectNode: (LiveNode) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    health: MeshHealthInfo = MeshHealthInfo(),
    duty: DutyPlanInfo? = null,
    convergence: List<LinkCapabilityInfo> = emptyList(),
    fragments: List<FragmentProgressInfo> = emptyList()
) {
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    val transition = rememberInfiniteTransition(label = "radar")
    val pulse by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(2_600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "pulse"
    )
    val particle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1_900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "particle"
    )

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

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(LatticeColors.Canvas)
    ) {
        Box(modifier = Modifier.weight(1f)) {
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
                                onSelectNode(hit.node)
                            }
                        }
                    }
            ) {
                val center = Offset(size.width / 2f, size.height / 2f)
                val maxRadius = min(size.width, size.height) * 0.40f

                // Faint coordinate rings.
                for (i in 1..6) {
                    drawCircle(
                        color = Color.White.copy(alpha = 0.07f),
                        radius = maxRadius * (i / 6f),
                        center = center,
                        style = Stroke(width = 1f)
                    )
                }

                // Data strands + moving particles.
                dotLayout.forEachIndexed { index, dot ->
                    val tone = toneColor(
                        if (dot.node.connected) LinkTone.DIRECT else LinkTone.DTN
                    )
                    drawLine(
                        color = tone.copy(alpha = 0.30f),
                        start = center,
                        end = dot.position,
                        strokeWidth = 1f
                    )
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

                // Node glyphs: soft halo, breathing ring, bright core.
                dotLayout.forEach { dot ->
                    val tone = toneColor(
                        if (dot.node.connected) LinkTone.DIRECT else LinkTone.DTN
                    )
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(tone.copy(alpha = 0.30f), Color.Transparent),
                            center = dot.position,
                            radius = 30.dp.toPx()
                        ),
                        radius = 30.dp.toPx(),
                        center = dot.position
                    )
                    val breath = ((pulse + dot.angleRadians / (2f * PI.toFloat())) % 1f).coerceIn(0f, 1f)
                    drawCircle(
                        color = tone.copy(alpha = (1f - breath) * 0.30f),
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
                val centerBreath = pulse
                drawCircle(
                    color = LatticeColors.Cyan.copy(alpha = (1f - centerBreath) * 0.35f),
                    radius = (11f + centerBreath * 11f).dp.toPx(),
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

                // North marker: a four-pointed star, the way a compass rose is
                // drawn. It anchors the canvas in the way the blueprint does.
                drawNorthMarker(size.width - 44f, size.height - 44f)
            }

            // Empty hint.
            if (nodes.isEmpty()) {
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(top = 180.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    MonoLabel("No contacts on the canvas")
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Keep nodes within BLE range.",
                        style = LatticeType.BodySecondary,
                        color = LatticeColors.TextTertiary
                    )
                }
            }

            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(18.dp)
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(LatticeColors.SurfaceLow.copy(alpha = 0.8f))
                    .clickable { onClose() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Close radar",
                    tint = LatticeColors.TextSecondary,
                    modifier = Modifier.size(16.dp)
                )
            }

            // Live DTN health strip. Kept in monospace because every value is
            // hardware or queue telemetry, not prose.
            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 18.dp, end = 18.dp, bottom = 18.dp)
            ) {
                Text(
                    text = "MESH HEALTH",
                    style = LatticeType.SectionLabel,
                    color = LatticeColors.TextTertiary
                )
                Spacer(modifier = Modifier.height(7.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    RadarMetric(
                        label = "CACHE",
                        value = formatBytes(health.queuedBytes),
                        tone = LatticeColors.Cyan
                    )
                    RadarMetric(
                        label = "QUEUED",
                        value = "${health.queued}",
                        tone = LatticeColors.TextSecondary
                    )
                    RadarMetric(
                        label = "CUSTODY",
                        value = "${health.custody}",
                        tone = LatticeColors.Amber
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    RadarMetric(
                        label = "MODE",
                        value = duty?.label ?: "—",
                        tone = LatticeColors.Purple
                    )
                    RadarMetric(
                        label = "ROUTE",
                        value = health.strategy.uppercase(),
                        tone = LatticeColors.TextSecondary
                    )
                    RadarMetric(
                        label = "LINKS",
                        value = "${convergence.count { it.available }}/${convergence.size}",
                        tone = LatticeColors.TextSecondary
                    )
                    RadarMetric(
                        label = "SEEN",
                        value = "${health.seen}",
                        tone = LatticeColors.TextTertiary
                    )
                }
                if (fragments.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        RadarMetric(
                            label = "FRAGMENTS",
                            value = fragments.sumOf { it.received.size }.toString(),
                            tone = LatticeColors.Cyan
                        )
                        RadarMetric(
                            label = "MISSING",
                            value = fragments.sumOf { it.missing.size }.toString(),
                            tone = LatticeColors.Amber
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RadarMetric(label: String, value: String, tone: Color) {    Column {
        Text(
            text = label,
            style = LatticeType.MonoMetric.copy(fontSize = 9.sp),
            color = LatticeColors.TextTertiary
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
            color = tone,
            maxLines = 1
        )
    }
}

/**
 * Draw a four-pointed compass star.
 *
 * The blueprint anchors the radar canvas with one. It is a static mark rather
 * than a rotating needle, because the canvas is a map of the mesh around this
 * device, not a heading indicator.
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
    val maxRadius = min(size.width, size.height) * 0.40f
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
