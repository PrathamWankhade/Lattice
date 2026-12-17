package mesh.ui.lattice

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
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
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import mesh.app.R

// ============================================================================
//  DESIGN TOKENS
// ============================================================================

/**
 * One semantic palette, rendered twice: Obsidian (true black) and Daybreak
 * (true white). The structure, geometry and the single warm gradient stay the
 * same; only the ink inverts, with presence/danger/warm tones deepened enough
 * to hold contrast on white.
 */
@Immutable
data class LatticePalette(
    val dark: Boolean,
    val canvas: Color,
    val panel: Color,
    val surfaceLow: Color,
    val surfaceMid: Color,
    val surfaceHigh: Color,
    val border: Color,
    val borderStrong: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val gradientStart: Color,
    val gradientWarm: Color,
    val gradientOrange: Color,
    val gradientEnd: Color,
    val accent: Color,
    val accentSoft: Color,
    val accentDim: Color,
    val accentGhost: Color,
    val amber: Color,
    val amberDim: Color,
    val amberGhost: Color,
    val danger: Color,
    val dangerDim: Color,
    val presence: Color,
    val bubbleOutgoing: Color,
    val onGradient: Color,
    val scrim: Color
) {
    val gradient: List<Color>
        get() = listOf(gradientStart, gradientWarm, gradientOrange, gradientEnd)
    val brandBrush: Brush
        get() = Brush.linearGradient(gradient)
    val brandBorderBrush: Brush
        get() = Brush.linearGradient(gradient.map { it.copy(alpha = 0.62f) })
}

/** Obsidian Grid: true black first, with only three quiet elevation levels. */
val DarkLatticePalette = LatticePalette(
    dark = true,
    canvas = Color(0xFF000000),
    panel = Color(0xFF0B0B0E),
    surfaceLow = Color(0xFF101014),
    surfaceMid = Color(0xFF111115),
    surfaceHigh = Color(0xFF17171C),
    border = Color(0xFF242429),
    borderStrong = Color(0xFF3A3A42),
    textPrimary = Color(0xFFF5F5F5),
    textSecondary = Color(0xFF85858F),
    textTertiary = Color(0xFF5D5D66),
    gradientStart = Color(0xFFFFE36A),
    gradientWarm = Color(0xFFFFB13B),
    gradientOrange = Color(0xFFFF7A24),
    gradientEnd = Color(0xFFFF541D),
    accent = Color(0xFFFF7A24),
    accentSoft = Color(0xFFFFB13B),
    accentDim = Color(0x33FF7A24),
    accentGhost = Color(0x14FF7A24),
    amber = Color(0xFFFF8A24),
    amberDim = Color(0x33FF8A24),
    amberGhost = Color(0x14FF8A24),
    danger = Color(0xFFFF746C),
    dangerDim = Color(0x33FF746C),
    presence = Color(0xFF72D6A0),
    bubbleOutgoing = Color(0xFF0B0B0E),
    onGradient = Color(0xFF0A0703),
    scrim = Color(0xFF000000)
)

/** Daybreak Grid: identical structure on a true white foundation. */
val LightLatticePalette = LatticePalette(
    dark = false,
    canvas = Color(0xFFFFFFFF),
    panel = Color(0xFFF6F6F8),
    surfaceLow = Color(0xFFF3F3F6),
    surfaceMid = Color(0xFFEDEDF1),
    surfaceHigh = Color(0xFFE5E5EA),
    border = Color(0xFFE2E2E8),
    borderStrong = Color(0xFFC6C6D0),
    textPrimary = Color(0xFF101014),
    textSecondary = Color(0xFF575763),
    textTertiary = Color(0xFF868692),
    // Same warm identity, slightly deeper at the yellow end so active icons
    // and bars still read against white.
    gradientStart = Color(0xFFFFC53D),
    gradientWarm = Color(0xFFFFA021),
    gradientOrange = Color(0xFFFF7A24),
    gradientEnd = Color(0xFFF2541A),
    accent = Color(0xFFF26A14),
    accentSoft = Color(0xFFD96A00),
    accentDim = Color(0x26FF7A24),
    accentGhost = Color(0x16FF7A24),
    amber = Color(0xFFC25E00),
    amberDim = Color(0x26D97200),
    amberGhost = Color(0x14D97200),
    danger = Color(0xFFC9372C),
    dangerDim = Color(0x26C9372C),
    presence = Color(0xFF17875A),
    bubbleOutgoing = Color(0xFFFFFFFF),
    onGradient = Color(0xFF120C05),
    scrim = Color(0xFF000000)
)

