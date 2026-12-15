package mesh.ui.lattice

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.animation.core.animateFloat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import mesh.app.R

// ============================================================================
//  DESIGN TOKENS
// ============================================================================

/**
 * Lattice colour tokens.
 *
 * The canvas is pure OLED black so the bezels disappear and cards float. All
 * spatial separation is done with 1 px low-opacity inner borders, never with
 * drop shadows.
 */
object LatticeColors {
    val Canvas = Color(0xFF000000)

    val SurfaceLow = Color(0xFF0B0D10)
    val SurfaceMid = Color(0xFF12161C)
    val SurfaceHigh = Color(0xFF161A22)

    /** rgba(255,255,255,0.06) — the 1 px structural hairline. */
    val Border = Color(0x0FFFFFFF)
    val BorderStrong = Color(0x1FFFFFFF)

    val TextPrimary = Color(0xFFF2F5F8)
    val TextSecondary = Color(0xFF8A93A3)
    val TextTertiary = Color(0xFF5A6473)

    /** Electric Cyan: active Bluetooth / direct p2p links. */
    val Cyan = Color(0xFF00E5FF)
    val CyanDim = Color(0x3300E5FF)
    val CyanGhost = Color(0x1400E5FF)

    /** Phosphor Amber: DTN mode, cached store-and-forward payloads. */
    val Amber = Color(0xFFFFB300)
    val AmberDim = Color(0x33FFB300)
    val AmberGhost = Color(0x14FFB300)

    /** Proximity Purple: multi-hop mesh, bridges, discovery. */
    val Purple = Color(0xFF7C4DFF)
    val PurpleDim = Color(0x337C4DFF)
    val PurpleGhost = Color(0x147C4DFF)

    val Danger = Color(0xFFFF4D4F)
    val DangerDim = Color(0x33FF4D4F)

    /** Presence green: the active-peer dot, as in every established messenger. */
    val Presence = Color(0xFF34D17A)

    /**
     * Outgoing bubble fill: a deep cyan-tinted surface so sent messages read as
     * "mine" at a glance, the way WhatsApp dark uses a green tint.
     */
    val BubbleOutgoing = Color(0xFF0C2831)
}

/** Typography: Inter for copy, monospace for hardware metrics only. */
object LatticeType {
    /** Bundled Inter variable font; weight axes are applied by the platform. */
    private val Inter = FontFamily(
        Font(R.font.inter_variable, FontWeight.Normal),
        Font(R.font.inter_variable, FontWeight.Medium),
        Font(R.font.inter_variable, FontWeight.SemiBold),
        Font(R.font.inter_variable, FontWeight.Bold)
    )
    private val Sans = Inter
    private val Mono = FontFamily.Monospace

    val Display = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Medium,
        fontSize = 30.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.3).sp,
        color = LatticeColors.TextPrimary
    )

    val Header = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.2).sp,
        color = LatticeColors.TextPrimary
    )

    val Title = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 21.sp,
        letterSpacing = (-0.1).sp,
        color = LatticeColors.TextPrimary
    )

    /** Device / row name. Sans, semibold — never monospace. */
    val ItemTitle = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 21.sp,
        letterSpacing = (-0.2).sp,
        color = LatticeColors.TextPrimary
    )

    /** Grouped-list section header. Sans with tracking, not a terminal label. */
    val SectionLabel = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 1.1.sp,
        color = LatticeColors.TextTertiary
    )

    /** Primary reading size. 15sp is the established-messenger baseline. */
    val Body = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 21.sp,
        color = LatticeColors.TextPrimary
    )

    val BodySecondary = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 19.sp,
        color = LatticeColors.TextSecondary
    )

    val Caption = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.1.sp,
        color = LatticeColors.TextSecondary
    )

    /** Uppercase micro-label used above metrics. */
    val MonoLabel = TextStyle(
        fontFamily = Mono,
        fontWeight = FontWeight.Medium,
        fontSize = 10.sp,
        lineHeight = 13.sp,
        letterSpacing = 0.8.sp,
        color = LatticeColors.TextTertiary
    )

    /** 11–12 px hardware metrics (RSSI, hops, TTL, hashes). */
    val MonoMetric = TextStyle(
        fontFamily = Mono,
        fontWeight = FontWeight.Normal,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        letterSpacing = 0.2.sp,
        color = LatticeColors.TextSecondary
    )

    val MonoValue = TextStyle(
        fontFamily = Mono,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.2.sp,
        color = LatticeColors.TextPrimary
    )

    val MonoLarge = TextStyle(
        fontFamily = Mono,
        fontWeight = FontWeight.Medium,
        fontSize = 19.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.5.sp,
        color = LatticeColors.TextPrimary
    )
}

object LatticeShapes {
    val Card = RoundedCornerShape(16.dp)
    val CardSmall = RoundedCornerShape(12.dp)
    val Chip = RoundedCornerShape(999.dp)
    val Block = RoundedCornerShape(14.dp)
}

