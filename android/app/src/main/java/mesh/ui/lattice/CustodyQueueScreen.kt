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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import mesh.transport.QueuedBundleInfo

/**
 * The custody queue.
 *
 * A relay that holds a bundle for store-and-forward can formally accept
 * custody of it. That signs a receipt and tells the mesh that the bundle will
 * not be dropped silently, so it is an explicit, auditable act — which is why
 * it lives in the admin surface and not in the chat flow.
 */
@Composable
fun CustodyQueueScreen(
    bundles: List<QueuedBundleInfo>,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onAcceptCustody: (QueuedBundleInfo) -> Boolean,
    modifier: Modifier = Modifier
) {
    var busyId by remember { mutableStateOf<ByteArray?>(null) }
    val scope = rememberCoroutineScope()

    // The countdown ticks once a second so the TTL stays honest.
    val nowMs by produceState(initialValue = System.currentTimeMillis()) {
        while (true) {
            delay(LatticeMotion.ELAPSED_TICK_MS)
            value = System.currentTimeMillis()
        }
    }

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
                    text = "Custody queue",
                    style = LatticeType.Header.copy(fontSize = 20.sp)
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = "Bundles held for store-and-forward",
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
                    contentDescription = "Refresh queue",
                    tint = LatticeColors.TextSecondary,
                    modifier = Modifier.size(19.dp)
                )
            }
        }
        HairlineDivider()

        if (bundles.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 48.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(LatticeColors.Amber.copy(alpha = 0.08f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.VerifiedUser,
                        contentDescription = null,
                        tint = LatticeColors.Amber,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Spacer(modifier = Modifier.height(14.dp))
                Text(text = "Nothing queued", style = LatticeType.ItemTitle)
                Spacer(modifier = Modifier.height(5.dp))
                Text(
                    text = "Bundles this node is holding for a peer that is out of range appear here.",
                    style = LatticeType.BodySecondary,
                    color = LatticeColors.TextTertiary
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp)
            ) {
                items(items = bundles, key = { it.packetId.joinToString("") }) { bundle ->
                    CustodyRow(
                        bundle = bundle,
                        nowMs = nowMs,
                        busy = busyId?.contentEquals(bundle.packetId) == true,
                        onAccept = {
                            busyId = bundle.packetId
                            scope.launch {
                                onAcceptCustody(bundle)
                                busyId = null
                            }
                        }
                    )
                }
                item(key = "footer") {
                    Spacer(modifier = Modifier.height(18.dp))
                    val underCustody = bundles.count { it.custody }
                    Text(
                        text = "${bundles.size} QUEUED • $underCustody IN CUSTODY • " +
                            "${formatBytes(bundles.sumOf { it.sizeBytes.toLong() })}",
                        style = LatticeType.MonoMetric,
                        color = LatticeColors.TextTertiary
                    )
                    Spacer(modifier = Modifier.height(24.dp))
                }
            }
        }
    }
}

@Composable
private fun CustodyRow(
    bundle: QueuedBundleInfo,
    nowMs: Long,
    busy: Boolean,
    onAccept: () -> Unit
) {
    val remaining = bundle.remainingMs(nowMs)
    val expired = remaining <= 0L
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 14.dp, bottom = 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = shortPacketId(bundle.packetId.joinToString("") { "%02x".format(it) }),
                style = LatticeType.MonoMetric.copy(fontSize = 11.sp),
                color = LatticeColors.TextPrimary
            )
            Spacer(modifier = Modifier.width(8.dp))
            if (bundle.custody) {
                AccentChip(text = "In custody", color = LatticeColors.Amber)
            } else {
                AccentChip(text = "Available", color = LatticeColors.Cyan)
            }
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = formatBytes(bundle.sizeBytes.toLong()),
                style = LatticeType.MonoMetric,
                color = LatticeColors.TextTertiary
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "HOPS ${bundle.hopCount}/${bundle.maxHops} • TTL ${bundle.ttl} • " +
                "PRIORITY ${bundle.priority} • HINT ${hexShort(bundle.destHint, 8)}",
            style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
            color = LatticeColors.TextTertiary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = if (expired) {
                "EXPIRED • awaiting garbage collection"
            } else {
                "DROPS IN ${formatTtl(remaining).replace("h:", "h ").replace("m:", "m ")}"
            },
            style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
            color = if (expired) LatticeColors.Danger else LatticeColors.Amber
        )
        if (!bundle.custody && !expired) {
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(LatticeColors.Amber.copy(alpha = 0.10f))
                    .clickable(enabled = !busy) { onAccept() }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Text(
                    text = if (busy) "SIGNING RECEIPT…" else "ACCEPT CUSTODY",
                    style = LatticeType.MonoLabel.copy(fontSize = 10.sp),
                    color = if (busy) LatticeColors.TextTertiary else LatticeColors.Amber
                )
            }
        }
        HairlineDivider()
    }
}