/**
 * Lattice colour tokens, read from whichever palette is active.
 *
 * The backing holder is a snapshot state, so any composable, draw lambda or
 * Canvas that reads a token is invalidated automatically when the palette
 * changes ? including while the palette animates between black and white.
 */
object LatticeColors {
    internal val paletteState = mutableStateOf(DarkLatticePalette)

    internal fun setPalette(palette: LatticePalette) {
        if (paletteState.value != palette) paletteState.value = palette
    }

    /** True while the active palette is the Obsidian dark appearance. */
    val Dark: Boolean get() = paletteState.value.dark
    val Canvas: Color get() = paletteState.value.canvas
    val Panel: Color get() = paletteState.value.panel
    val SurfaceLow: Color get() = paletteState.value.surfaceLow
    val SurfaceMid: Color get() = paletteState.value.surfaceMid
    val SurfaceHigh: Color get() = paletteState.value.surfaceHigh

    val Border: Color get() = paletteState.value.border
    val BorderStrong: Color get() = paletteState.value.borderStrong

    val TextPrimary: Color get() = paletteState.value.textPrimary
    val TextSecondary: Color get() = paletteState.value.textSecondary
    val TextTertiary: Color get() = paletteState.value.textTertiary

    /** The one official Lattice gradient, reserved for identity and key actions. */
    val GradientStart: Color get() = paletteState.value.gradientStart
    val GradientWarm: Color get() = paletteState.value.gradientWarm
    val GradientOrange: Color get() = paletteState.value.gradientOrange
    val GradientEnd: Color get() = paletteState.value.gradientEnd
    val Gradient: List<Color> get() = paletteState.value.gradient
    val BrandBrush: Brush get() = paletteState.value.brandBrush
    val BrandBorderBrush: Brush get() = paletteState.value.brandBorderBrush

    val Accent: Color get() = paletteState.value.accent
    val AccentSoft: Color get() = paletteState.value.accentSoft
    val AccentDim: Color get() = paletteState.value.accentDim
    val AccentGhost: Color get() = paletteState.value.accentGhost

    /** Ink placed on top of the gradient (always near-black in both themes). */
    val OnGradient: Color get() = paletteState.value.onGradient

    /** Queued and waiting states use warm orange, never unrelated yellow. */
    val Amber: Color get() = paletteState.value.amber
    val AmberDim: Color get() = paletteState.value.amberDim
    val AmberGhost: Color get() = paletteState.value.amberGhost

    val Danger: Color get() = paletteState.value.danger
    val DangerDim: Color get() = paletteState.value.dangerDim

    /** Presence remains green so link state never competes with brand actions. */
    val Presence: Color get() = paletteState.value.presence

    /** Outgoing messages stay monochrome; only their fine edge carries the brand. */
    val BubbleOutgoing: Color get() = paletteState.value.bubbleOutgoing

    val Scrim: Color get() = paletteState.value.scrim

    // Source-compatible aliases for secondary administrative screens.
    val Cyan: Color get() = Accent
    val CyanDim: Color get() = AccentDim
    val CyanGhost: Color get() = AccentGhost
    val Purple: Color get() = AccentSoft
    val PurpleDim: Color get() = paletteState.value.accentSoft.copy(alpha = 0.2f)
    val PurpleGhost: Color get() = AccentGhost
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