/**
 * Motion matrix — every active transition keeps inertia.
 */
object LatticeMotion {
    const val CARD_OPEN_MS = 280
    const val RADAR_DROP_MS = 320
    const val STATUS_MUTATION_MS = 220
    const val ELAPSED_TICK_MS = 1_000L

    /** cubic-bezier(0.2, 0.8, 0.2, 1) */
    val FluidEase = androidx.compose.animation.core.CubicBezierEasing(0.2f, 0.8f, 0.2f, 1f)

    /** Fluid spring (mass 1, damping 18). */
    val FluidSpring = androidx.compose.animation.core.spring<Float>(
        dampingRatio = 0.62f,
        stiffness = 420f
    )

    /** Elastic squeeze on press. */
    val ElasticSqueeze = androidx.compose.animation.core.spring<Float>(
        dampingRatio = 0.42f,
        stiffness = 520f
    )

    /** Inertial fling for swiped rows. */
    val InertialFling = androidx.compose.animation.core.spring<Float>(
        dampingRatio = 0.78f,
        stiffness = 240f
    )
}

private val LatticeColorScheme = darkColorScheme(
    primary = LatticeColors.Cyan,
    onPrimary = Color.Black,
    primaryContainer = LatticeColors.CyanDim,
    onPrimaryContainer = LatticeColors.Cyan,
    secondary = LatticeColors.Amber,
    onSecondary = Color.Black,
    secondaryContainer = LatticeColors.AmberDim,
    onSecondaryContainer = LatticeColors.Amber,
    tertiary = LatticeColors.Purple,
    onTertiary = Color.White,
    tertiaryContainer = LatticeColors.PurpleDim,
    onTertiaryContainer = LatticeColors.Purple,
    background = LatticeColors.Canvas,
    onBackground = LatticeColors.TextPrimary,
    surface = LatticeColors.SurfaceLow,
    onSurface = LatticeColors.TextPrimary,
    surfaceVariant = LatticeColors.SurfaceMid,
    onSurfaceVariant = LatticeColors.TextSecondary,
    outline = LatticeColors.BorderStrong,
    outlineVariant = LatticeColors.Border,
    error = LatticeColors.Danger,
    onError = Color.White,
    scrim = Color.Black
)

private val LatticeTypography = Typography(
    displayLarge = LatticeType.Display,
    headlineMedium = LatticeType.Header,
    titleLarge = LatticeType.Title,
    titleMedium = LatticeType.Title,
    bodyLarge = LatticeType.Body,
    bodyMedium = LatticeType.Body,
    bodySmall = LatticeType.BodySecondary,
    labelLarge = LatticeType.Caption,
    labelMedium = LatticeType.MonoLabel,
    labelSmall = LatticeType.MonoLabel
)

@Composable
fun LatticeTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = LatticeColorScheme,
        typography = LatticeTypography,
        shapes = androidx.compose.material3.Shapes(
            small = LatticeShapes.CardSmall,
            medium = LatticeShapes.Card,
            large = LatticeShapes.Block
        ),
        content = content
    )
}

// ============================================================================
//  HAPTICS
// ============================================================================

/**
 * Thin wrapper over the platform haptics engine. The spec asks for a light
 * impact on card touchdown and a double soft tap when a link shifts from cyan
 * (direct) to amber (DTN cached).
 */
class LatticeHaptics(private val view: View) {

    private fun perform(constant: Int) {
        view.performHapticFeedback(constant)
    }

    /** Light impact when a card is touched. */
    fun lightImpact() {
        perform(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                HapticFeedbackConstants.CONFIRM
            } else {
                HapticFeedbackConstants.VIRTUAL_KEY
            }
        )
    }

    /** Soft tap for state mutations. */
    fun softTap() {
        perform(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                HapticFeedbackConstants.KEYBOARD_TAP
            } else {
                HapticFeedbackConstants.VIRTUAL_KEY
            }
        )
    }

    /** Double soft tap on cyan -> amber fallback. */
    fun doubleSoftTap() {
        softTap()
        view.postDelayed({ softTap() }, 70L)
    }

    /** Subtle canvas vibration when Radar drops in. */
    fun canvasVibration() {
        perform(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                HapticFeedbackConstants.CLOCK_TICK
            } else {
                HapticFeedbackConstants.VIRTUAL_KEY
            }
        )
    }
}

@Composable
fun rememberLatticeHaptics(): LatticeHaptics {
    val view = LocalView.current
    return remember(view) { LatticeHaptics(view) }
}

// ============================================================================
//  PRIMITIVES
// ============================================================================

