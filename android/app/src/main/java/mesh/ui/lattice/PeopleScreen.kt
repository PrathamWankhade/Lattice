package mesh.ui.lattice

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Search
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import mesh.transport.LiveNode
import mesh.transport.UiMessage

private enum class PeopleFilter(val label: String) {
    ALL("All"),
    NEARBY("Nearby"),
    VERIFIED("Verified"),
    CACHED("Cached")
}

/**
 * People is the address book, not the message feed. Rows lead with identity,
 * trust and availability; packet telemetry is deliberately absent.
 */
@Composable
fun PeopleScreen(
    nodes: List<LiveNode>,
    messages: List<UiMessage>,
    onOpenNode: (LiveNode) -> Unit,
    onScanQr: () -> Unit,
    modifier: Modifier = Modifier
) {
    var search by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(PeopleFilter.ALL) }

    val filtered = remember(nodes, search, filter) {
        nodes
            .filter { node ->
                search.isBlank() ||
                    node.nickname.contains(search, ignoreCase = true) ||
                    hexShort(node.peerEd, 12).contains(search, ignoreCase = true)
            }
            .filter { node ->
                when (filter) {
                    PeopleFilter.ALL -> true
                    PeopleFilter.NEARBY -> node.hasLiveSignal
                    PeopleFilter.VERIFIED -> node.trustLevel >= 2
                    PeopleFilter.CACHED -> !node.connected
                }
            }
    }

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = "People", style = LatticeType.Display.copy(fontSize = 27.sp))
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = "Contacts, nearby devices and trusted identities",
                    style = LatticeType.BodySecondary,
                    color = LatticeColors.TextTertiary
                )
            }
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(LatticeColors.CyanGhost)
                    .clickable { onScanQr() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.QrCodeScanner,
                    contentDescription = "Verify a contact with QR",
                    tint = LatticeColors.Cyan,
                    modifier = Modifier.size(19.dp)
                )
            }
        }

        PeopleSearchField(value = search, onValueChange = { search = it })

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            PeopleFilter.entries.forEach { entry ->
                val active = entry == filter
                Text(
                    text = entry.label,
                    style = LatticeType.Caption.copy(fontSize = 11.sp),
                    color = if (active) LatticeColors.Cyan else LatticeColors.TextSecondary,
                    modifier = Modifier
                        .clip(LatticeShapes.Chip)
                        .background(
                            if (active) LatticeColors.CyanGhost else LatticeColors.SurfaceLow
                        )
                        .border(
                            1.dp,
                            if (active) LatticeColors.Cyan.copy(alpha = 0.28f) else LatticeColors.Border,
                            LatticeShapes.Chip
                        )
                        .clickable { filter = entry }
                        .padding(horizontal = 11.dp, vertical = 6.dp)
                )
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 124.dp)
        ) {
            if (filtered.isEmpty()) {
                item(key = "empty") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 42.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            imageVector = Icons.Default.VerifiedUser,
                            contentDescription = null,
                            tint = LatticeColors.TextTertiary,
                            modifier = Modifier.size(26.dp)
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = if (search.isNotBlank()) "No matching people" else "No contacts yet",
                            style = LatticeType.ItemTitle
                        )
                        Spacer(modifier = Modifier.height(5.dp))
                        Text(
                            text = if (search.isNotBlank()) {
                                "Try a different name or clear the search."
                            } else {
                                "Bring another Lattice device nearby, or scan a contact QR to verify an identity."
                            },
                            style = LatticeType.BodySecondary,
                            color = LatticeColors.TextTertiary,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            } else {
                items(items = filtered, key = { it.address.ifEmpty { hexShort(it.peerEd, 16) } }) { node ->
                    PeopleRow(node = node, messages = messages, onClick = { onOpenNode(node) })
                }
            }
        }
    }
}

@Composable
private fun PeopleSearchField(value: String, onValueChange: (String) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(LatticeColors.SurfaceLow)
            .border(1.dp, LatticeColors.Border, RoundedCornerShape(22.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Default.Search,
            contentDescription = null,
            tint = LatticeColors.TextTertiary,
            modifier = Modifier.size(17.dp)
        )
        Spacer(modifier = Modifier.width(9.dp))
        Box(modifier = Modifier.weight(1f)) {
            if (value.isEmpty()) {
                Text(
                    text = "Search people",
                    style = LatticeType.BodySecondary,
                    color = LatticeColors.TextTertiary
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = LatticeType.Body.copy(color = LatticeColors.TextPrimary),
                cursorBrush = SolidColor(LatticeColors.Cyan),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (value.isNotEmpty()) {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = "Clear search",
                tint = LatticeColors.TextTertiary,
                modifier = Modifier
                    .size(17.dp)
                    .clickable { onValueChange("") }
            )
        }
    }
}

@Composable
private fun PeopleRow(node: LiveNode, messages: List<UiMessage>, onClick: () -> Unit) {
    val tone = when {
        node.connected -> LatticeColors.Cyan
        node.hasLiveSignal -> LatticeColors.Amber
        else -> LatticeColors.TextTertiary
    }
    val latest = remember(messages, node.peerEd) {
        if (node.peerEd.isEmpty()) null
        else messages.lastOrNull { it.senderEd.contentEquals(node.peerEd) }
    }
    val availability = when {
        node.connected -> "Nearby · ready to message"
        node.hasLiveSignal -> "Visible · connecting"
        else -> "Last seen ${formatRelativeTime(node.lastSeenAt)}"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            InitialsAvatar(
                name = node.nickname,
                tone = tone,
                size = 46.dp,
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
                        Spacer(modifier = Modifier.width(5.dp))
                        Icon(
                            imageVector = Icons.Default.VerifiedUser,
                            contentDescription = "Verified contact",
                            tint = LatticeColors.Cyan,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = availability,
                    style = LatticeType.Caption.copy(fontSize = 11.sp),
                    color = if (node.connected) LatticeColors.Presence else LatticeColors.TextTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (latest != null) {
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = (if (latest.isOutgoing) "You: " else "") +
                            (LatticePayload.preview(latest.body) ?: "Updated live location"),
                        style = LatticeType.BodySecondary,
                        color = LatticeColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(modifier = Modifier.width(10.dp))
            StatusPill(
                text = if (node.trustLevel >= 2) "Verified" else "TOFU",
                tone = if (node.trustLevel >= 2) LatticeColors.Cyan else LatticeColors.Amber
            )
        }
        HairlineDivider()
    }
}