    // Styles intentionally carry no baked colour: text inherits the active
    // theme's content colour unless a call site overrides it explicitly.

    val Display = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Medium,
        fontSize = 30.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.3).sp
    )

    val Header = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.2).sp
    )

    val Title = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 21.sp,
        letterSpacing = (-0.1).sp
    )

    /** Device / row name. Sans, semibold ? never monospace. */
    val ItemTitle = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 21.sp,
        letterSpacing = (-0.2).sp
    )

    /** Grouped-list section header. Sans with tracking, not a terminal label. */
    val SectionLabel = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 1.1.sp
    )

    /** Primary reading size. 15sp is the established-messenger baseline. */
    val Body = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 21.sp
    )

    val BodySecondary = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 19.sp
    )

    val Caption = TextStyle(
        fontFamily = Sans,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.1.sp
    )

    /** Uppercase micro-label used above metrics. */
    val MonoLabel = TextStyle(
        fontFamily = Mono,
        fontWeight = FontWeight.Medium,
        fontSize = 10.sp,
        lineHeight = 13.sp,
        letterSpacing = 0.8.sp
    )

    /** 11?12 px hardware metrics (RSSI, hops, TTL, hashes). */
    val MonoMetric = TextStyle(
        fontFamily = Mono,
        fontWeight = FontWeight.Normal,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        letterSpacing = 0.2.sp
    )

    val MonoValue = TextStyle(
        fontFamily = Mono,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.2.sp
    )

    val MonoLarge = TextStyle(
        fontFamily = Mono,
        fontWeight = FontWeight.Medium,
        fontSize = 19.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.5.sp
    )
}

object LatticeShapes {
    val Card = RoundedCornerShape(12.dp)
    val CardSmall = RoundedCornerShape(8.dp)
    val Chip = RoundedCornerShape(6.dp)
    val Block = RoundedCornerShape(12.dp)
    val Icon = RoundedCornerShape(8.dp)
    val Button = RoundedCornerShape(10.dp)
    val Bubble = RoundedCornerShape(16.dp)
    val Pill = RoundedCornerShape(50)
    val Sheet = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
}

/**
 * Motion matrix ? every transition keeps inertia. Shared by screen changes,
 * the bottom bar, sheets, theme cross-fade and the swipe actions.
 */
object LatticeMotion {
    const val CARD_OPEN_MS = 340
    const val SCREEN_MS = 380
    const val SHEET_MS = 360
    const val RADAR_DROP_MS = 440
    const val STATUS_MUTATION_MS = 260
    const val THEME_MS = 560
    const val ELAPSED_TICK_MS = 1_000L

    /** Emphasised decelerate: cubic-bezier(0.22, 1, 0.36, 1). */
    val FluidEase = androidx.compose.animation.core.CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

    /** Emphasised accelerate, for elements leaving the screen. */
    val FluidExitEase = androidx.compose.animation.core.CubicBezierEasing(0.4f, 0f, 1f, 1f)

    /** Settled spring for page and sheet movement. */
    val FluidSpring = androidx.compose.animation.core.spring<Float>(
        dampingRatio = 0.84f,
        stiffness = 300f
    )

    /** Settled press squeeze: slowed and critically damped, never bouncy. */
    val ElasticSqueeze = androidx.compose.animation.core.spring<Float>(
        dampingRatio = 0.92f,
        stiffness = 440f
    )

    /** Inertial fling for swiped rows. */
    val InertialFling = androidx.compose.animation.core.spring<Float>(
        dampingRatio = 0.82f,
        stiffness = 260f
    )
}

/** User-selectable appearance. System follows the device's dark-mode setting. */
enum class LatticeThemeMode(val storageKey: String, val label: String) {
    SYSTEM("system", "System"),
    LIGHT("light", "Light"),
    DARK("dark", "Dark");

    companion object {
        fun fromKey(key: String?): LatticeThemeMode =
            entries.firstOrNull { it.storageKey == key } ?: SYSTEM
    }
}

