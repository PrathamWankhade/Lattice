package mesh.ui.lattice

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

/** One aggregated reaction chip on a message bubble. */
data class ReactionCount(val emoji: String, val count: Int)

@Composable
private fun rememberGifPulse(active: Boolean): Float {
    if (!active) return 0.5f
    val transition = rememberInfiniteTransition(label = "gifSticker")
    val progress by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(820, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "gifPulse"
    )
    return progress
}

/** Offline animated GIF/sticker bubble. Honours reduced-motion settings. */
@Composable
fun AnimatedGifSticker(
    gif: LatticeGif,
    modifier: Modifier = Modifier,
    large: Boolean = true
) {
    val animationsEnabled = rememberLatticeAnimationsEnabled()
    val progress = rememberGifPulse(animationsEnabled)
    val tone = when (gif.accentIndex % 5) {
        0 -> LatticeColors.Accent
        1 -> LatticeColors.AccentSoft
        2 -> LatticeColors.Amber
        3 -> LatticeColors.Presence
        else -> LatticeColors.Danger
    }
    val boxSize = if (large) 142.dp else 74.dp
    val emojiSize = if (large) 58.sp else 32.sp
    Column(
        modifier = modifier
            .size(boxSize)
            .clip(RoundedCornerShape(if (large) 16.dp else 12.dp))
            .background(
                Brush.linearGradient(
                    listOf(
                        tone.copy(alpha = 0.28f),
                        LatticeColors.Panel,
                        LatticeColors.SurfaceLow
                    )
                )
            )
            .border(1.dp, tone.copy(alpha = 0.42f), RoundedCornerShape(if (large) 16.dp else 12.dp)),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (large) {
                Box(
                    modifier = Modifier
                        .size((58 + progress * 22).dp)
                        .clip(CircleShape)
                        .background(tone.copy(alpha = 0.12f + progress * 0.10f))
                )
            }
            Text(
                text = gif.emoji,
                fontSize = emojiSize,
                modifier = Modifier.graphicsLayer {
                    val scale = 0.9f + progress * 0.18f
                    scaleX = scale
                    scaleY = scale
                    rotationZ = (progress - 0.5f) * if (gif.id == "rocket") 18f else 7f
                    translationY = -(progress - 0.5f) * if (gif.id == "rocket") 10f else 4f
                }
            )
        }
        if (large) {
            Text(
                text = gif.label.uppercase(Locale.US),
                style = LatticeType.MonoLabel.copy(fontSize = 8.5.sp, letterSpacing = 1.1.sp),
                color = tone,
                maxLines = 1
            )
        }
    }
}

/**
 * Chat photo: resolves the full local file when this device captured it, or the
 * inline transport thumbnail written to private storage when received.
 */
