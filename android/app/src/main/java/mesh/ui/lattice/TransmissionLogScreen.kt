package mesh.ui.lattice

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VerifiedUser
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import mesh.transport.TransmissionLogEntry

/**
 * Append-only accountability surface.
 *
 * Each row is a locally signed record of handling one bundle on one link. The
 * signatures make the log non-repudiable without putting a 64-byte trailer on
 * every relayed frame, and the log never reveals the sealed sender.
 */
@Composable
fun TransmissionLogScreen(
    entries: List<TransmissionLogEntry>,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier
) {
    var expandedId by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(LatticeColors.Canvas)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .clickable { onBack() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = LatticeColors.TextPrimary,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Transmission log",
                    style = LatticeType.Header.copy(fontSize = 20.sp)
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = "Signed, append-only custody trail",
                    style = LatticeType.BodySecondary,
                    color = LatticeColors.TextTertiary
                )
            }
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .clickable { onRefresh() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = "Refresh log",
                    tint = LatticeColors.TextSecondary,
                    modifier = Modifier.size(19.dp)
                )
            }
        }
        HairlineDivider()

        if (entries.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 48.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(LatticeColors.Cyan.copy(alpha = 0.08f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.VerifiedUser,
                        contentDescription = null,
                        tint = LatticeColors.Cyan,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Spacer(modifier = Modifier.height(14.dp))
                Text(text = "No handling records yet", style = LatticeType.ItemTitle)
                Spacer(modifier = Modifier.height(5.dp))
                Text(
                    text = "Every bundle this device sends, receives or takes custody of is signed and recorded here.",
                    style = LatticeType.BodySecondary,
                    color = LatticeColors.TextTertiary
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp)
            ) {
                items(items = entries, key = { it.logId.joinToString("") }) { entry ->
                    val id = entry.logId.joinToString("") { "%02x".format(it) }
                    TransmissionRow(
                        entry = entry,
                        expanded = expandedId == id,
                        onToggle = { expandedId = if (expandedId == id) null else id }
                    )
                }
                item(key = "footer") {
                    Spacer(modifier = Modifier.height(18.dp))
                    Text(
                        text = "${entries.size} RECORDS • ED25519 • APPEND-ONLY",
                        style = LatticeType.MonoMetric,
                        color = LatticeColors.TextTertiary
                    )
                    Spacer(modifier = Modifier.height(24.dp))
                }
            }
        }
    }
}

/**
 * One accountability record.
 *
 * Tapping the row opens a read-only detail block. The record is signed, so the
 * fields are shown verbatim in monospace — there is nothing here the user can
 * change, and pretending otherwise would be a lie about the trust model.
 */
@Composable
private fun TransmissionRow(
    entry: TransmissionLogEntry,
    expanded: Boolean,
    onToggle: () -> Unit
) {
    val tone = when (entry.action) {
        0 -> LatticeColors.Cyan       // sent
        1 -> LatticeColors.Purple     // received
        3 -> LatticeColors.Amber      // custody
        else -> LatticeColors.Danger  // dropped
    }
    val packetHex = entry.packetId.joinToString("") { "%02x".format(it) }
    val logHex = entry.logId.joinToString("") { "%02x".format(it) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onToggle() }
            .padding(top = 12.dp)
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(tone.copy(alpha = 0.09f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = entry.actionLabel.take(1),
                    style = LatticeType.MonoLabel,
                    color = tone
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = entry.actionLabel,
                        style = LatticeType.Caption.copy(fontSize = 10.sp),
                        color = tone
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = shortPacketId(hexShort(entry.packetId, 16)),
                        style = LatticeType.MonoMetric,
                        color = LatticeColors.TextSecondary
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    Text(
                        text = formatClockTime(entry.timestampMs),
                        style = LatticeType.MonoMetric,
                        color = LatticeColors.TextTertiary
                    )
                }
                Spacer(modifier = Modifier.height(5.dp))
                Text(
                    text = "PEER ${hexShort(entry.peerHint, 8)} • SIG ${hexShort(entry.signature, 8)}",
                    style = LatticeType.MonoMetric,
                    color = LatticeColors.TextTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (expanded) {
            Spacer(modifier = Modifier.height(10.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 46.dp)
                    .latticeSurface(
                        shape = LatticeShapes.CardSmall,
                        color = LatticeColors.SurfaceLow,
                        borderColor = LatticeColors.Border
                    )
                    .padding(horizontal = 11.dp, vertical = 9.dp)
            ) {
                LogDetailLine("ACTION", entry.actionLabel, tone)
                LogDetailLine("PACKET", packetHex.uppercase(), LatticeColors.TextSecondary)
                LogDetailLine("PEER HINT", hexShort(entry.peerHint, 16), LatticeColors.TextSecondary)
                LogDetailLine("LOG ID", logHex.uppercase(), LatticeColors.TextSecondary)
                LogDetailLine("TIMESTAMP", formatClockTime(entry.timestampMs), LatticeColors.TextSecondary)
                LogDetailLine(
                    "SIGNATURE",
                    "${hexShort(entry.signature, 16)}… (${entry.signature.size} B)",
                    LatticeColors.TextSecondary
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Signed by this device • read-only record",
                    style = LatticeType.Caption.copy(fontSize = 9.sp),
                    color = LatticeColors.TextTertiary
                )
            }
        }
        HairlineDivider()
    }
}

@Composable
private fun LogDetailLine(label: String, value: String, tone: Color) {
    Row(
        modifier = Modifier.padding(vertical = 2.dp),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            style = LatticeType.MonoMetric.copy(fontSize = 9.sp),
            color = LatticeColors.TextTertiary,
            modifier = Modifier.width(74.dp)
        )
        Text(
            text = value,
            style = LatticeType.MonoMetric.copy(fontSize = 9.sp),
            color = tone,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}
