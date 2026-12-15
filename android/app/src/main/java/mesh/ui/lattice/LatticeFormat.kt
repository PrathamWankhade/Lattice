package mesh.ui.lattice

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

/** Human byte size for DTN payloads. */
fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    if (bytes < 1_024L) return "$bytes B"
    val kb = bytes / 1_024.0
    if (kb < 1_024.0) return String.format(Locale.US, "%.1f KB", kb)
    return String.format(Locale.US, "%.1f MB", kb / 1_024.0)
}

/** Local wall-clock time for message lists and chat metadata. */
fun formatClockTime(timestampMs: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(timestampMs))

/** Compact relative age: now / 4m / 2h / 3d. */
fun formatRelativeTime(thenMs: Long, nowMs: Long = System.currentTimeMillis()): String {
    val delta = max(0L, nowMs - thenMs)
    val sec = delta / 1_000L
    return when {
        sec < 45 -> "now"
        sec < 3_600 -> "${sec / 60}m"
        sec < 86_400 -> "${sec / 3_600}h"
        else -> "${sec / 86_400}d"
    }
}

/** Compact budget for long resource grants: 45m / 24h / 30d / 10y. */
fun formatBudget(seconds: Int): String {
    if (seconds <= 0) return "0m"
    val s = seconds.toLong()
    return when {
        s >= 365L * 24L * 3_600L -> "${s / (365L * 24L * 3_600L)}y"
        s >= 24L * 3_600L -> "${s / (24L * 3_600L)}d"
        s >= 3_600L -> "${s / 3_600L}h"
        else -> "${s / 60L}m"
    }
}

/** Countdown that keeps days for long-lived grants: "3649d 23h:58m". */
fun formatTtlCompact(remainingMs: Long): String {
    val clamped = remainingMs.coerceAtLeast(0L)
    val totalSec = clamped / 1_000L
    val d = totalSec / 86_400L
    val h = (totalSec % 86_400L) / 3_600L
    val m = (totalSec % 3_600L) / 60L
    val s = totalSec % 60L
    return if (d > 0L) {
        String.format(Locale.US, "%dd %02dh:%02dm", d, h, m)
    } else {
        String.format(Locale.US, "%02dh:%02dm:%02ds", h, m, s)
    }
}

/** 24 h DTN bundle lifetime, matching the Rust router's max_bundle_age. */
const val DTN_BUNDLE_LIFETIME_MS = 24L * 60L * 60L * 1_000L

/** "02h:14m:11s" countdown. */
fun formatTtl(remainingMs: Long): String {
    val clamped = remainingMs.coerceAtLeast(0L)
    val totalSec = clamped / 1_000L
    val h = totalSec / 3_600L
    val m = (totalSec % 3_600L) / 60L
    val s = totalSec % 60L
    return String.format(Locale.US, "%02dh:%02dm:%02ds", h, m, s)
}

/** Short packet id: first 8 hex chars grouped #XXXX-XXXX. */
fun shortPacketId(id: String): String {
    val clean = id.take(8).uppercase()
    if (clean.length < 8) return "#$clean"
    return "#${clean.substring(0, 4)}-${clean.substring(4, 8)}"
}

fun hexShort(bytes: ByteArray, chars: Int = 8): String =
    bytes.joinToString("") { "%02x".format(it) }.take(chars).uppercase()

/** Status enum used by the UI accent system. */
enum class LinkTone { DIRECT, DTN, MESH }

fun toneColor(tone: LinkTone) = when (tone) {
    LinkTone.DIRECT -> LatticeColors.Cyan
    LinkTone.DTN -> LatticeColors.Amber
    LinkTone.MESH -> LatticeColors.Purple
}