@Composable
fun ChatPhotoContent(
    mediaStore: LatticeMediaStore,
    content: LatticePayload.Content.Photo,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null
) {
    val image by produceState<androidx.compose.ui.graphics.ImageBitmap?>(
        initialValue = null,
        content.mediaId,
        content.thumbBase64
    ) {
        value = withContext(Dispatchers.IO) {
            val file = mediaStore.ensureThumbnail(content.mediaId, content.thumbBase64)
                ?: return@withContext null
            val path = file.absolutePath
            LatticeBitmapCache.getOrLoad("$path:${file.lastModified()}:chat") {
                LatticeImageUtils.decodeFile(path, maxDim = 1080)
            }?.asImageBitmap()
        }
    }
    val ratio = if (content.width > 0 && content.height > 0) {
        (content.width.toFloat() / content.height.toFloat()).coerceIn(0.64f, 1.9f)
    } else {
        1.2f
    }
    Column(modifier = modifier.width(246.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(ratio)
                .clip(RoundedCornerShape(10.dp))
                .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                .background(LatticeColors.SurfaceHigh),
            contentAlignment = Alignment.Center
        ) {
            if (image != null) {
                Image(
                    bitmap = image!!,
                    contentDescription = "Shared photo",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp).aspectRatio(ratio)
                )
            } else {
                LatticeIcon(
                    glyph = LatticeGlyph.GALLERY,
                    contentDescription = "Loading photo",
                    tint = LatticeColors.TextTertiary,
                    gradient = false,
                    modifier = Modifier.size(28.dp)
                )
            }
        }
        if (!content.caption.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = content.caption,
                style = LatticeType.BodySecondary.copy(fontSize = 13.sp),
                color = LatticeColors.TextPrimary,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun liveRemainingLabel(expiresAtMs: Long, nowMs: Long): String {
    val remaining = expiresAtMs - nowMs
    if (remaining <= 0L) return "ended"
    val minutes = ((remaining + 59_999L) / 60_000L).coerceAtLeast(1L)
    return when {
        minutes >= 60L -> "${minutes / 60L}h ${minutes % 60L}m left"
        else -> "${minutes}m left"
    }
}

/** Location card shown inside a message bubble (current or live sharing). */
@Composable
fun LocationBubbleContent(
    content: LatticePayload.Content.Location,
    nowMs: Long
) {
    val live = content.live
    val active = live && content.expiresAtMs > nowMs
    val tone = when {
        !live -> LatticeColors.Accent
        active -> LatticeColors.Presence
        else -> LatticeColors.TextTertiary
    }
    Column(modifier = Modifier.width(220.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(tone.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                LatticeIcon(
                    glyph = if (live) LatticeGlyph.LIVE_LOCATION else LatticeGlyph.LOCATION,
                    contentDescription = null,
                    tint = tone,
                    gradient = false,
                    modifier = Modifier.size(21.dp)
                )
            }
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (live) "Live location" else "Shared location",
                    style = LatticeType.ItemTitle.copy(fontSize = 14.sp),
                    color = LatticeColors.TextPrimary,
                    maxLines = 1
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = content.label?.takeIf { it.isNotBlank() }
                        ?: String.format(
                            Locale.US,
                            "%.5f, %.5f",
                            content.lat,
                            content.lng
                        ),
                    style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
                    color = LatticeColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(modifier = Modifier.height(9.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(tone.copy(alpha = 0.09f))
                .padding(horizontal = 9.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (live) {
                StatusDot(color = if (active) LatticeColors.Presence else LatticeColors.TextTertiary, pulse = active)
                Spacer(modifier = Modifier.width(6.dp))
            }
            Text(
                text = if (live) {
                    if (active) {
                        "Live · ${liveRemainingLabel(content.expiresAtMs, nowMs)}"
                    } else {
                        "Live location ended"
                    }
                } else {
                    "Tap to open in Maps"
                },
                style = LatticeType.Caption.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
                color = tone,
                maxLines = 1,
                modifier = Modifier.weight(1f)
            )
            LatticeIcon(
                glyph = LatticeGlyph.CHEVRON,
                contentDescription = null,
                tint = tone,
                gradient = false,
                modifier = Modifier.size(14.dp)
            )
        }
        if (live && content.label != null) {
            Spacer(modifier = Modifier.height(5.dp))
            Text(
                text = String.format(Locale.US, "%.5f, %.5f", content.lat, content.lng),
                style = LatticeType.MonoMetric.copy(fontSize = 9.5.sp),
                color = LatticeColors.TextTertiary,
                maxLines = 1
            )
        }
    }
}

/** Reaction chips sit under the bubble, aligned with the bubble side. */
@Composable
fun ReactionPills(
    reactions: List<ReactionCount>,
    outgoing: Boolean,
    modifier: Modifier = Modifier
) {
    if (reactions.isEmpty()) return
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        reactions.forEach { reaction ->
            Row(
                modifier = Modifier
                    .clip(LatticeShapes.Pill)
                    .background(LatticeColors.SurfaceHigh)
                    .border(1.dp, LatticeColors.Border, LatticeShapes.Pill)
                    .padding(horizontal = 7.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = reaction.emoji, fontSize = 13.sp)
                if (reaction.count > 1) {
                    Spacer(modifier = Modifier.width(3.dp))
                    Text(
                        text = reaction.count.toString(),
                        style = LatticeType.Caption.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                        color = LatticeColors.TextSecondary
                    )
                }
            }
        }
    }
}