/** Persists the appearance choice across launches. */
object LatticeThemePrefs {
    private const val PREFS = "lattice_prefs"
    private const val KEY_THEME = "theme_mode"

    fun loadMode(context: Context): LatticeThemeMode {
        val stored = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_THEME, null)
        return LatticeThemeMode.fromKey(stored)
    }

    fun saveMode(context: Context, mode: LatticeThemeMode) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_THEME, mode.storageKey)
            .apply()
    }

    fun isSystemDark(context: Context): Boolean {
        val mode = context.applicationContext.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK
        return mode == Configuration.UI_MODE_NIGHT_YES
    }

    fun resolveDark(context: Context, mode: LatticeThemeMode): Boolean = when (mode) {
        LatticeThemeMode.SYSTEM -> isSystemDark(context)
        LatticeThemeMode.LIGHT -> false
        LatticeThemeMode.DARK -> true
    }
}

/** Snap the token holder before first draw (prevents a wrong-theme flash). */
fun applyLatticePalette(dark: Boolean) {
    LatticeColors.setPalette(if (dark) DarkLatticePalette else LightLatticePalette)
}

private val DarkLatticeColorScheme = darkColorScheme(
    primary = DarkLatticePalette.accent,
    onPrimary = DarkLatticePalette.onGradient,
    primaryContainer = DarkLatticePalette.accentDim,
    onPrimaryContainer = DarkLatticePalette.accent,
    secondary = DarkLatticePalette.accentSoft,
    onSecondary = DarkLatticePalette.onGradient,
    secondaryContainer = DarkLatticePalette.amberDim,
    onSecondaryContainer = DarkLatticePalette.accentSoft,
    tertiary = DarkLatticePalette.presence,
    onTertiary = Color.Black,
    tertiaryContainer = DarkLatticePalette.presence.copy(alpha = 0.14f),
    onTertiaryContainer = DarkLatticePalette.presence,
    background = DarkLatticePalette.canvas,
    onBackground = DarkLatticePalette.textPrimary,
    surface = DarkLatticePalette.surfaceLow,
    onSurface = DarkLatticePalette.textPrimary,
    surfaceVariant = DarkLatticePalette.surfaceMid,
    onSurfaceVariant = DarkLatticePalette.textSecondary,
    outline = DarkLatticePalette.borderStrong,
    outlineVariant = DarkLatticePalette.border,
    error = DarkLatticePalette.danger,
    onError = Color.White,
    scrim = DarkLatticePalette.scrim
)