/** True-black surface with the 1 px inner border and no shadow. */
fun Modifier.latticeSurface(
    shape: Shape = LatticeShapes.Card,
    color: Color = LatticeColors.SurfaceLow,
    borderColor: Color = LatticeColors.Border
): Modifier = this
    .clip(shape)
    .background(color)
    .border(1.dp, borderColor, shape)

fun Modifier.hairlineTop(): Modifier = this.border(
    width = 1.dp,
    color = LatticeColors.Border,
    shape = RoundedCornerShape(0.dp)
)

/** Small uppercase monospace label. */
@Composable
fun MonoLabel(text: String, color: Color = LatticeColors.TextTertiary) {
    Text(text = text.uppercase(), style = LatticeType.MonoLabel, color = color)
}

/** Primary accent chip (DIRECT / DTN / RELAY). */
@Composable
fun AccentChip(
    text: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clip(LatticeShapes.Chip)
            .background(color.copy(alpha = 0.12f))
            .border(1.dp, color.copy(alpha = 0.35f), LatticeShapes.Chip)
            .padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(4.dp)
                .clip(CircleShape)
                .background(color)
        )
        Spacer(modifier = Modifier.width(5.dp))
        Text(
            text = text.uppercase(),
            style = LatticeType.MonoLabel.copy(letterSpacing = 0.9.sp),
            color = color
        )
    }
}

/** Pulsing status dot. */
@Composable
fun StatusDot(color: Color, modifier: Modifier = Modifier, pulse: Boolean = true) {
    val transition = androidx.compose.animation.core.rememberInfiniteTransition(label = "dot")
    val alpha by transition.animateFloat(
        initialValue = if (pulse) 0.35f else 1f,
        targetValue = 1f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
            animation = androidx.compose.animation.core.tween(1_400, easing = LatticeMotion.FluidEase),
            repeatMode = androidx.compose.animation.core.RepeatMode.Reverse
        ),
        label = "dotAlpha"
    )
    Box(
        modifier = modifier
            .size(7.dp)
            .clip(CircleShape)
            .background(color.copy(alpha = alpha))
    )
}

/** 1 px shimmer used in place of spinners. */
@Composable
fun ShimmerLine(
    active: Boolean,
    modifier: Modifier = Modifier,
    color: Color = LatticeColors.Cyan
) {
    if (!active) return
    val transition = androidx.compose.animation.core.rememberInfiniteTransition(label = "shimmer")
    val progress by transition.animateFloat(
        initialValue = -1f,
        targetValue = 2f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
            animation = androidx.compose.animation.core.tween(1_600, easing = androidx.compose.animation.core.LinearEasing)
        ),
        label = "shimmerProgress"
    )
    androidx.compose.foundation.Canvas(modifier = modifier.height(1.dp)) {
        val w = size.width
        val center = progress * w
        val brush = androidx.compose.ui.graphics.Brush.horizontalGradient(
            colors = listOf(Color.Transparent, color.copy(alpha = 0.9f), Color.Transparent),
            startX = center - w * 0.25f,
            endX = center + w * 0.25f
        )
        drawRect(brush = brush)
    }
}

/** Vertical hairline divider. */
@Composable
fun HairlineDivider(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(LatticeColors.Border)
    )
}

    /** Small monospace metric block: label above value. */
@Composable
fun MetricCell(label: String, value: String, valueColor: Color = LatticeColors.TextPrimary) {
    androidx.compose.foundation.layout.Column(
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        MonoLabel(label)
        Text(text = value, style = LatticeType.MonoValue, color = valueColor)
    }
}

/** Up to two-letter avatar monogram: "Node_Echo_Alpha" -> "NE", "Dave" -> "D". */
fun avatarInitials(name: String): String {
    val parts = name.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }
    if (parts.isEmpty()) return "?"
    return parts.take(2).joinToString("") { it.first().uppercaseChar().toString() }
}

/**
 * Initials avatar with a presence dot, in the established-messenger idiom.
 *
 * The disc is tinted with the link tone (cyan direct, amber DTN, purple mesh)
 * at low alpha; a connected peer gets the green presence dot bottom-right,
 * ringed in canvas black so it reads against any row background.
 */
@Composable
fun InitialsAvatar(
    name: String,
    tone: Color,
    modifier: Modifier = Modifier,
    size: androidx.compose.ui.unit.Dp = 48.dp,
    online: Boolean = false
) {
    Box(modifier = modifier.size(size), contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(CircleShape)
                .background(tone.copy(alpha = 0.16f))
                .border(1.dp, tone.copy(alpha = 0.32f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = avatarInitials(name),
                style = LatticeType.ItemTitle.copy(
                    fontSize = if (size >= 44.dp) 17.sp else 15.sp
                ),
                color = tone
            )
        }
        if (online) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size((size.value * 0.27f).dp)
                    .clip(CircleShape)
                    .background(LatticeColors.Presence)
                    .border(2.dp, LatticeColors.Canvas, CircleShape)
            )
        }
    }
}