private val LightLatticeColorScheme = lightColorScheme(
    primary = LightLatticePalette.accent,
    onPrimary = LightLatticePalette.onGradient,
    primaryContainer = LightLatticePalette.accentDim,
    onPrimaryContainer = LightLatticePalette.accent,
    secondary = LightLatticePalette.accentSoft,
    onSecondary = LightLatticePalette.onGradient,
    secondaryContainer = LightLatticePalette.amberDim,
    onSecondaryContainer = LightLatticePalette.accentSoft,
    tertiary = LightLatticePalette.presence,
    onTertiary = Color.White,
    tertiaryContainer = LightLatticePalette.presence.copy(alpha = 0.12f),
    onTertiaryContainer = LightLatticePalette.presence,
    background = LightLatticePalette.canvas,
    onBackground = LightLatticePalette.textPrimary,
    surface = LightLatticePalette.surfaceLow,
    onSurface = LightLatticePalette.textPrimary,
    surfaceVariant = LightLatticePalette.surfaceMid,
    onSurfaceVariant = LightLatticePalette.textSecondary,
    outline = LightLatticePalette.borderStrong,
    outlineVariant = LightLatticePalette.border,
    error = LightLatticePalette.danger,
    onError = Color.White,
    scrim = LightLatticePalette.scrim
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

/** Interpolated palette so switching appearance dissolves black into white. */
@Composable
private fun animatedToken(
    target: LatticePalette,
    spec: androidx.compose.animation.core.AnimationSpec<Color>,
    label: String,
    selector: (LatticePalette) -> Color
): Color = animateColorAsState(
    targetValue = selector(target),
    animationSpec = spec,
    label = label
).value

@Composable
private fun rememberAnimatedPalette(dark: Boolean): LatticePalette {
    val target = if (dark) DarkLatticePalette else LightLatticePalette
    val spec = tween<Color>(LatticeMotion.THEME_MS, easing = LatticeMotion.FluidEase)

    return LatticePalette(
        dark = dark,
        canvas = animatedToken(target, spec, "canvas") { it.canvas },
        panel = animatedToken(target, spec, "panel") { it.panel },
        surfaceLow = animatedToken(target, spec, "surfaceLow") { it.surfaceLow },
        surfaceMid = animatedToken(target, spec, "surfaceMid") { it.surfaceMid },
        surfaceHigh = animatedToken(target, spec, "surfaceHigh") { it.surfaceHigh },
        border = animatedToken(target, spec, "border") { it.border },
        borderStrong = animatedToken(target, spec, "borderStrong") { it.borderStrong },
        textPrimary = animatedToken(target, spec, "textPrimary") { it.textPrimary },
        textSecondary = animatedToken(target, spec, "textSecondary") { it.textSecondary },
        textTertiary = animatedToken(target, spec, "textTertiary") { it.textTertiary },
        gradientStart = animatedToken(target, spec, "gradientStart") { it.gradientStart },
        gradientWarm = animatedToken(target, spec, "gradientWarm") { it.gradientWarm },
        gradientOrange = animatedToken(target, spec, "gradientOrange") { it.gradientOrange },
        gradientEnd = animatedToken(target, spec, "gradientEnd") { it.gradientEnd },
        accent = animatedToken(target, spec, "accent") { it.accent },
        accentSoft = animatedToken(target, spec, "accentSoft") { it.accentSoft },
        accentDim = animatedToken(target, spec, "accentDim") { it.accentDim },
        accentGhost = animatedToken(target, spec, "accentGhost") { it.accentGhost },
        amber = animatedToken(target, spec, "amber") { it.amber },
        amberDim = animatedToken(target, spec, "amberDim") { it.amberDim },
        amberGhost = animatedToken(target, spec, "amberGhost") { it.amberGhost },
        danger = animatedToken(target, spec, "danger") { it.danger },
        dangerDim = animatedToken(target, spec, "dangerDim") { it.dangerDim },
        presence = animatedToken(target, spec, "presence") { it.presence },
        bubbleOutgoing = animatedToken(target, spec, "bubbleOutgoing") { it.bubbleOutgoing },
        onGradient = animatedToken(target, spec, "onGradient") { it.onGradient },
        scrim = animatedToken(target, spec, "scrim") { it.scrim }
    )
}

@Composable
fun LatticeTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    val animated = rememberAnimatedPalette(darkTheme)
    // Publish the interpolated palette; snapshot readers (including draw
    // lambdas and Canvases) update in the same frame.
    SideEffect { LatticeColors.setPalette(animated) }

    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val latestPalette = rememberUpdatedState(animated)
    val latestDark = rememberUpdatedState(darkTheme)
    // The palette holder is process-wide, so another LatticeTheme surface (the
    // dark QR scanner) can overwrite it while this activity is paused. Re-publish
    // whenever this activity comes back to the foreground so the theme, status
    // bar ink and LocalContentColor always agree on resume.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START || event == Lifecycle.Event.ON_RESUME) {
                LatticeColors.setPalette(latestPalette.value)
                if (!view.isInEditMode) {
                    applyLatticeWindow(view, latestDark.value)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (!view.isInEditMode) {
        SideEffect { applyLatticeWindow(view, darkTheme) }
    }

    MaterialTheme(
        colorScheme = if (darkTheme) DarkLatticeColorScheme else LightLatticeColorScheme,
        typography = LatticeTypography,
        shapes = androidx.compose.material3.Shapes(
            small = LatticeShapes.CardSmall,
            medium = LatticeShapes.Card,
            large = LatticeShapes.Block
        )
    ) {
        CompositionLocalProvider(
            LocalContentColor provides animated.textPrimary,
            content = content
        )
    }
}

/** System bar ink + window backing for the active appearance. */
private fun applyLatticeWindow(view: View, darkTheme: Boolean) {
    val window = (view.context as? Activity)?.window ?: return
    WindowCompat.getInsetsController(window, view).apply {
        isAppearanceLightStatusBars = !darkTheme
        isAppearanceLightNavigationBars = !darkTheme
    }
    window.setBackgroundDrawable(
        ColorDrawable(if (darkTheme) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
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
        perform(HapticFeedbackConstants.CLOCK_TICK)
    }
}

@Composable
fun rememberLatticeHaptics(): LatticeHaptics {
    val view = LocalView.current
    return remember(view) { LatticeHaptics(view) }
}

/**
 * Honors Android's "Remove animations" accessibility setting for decorative
 * motion. State changes and delivery information never depend on animation.
 */
@Composable
fun rememberLatticeAnimationsEnabled(): Boolean {
    val view = LocalView.current
    return remember(view) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ValueAnimator.areAnimatorsEnabled()
        } else {
            Settings.Global.getFloat(
                view.context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            ) != 0f
        }
    }
}

// ============================================================================
//  PRIMITIVES
// ============================================================================

/** Deep-ink surface with the 1 px inner border and no shadow. */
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
    // Steady dots (the common case) and reduced-motion users never start an
    // infinite animation, so long lists stay idle between frames.
    val animationsEnabled = if (pulse) rememberLatticeAnimationsEnabled() else false
    val alpha = if (pulse && animationsEnabled) {
        val transition = androidx.compose.animation.core.rememberInfiniteTransition(label = "dot")
        val animatedAlpha by transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = androidx.compose.animation.core.infiniteRepeatable(
                animation = androidx.compose.animation.core.tween(1_400, easing = LatticeMotion.FluidEase),
                repeatMode = androidx.compose.animation.core.RepeatMode.Reverse
            ),
            label = "dotAlpha"
        )
        animatedAlpha
    } else {
        1f
    }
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
    color: Color = LatticeColors.Accent
) {
    if (!active) return
    val animationsEnabled = rememberLatticeAnimationsEnabled()
    val progress = if (animationsEnabled) {
        val transition = androidx.compose.animation.core.rememberInfiniteTransition(label = "shimmer")
        val animatedProgress by transition.animateFloat(
            initialValue = -1f,
            targetValue = 2f,
            animationSpec = androidx.compose.animation.core.infiniteRepeatable(
                animation = androidx.compose.animation.core.tween(1_600, easing = androidx.compose.animation.core.LinearEasing)
            ),
            label = "shimmerProgress"
        )
        animatedProgress
    } else {
        0.5f
    }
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
    online: Boolean = false,
    photoPath: String? = null
) {
    val dotSize = (size.value * 0.26f).dp
    val photo = rememberBitmapFile(photoPath, maxDim = 384)
    Box(modifier = modifier.size(size), contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(CircleShape)
                .background(LatticeColors.Panel)
                .border(1.dp, tone.copy(alpha = 0.34f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            if (photo != null) {
                androidx.compose.foundation.Image(
                    bitmap = photo,
                    contentDescription = "Profile photo",
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().clip(CircleShape)
                )
            } else {
                Text(
                    text = avatarInitials(name),
                    style = LatticeType.ItemTitle.copy(
                        fontSize = if (size >= 44.dp) 16.sp else 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.3.sp
                    ),
                    color = tone,
                    maxLines = 1
                )
            }
        }
        if (online) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(dotSize)
                    .clip(CircleShape)
                    .background(LatticeColors.Presence)
                    .border(2.dp, LatticeColors.Canvas, CircleShape)
            )
        }
    }
}
