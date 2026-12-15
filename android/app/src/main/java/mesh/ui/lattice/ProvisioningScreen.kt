package mesh.ui.lattice

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.material.icons.automirrored.filled.BluetoothSearching
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.RocketLaunch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import mesh.transport.EnrollmentInfo
import mesh.transport.MeshRole
import mesh.transport.PendingGrant
import mesh.transport.ProvisionInviteInfo
import mesh.transport.ProvisionedPeerInfo
import mesh.transport.ProvisioningState
import mesh.ui.bytesToHex

/** Where a grant we issued currently stands. */
private enum class GrantOutcome { SENT, ACKED, TIMEOUT }

/**
 * Screen 5 — Provisioning.
 *
 * The enrollment flow for a completely unconfigured node. A factory-fresh node
 * advertises the keys it generated on first boot; this screen seals a grant to
 * those keys, naming the network, the role and the resource budget the node
 * is allowed to use. The node answers with a signed acknowledgement and is
 * then part of the network.
 *
 * Rendering is optimistic: a grant turns cyan the moment it leaves and rolls
 * back to amber when the node stays silent.
 */
@Composable
fun ProvisioningScreen(
    state: ProvisioningState,
    safetyOf: (ByteArray) -> ByteArray,
    nameOf: (ByteArray) -> String?,
    onBack: () -> Unit,
    onCreateNetwork: () -> Boolean,
    onBroadcastInvite: () -> Boolean,
    onIssueGrant: (ProvisionInviteInfo, Int, Int, Int, Int) -> Boolean,
    onRevokeOwn: () -> Boolean,
    onNotice: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val haptics = rememberLatticeHaptics()
    var dragAccum by remember { mutableStateOf(0f) }
    var confirmRevoke by remember { mutableStateOf(false) }
    val canIssue = state.administersNetwork

    // One clock for every countdown on the screen.
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(LatticeMotion.ELAPSED_TICK_MS)
            nowMs = System.currentTimeMillis()
        }
    }

    // Reconcile grant outcomes against the service state.
    val outcomes = remember { mutableStateMapOf<String, GrantOutcome>() }
    LaunchedEffect(state.pending, state.provisioned) {
        val pendingKeys = state.pending.map { bytesToHex(it.peerEd) }.toSet()
        val provisionedKeys = state.provisioned.map { bytesToHex(it.peerEd) }.toSet()
        for (key in pendingKeys) {
            outcomes[key] = GrantOutcome.SENT
        }
        for (key in provisionedKeys) {
            outcomes[key] = GrantOutcome.ACKED
        }
        for (key in outcomes.keys.toList()) {
            if (outcomes[key] == GrantOutcome.SENT &&
                key !in pendingKeys &&
                key !in provisionedKeys
            ) {
                outcomes[key] = GrantOutcome.TIMEOUT
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(LatticeColors.Canvas)
    ) {
        // Header — drag down to dismiss.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .pointerInput(Unit) {
                    detectVerticalDragGestures(
                        onDragStart = { dragAccum = 0f },
                        onDragEnd = {
                            if (dragAccum > 96.dp.toPx()) onBack()
                            dragAccum = 0f
                        },
                        onVerticalDrag = { change, amount ->
                            change.consume()
                            dragAccum = (dragAccum + amount).coerceAtLeast(0f)
                        }
                    )
                }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(LatticeColors.SurfaceMid)
                    .clickable { onBack() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = LatticeColors.TextSecondary,
                    modifier = Modifier.size(17.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = "Provisioning", style = LatticeType.Header)
                    Spacer(modifier = Modifier.width(8.dp))
                    AccentChip(
                        text = if (state.isEnrolled) "Enrolled" else "Unconfigured",
                        color = if (state.isEnrolled) LatticeColors.Cyan else LatticeColors.Amber
                    )
                }
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = "Sealed grants · link-local handshake",
                    style = LatticeType.Caption,
                    color = LatticeColors.TextTertiary
                )
            }
        }
        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(LatticeColors.Border))

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 30.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "self") {
                SelfEnrollmentCard(
                    enrollment = state.enrollment,
                    ownEd = state.ownEd,
                    ownFactoryTag = state.ownFactoryTag,
                    nowMs = nowMs,
                    onCreateNetwork = {
                        val ok = onCreateNetwork()
                        haptics.lightImpact()
                        onNotice(
                            if (ok) {
                                "NETWORK CREATED • this device is now the authority"
                            } else {
                                "NETWORK NOT CREATED"
                            }
                        )
                    },
                    onBroadcastInvite = {
                        val ok = onBroadcastInvite()
                        haptics.softTap()
                        onNotice(
                            if (ok) {
                                "INVITE BROADCAST • awaiting an enrolling phone"
                            } else {
                                "NO LINK • bring an enrolling phone within range"
                            }
                        )
                    },
                    onRevoke = { confirmRevoke = true }
                )
            }

            item(key = "invites-header") { SectionLabel("Unconfigured nodes", state.invites.size) }

            if (state.invites.isEmpty()) {
                item(key = "invites-empty") { EmptyInvitesCard() }
            } else {
                items(
                    items = state.invites,
                    key = { bytesToHex(it.peerEd) }
                ) { invite ->
                    val key = bytesToHex(invite.peerEd)
                    InviteCard(
                        invite = invite,
                        canIssue = canIssue,
                        outcome = outcomes[key],
                        provisioned = state.provisioned.firstOrNull {
                            bytesToHex(it.peerEd) == key
                        },
                        pending = state.pending.firstOrNull {
                            bytesToHex(it.peerEd) == key
                        },
                        nowMs = nowMs,
                        onIssue = { role, ttl, storage, validity ->
                            val ok = onIssueGrant(invite, role, ttl, storage, validity)
                            if (ok) {
                                haptics.lightImpact()
                                outcomes[key] = GrantOutcome.SENT
                            } else {
                                haptics.doubleSoftTap()
                            }
                            onNotice(
                                if (ok) {
                                    "GRANT SEALED • optimistic"
                                } else {
                                    "GRANT FAILED • no usable link"
                                }
                            )
                            ok
                        },
                        onNotice = onNotice
                    )
                }
            }

            item(key = "provisioned-header") {
                SectionLabel("Enrolled nodes", state.provisioned.size)
            }

            if (state.provisioned.isEmpty()) {
                item(key = "provisioned-empty") { EmptyProvisionedCard() }
            } else {
                item(key = "provisioned-list") {
                    Column {
                        state.provisioned.forEachIndexed { index, peer ->
                            ProvisionedRow(
                                peer = peer,
                                title = nameOf(peer.peerEd),
                                safety = safetyOf(peer.peerEd),
                                nowMs = nowMs,
                                showDivider = index > 0
                            )
                        }
                    }
                }
            }
        }
    }

    if (confirmRevoke) {
        AlertDialog(
            onDismissRequest = { confirmRevoke = false },
            containerColor = LatticeColors.SurfaceHigh,
            titleContentColor = LatticeColors.TextPrimary,
            textContentColor = LatticeColors.TextSecondary,
            title = { Text("Leave the network?", style = LatticeType.Title) },
            text = {
                Text(
                    "This device stops being a member of the network and starts " +
                        "advertising itself as unconfigured again. Bundles already " +
                        "relayed for the old network stay where they are.",
                    style = LatticeType.BodySecondary
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmRevoke = false
                    haptics.doubleSoftTap()
                    val ok = onRevokeOwn()
                    onNotice(if (ok) "ENROLLMENT REVOKED" else "REVOKE FAILED")
                }) {
                    Text("Revoke", color = LatticeColors.Danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRevoke = false }) {
                    Text("Cancel", color = LatticeColors.TextSecondary)
                }
            }
        )
    }
}

// ---------------------------------------------------------------------------
//  Section headers
// ---------------------------------------------------------------------------

@Composable
private fun SectionLabel(label: String, count: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label.uppercase(),
            style = LatticeType.SectionLabel,
            color = LatticeColors.TextTertiary
        )
        Spacer(modifier = Modifier.width(8.dp))
        Box(
            modifier = Modifier
                .clip(LatticeShapes.Chip)
                .background(LatticeColors.SurfaceHigh)
                .padding(horizontal = 6.dp, vertical = 1.dp)
        ) {
            Text(
                text = "$count",
                style = LatticeType.Caption.copy(fontSize = 10.sp),
                color = LatticeColors.TextSecondary
            )
        }
        Spacer(modifier = Modifier.weight(1f))
    }
}

// ---------------------------------------------------------------------------
//  This device
// ---------------------------------------------------------------------------

@Composable
private fun SelfEnrollmentCard(
    enrollment: EnrollmentInfo?,
    ownEd: ByteArray,
    ownFactoryTag: ByteArray,
    nowMs: Long,
    onCreateNetwork: () -> Unit,
    onBroadcastInvite: () -> Unit,
    onRevoke: () -> Unit
) {
    val isRoot = enrollment != null &&
        ownEd.isNotEmpty() &&
        enrollment.grantedBy.contentEquals(ownEd)
    val tone = if (enrollment != null) LatticeColors.Cyan else LatticeColors.Amber
    var keysOpen by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .latticeSurface(
                shape = LatticeShapes.Card,
                borderColor = tone.copy(alpha = 0.16f)
            )
            .padding(horizontal = 15.dp, vertical = 14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(tone.copy(alpha = 0.10f))
                    .border(1.dp, tone.copy(alpha = 0.24f), RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (enrollment != null) {
                        Icons.Default.CheckCircle
                    } else {
                        Icons.AutoMirrored.Filled.BluetoothSearching
                    },
                    contentDescription = null,
                    tint = tone,
                    modifier = Modifier.size(17.dp)
                )
            }
            Spacer(modifier = Modifier.width(11.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = "This device", style = LatticeType.ItemTitle)
                    Spacer(modifier = Modifier.width(7.dp))
                    AccentChip(
                        text = if (enrollment != null) "Enrolled" else "Unconfigured",
                        color = tone
                    )
                }
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = if (enrollment != null) {
                        "Network ${bytesToHex(enrollment.networkId).take(12).uppercase()}" +
                            if (isRoot) " · administered here" else " · enrolled"
                    } else {
                        "No network membership yet"
                    },
                    style = LatticeType.BodySecondary,
                    color = LatticeColors.TextSecondary
                )
            }
        }

        if (enrollment == null) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "Keys were generated on first boot. Enroll from an authority, " +
                    "or make this phone the authority for a new network.",
                style = LatticeType.BodySecondary,
                color = LatticeColors.TextSecondary
            )
            Spacer(modifier = Modifier.height(12.dp))
            PillButton(
                label = "Advertise to be enrolled",
                icon = {
                    Icon(
                        Icons.Default.RocketLaunch,
                        null,
                        tint = LatticeColors.Purple,
                        modifier = Modifier.size(13.dp)
                    )
                },
                color = LatticeColors.Purple,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    keysOpen = true
                    onBroadcastInvite()
                }
            )
            Spacer(modifier = Modifier.height(6.dp))
            PillButton(
                label = "Create network",
                icon = {
                    Icon(
                        Icons.Default.Hub,
                        null,
                        tint = LatticeColors.Cyan,
                        modifier = Modifier.size(13.dp)
                    )
                },
                color = LatticeColors.Cyan,
                modifier = Modifier.fillMaxWidth(),
                onClick = onCreateNetwork
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(LatticeShapes.Chip)
                    .clickable { keysOpen = !keysOpen }
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Text(
                    text = if (keysOpen) {
                        "Hide verification keys"
                    } else {
                        "Show verification keys"
                    },
                    style = LatticeType.Caption,
                    color = LatticeColors.TextSecondary
                )
                Spacer(modifier = Modifier.width(4.dp))
                Icon(
                    imageVector = if (keysOpen) {
                        Icons.Default.ExpandLess
                    } else {
                        Icons.Default.ExpandMore
                    },
                    contentDescription = null,
                    tint = LatticeColors.TextTertiary,
                    modifier = Modifier.size(14.dp)
                )
            }
            if (keysOpen) {
                Spacer(modifier = Modifier.height(8.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(LatticeShapes.CardSmall)
                        .background(LatticeColors.SurfaceMid)
                        .padding(horizontal = 11.dp, vertical = 10.dp)
                ) {
                    KeyValueRow(
                        label = "Factory tag",
                        value = bytesToHex(ownFactoryTag).uppercase(),
                        valueColor = LatticeColors.Amber
                    )
                    Spacer(modifier = Modifier.height(7.dp))
                    KeyValueRow(
                        label = "Node key",
                        value = bytesToHex(ownEd).take(8).uppercase(),
                        valueColor = LatticeColors.TextPrimary
                    )
                    Spacer(modifier = Modifier.height(7.dp))
                    Text(
                        text = "Match these with the enrolling phone.",
                        style = LatticeType.Caption,
                        color = LatticeColors.TextTertiary
                    )
                }
            }
            return@Column
        }

        Spacer(modifier = Modifier.height(11.dp))
        HairlineDivider()
        Spacer(modifier = Modifier.height(10.dp))

        Text(
            text = roleWords(enrollment.roleFlags),
            style = LatticeType.Body,
            color = LatticeColors.Purple
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = "${formatBudget(enrollment.ttlSecs)} bundle · " +
                "${formatBytes(enrollment.storageBytes.toLong())} storage · " +
                if (isRoot) "you are the authority" else "enrolled by an authority",
            style = LatticeType.BodySecondary,
            color = LatticeColors.TextSecondary
        )

        Spacer(modifier = Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            GrantExpiryRow(
                label = "Grant expires",
                expiresAtSec = enrollment.expiresAt,
                nowMs = nowMs
            )
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = "Leave network",
                style = LatticeType.Caption,
                color = LatticeColors.Danger,
                modifier = Modifier
                    .clip(LatticeShapes.Chip)
                    .clickable { onRevoke() }
                    .padding(horizontal = 8.dp, vertical = 6.dp)
            )
        }
    }
}

// ---------------------------------------------------------------------------
//  Discovered, unconfigured node
// ---------------------------------------------------------------------------

@Composable
private fun InviteCard(
    invite: ProvisionInviteInfo,
    canIssue: Boolean,
    outcome: GrantOutcome?,
    provisioned: ProvisionedPeerInfo?,
    pending: PendingGrant?,
    nowMs: Long,
    onIssue: (Int, Int, Int, Int) -> Boolean,
    onNotice: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val haptics = rememberLatticeHaptics()

    val tone by animateColorAsState(
        targetValue = when {
            provisioned != null -> LatticeColors.Cyan
            outcome == GrantOutcome.SENT -> LatticeColors.Cyan
            outcome == GrantOutcome.TIMEOUT -> LatticeColors.Amber
            else -> LatticeColors.Purple
        },
        animationSpec = tween(LatticeMotion.STATUS_MUTATION_MS, easing = LinearEasing),
        label = "inviteTone"
    )

    val subtitle = when {
        provisioned != null -> {
            val age = formatRelativeTime(provisioned.issuedAt * 1000L, nowMs)
            if (age == "now") "Enrolled just now" else "Enrolled $age ago"
        }
        pending != null || outcome == GrantOutcome.SENT ->
            "Grant sent · awaiting the node's signature"
        outcome == GrantOutcome.TIMEOUT ->
            "No signature yet · node may be out of range"
        else -> "Factory-fresh · not enrolled"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .latticeSurface(
                shape = LatticeShapes.Card,
                borderColor = tone.copy(alpha = 0.18f)
            )
            .padding(horizontal = 14.dp, vertical = 13.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(LatticeShapes.CardSmall)
                .clickable {
                    haptics.softTap()
                    expanded = !expanded
                },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(tone.copy(alpha = 0.10f))
                    .border(1.dp, tone.copy(alpha = 0.24f), RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = when {
                        provisioned != null -> Icons.Default.CheckCircle
                        outcome == GrantOutcome.SENT || pending != null ->
                            Icons.Default.HourglassEmpty
                        else -> Icons.AutoMirrored.Filled.BluetoothSearching
                    },
                    contentDescription = null,
                    tint = tone,
                    modifier = Modifier.size(17.dp)
                )
            }
            Spacer(modifier = Modifier.width(11.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = invite.model.ifBlank { "Unconfigured node" },
                        style = LatticeType.ItemTitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.width(7.dp))
                    AccentChip(
                        text = when {
                            provisioned != null -> "Enrolled"
                            outcome == GrantOutcome.SENT -> "Grant sent"
                            outcome == GrantOutcome.TIMEOUT -> "Timed out"
                            else -> "New"
                        },
                        color = tone
                    )
                }
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = subtitle,
                    style = LatticeType.BodySecondary,
                    color = if (outcome == GrantOutcome.TIMEOUT) {
                        LatticeColors.Amber
                    } else {
                        LatticeColors.TextSecondary
                    }
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            if (canIssue && provisioned == null && pending == null) {
                Icon(
                    imageVector = if (expanded) {
                        Icons.Default.ExpandLess
                    } else {
                        Icons.Default.ExpandMore
                    },
                    contentDescription = if (expanded) "Collapse grant" else "Review grant",
                    tint = LatticeColors.TextTertiary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        if (pending != null || outcome == GrantOutcome.SENT) {
            Spacer(modifier = Modifier.height(10.dp))
            ShimmerLine(active = true, modifier = Modifier.fillMaxWidth())
        } else if (outcome == GrantOutcome.TIMEOUT) {
            Spacer(modifier = Modifier.height(9.dp))
            Text(
                text = "No acknowledgement. The node may be out of range.",
                style = LatticeType.Caption,
                color = LatticeColors.Amber
            )
        }

        if (expanded && canIssue && provisioned == null && pending == null) {
            Spacer(modifier = Modifier.height(12.dp))
            HairlineDivider()
            Spacer(modifier = Modifier.height(11.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(LatticeShapes.CardSmall)
                    .background(LatticeColors.SurfaceMid)
                    .padding(horizontal = 11.dp, vertical = 10.dp)
            ) {
                KeyValueRow(
                    label = "Factory tag",
                    value = bytesToHex(invite.factoryTag).uppercase(),
                    valueColor = LatticeColors.Amber
                )
                Spacer(modifier = Modifier.height(7.dp))
                KeyValueRow(
                    label = "Node key",
                    value = bytesToHex(invite.peerEd).take(8).uppercase(),
                    valueColor = LatticeColors.TextPrimary
                )
                Spacer(modifier = Modifier.height(7.dp))
                Text(
                    text = "Match these with the node's own screen before sealing.",
                    style = LatticeType.Caption,
                    color = LatticeColors.TextTertiary
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
            GrantComposer(
                onIssue = { role, ttl, storage, validity ->
                    val ok = onIssue(role, ttl, storage, validity)
                    if (ok) expanded = false
                    ok
                },
                onNotice = onNotice
            )
        } else if (expanded && !canIssue && provisioned == null) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "Create a network above before enrolling nodes.",
                style = LatticeType.BodySecondary,
                color = LatticeColors.TextSecondary
            )
        }
    }
}

// ---------------------------------------------------------------------------
//  Grant composer
// ---------------------------------------------------------------------------

@Composable
private fun GrantComposer(
    onIssue: (Int, Int, Int, Int) -> Boolean,
    onNotice: (String) -> Unit
) {
    val haptics = rememberLatticeHaptics()
    var role by remember { mutableStateOf(MeshRole.RELAY or MeshRole.STORE) }
    var ttlHours by remember { mutableStateOf(24f) }
    var storageMb by remember { mutableStateOf(16f) }
    var validityHours by remember { mutableStateOf(1f) }

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "Permissions",
            style = LatticeType.Caption,
            color = LatticeColors.TextTertiary
        )
        Spacer(modifier = Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            RoleToggle(
                label = "RELAY",
                selected = role and MeshRole.RELAY != 0,
                color = LatticeColors.Cyan,
                modifier = Modifier.weight(1f)
            ) {
                role = role xor MeshRole.RELAY
                haptics.softTap()
            }
            RoleToggle(
                label = "STORE",
                selected = role and MeshRole.STORE != 0,
                color = LatticeColors.Amber,
                modifier = Modifier.weight(1f)
            ) {
                role = role xor MeshRole.STORE
                haptics.softTap()
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            RoleToggle(
                label = "ANNOUNCE",
                selected = role and MeshRole.ANNOUNCE != 0,
                color = LatticeColors.Purple,
                modifier = Modifier.weight(1f)
            ) {
                role = role xor MeshRole.ANNOUNCE
                haptics.softTap()
            }
            RoleToggle(
                label = "DIRECT",
                selected = role and MeshRole.DIRECT != 0,
                color = LatticeColors.Cyan,
                modifier = Modifier.weight(1f)
            ) {
                role = role xor MeshRole.DIRECT
                haptics.softTap()
            }
        }

        Spacer(modifier = Modifier.height(14.dp))
        LatticeSlider(
            label = "Bundle TTL",
            valueLabel = "${ttlHours.toInt()} h",
            fraction = (ttlHours - 1f) / 167f,
            tone = LatticeColors.Amber,
            onFraction = { ttlHours = 1f + it * 167f }
        )
        Spacer(modifier = Modifier.height(10.dp))
        LatticeSlider(
            label = "Storage budget",
            valueLabel = "${storageMb.toInt()} MB",
            fraction = (storageMb - 1f) / 255f,
            tone = LatticeColors.Purple,
            onFraction = { storageMb = 1f + it * 255f }
        )
        Spacer(modifier = Modifier.height(10.dp))
        LatticeSlider(
            label = "Grant validity",
            valueLabel = "${validityHours.toInt()} h",
            fraction = (validityHours - 0.25f) / 23.75f,
            tone = LatticeColors.Cyan,
            onFraction = { validityHours = 0.25f + it * 23.75f }
        )

        Spacer(modifier = Modifier.height(14.dp))
        PillButton(
            label = "Seal grant",
            icon = {
                Icon(
                    Icons.Default.Lock,
                    null,
                    tint = LatticeColors.Cyan,
                    modifier = Modifier.size(13.dp)
                )
            },
            color = LatticeColors.Cyan,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                val ok = onIssue(
                    role,
                    (ttlHours.toInt() * 3_600).coerceAtLeast(60),
                    (storageMb.toInt() * 1_048_576).coerceAtLeast(65_536),
                    (validityHours.toInt() * 3_600).coerceAtLeast(300)
                )
                if (!ok) onNotice("GRANT FAILED")
            }
        )
        Spacer(modifier = Modifier.height(7.dp))
        Text(
            text = "Encrypted to this node's X25519 key. Only it can open the grant.",
            style = LatticeType.Caption,
            color = LatticeColors.TextTertiary
        )
    }
}

@Composable
private fun RoleToggle(
    label: String,
    selected: Boolean,
    color: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Row(
        modifier = modifier
            .clip(LatticeShapes.Chip)
            .background(if (selected) color.copy(alpha = 0.14f) else LatticeColors.SurfaceHigh)
            .border(
                1.dp,
                if (selected) color.copy(alpha = 0.40f) else LatticeColors.Border,
                LatticeShapes.Chip
            )
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(5.dp)
                .clip(CircleShape)
                .background(if (selected) color else LatticeColors.TextTertiary)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = label,
            style = LatticeType.Caption.copy(
                fontWeight = FontWeight.SemiBold,
                fontSize = 10.sp,
                letterSpacing = 0.5.sp
            ),
            color = if (selected) color else LatticeColors.TextTertiary,
            maxLines = 1
        )
    }
}

/**
 * A slider that is dragged anywhere on its card.
 *
 * The fill is animated, so the thumb never jumps: the bar catches up with the
 * finger over 220 ms instead of teleporting.
 */
@Composable
private fun LatticeSlider(
    label: String,
    valueLabel: String,
    fraction: Float,
    tone: Color,
    onFraction: (Float) -> Unit
) {
    val animated by animateFloatAsState(
        targetValue = fraction.coerceIn(0f, 1f),
        animationSpec = tween(LatticeMotion.STATUS_MUTATION_MS, easing = LatticeMotion.FluidEase),
        label = "sliderFill"
    )
    var width by remember { mutableStateOf(0f) }
    val currentWidth by rememberUpdatedState(width)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .onSizeChanged { width = it.width.toFloat() }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { pos ->
                        if (currentWidth > 0f) {
                            onFraction((pos.x / currentWidth).coerceIn(0f, 1f))
                        }
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        if (currentWidth > 0f) {
                            onFraction((change.position.x / currentWidth).coerceIn(0f, 1f))
                        }
                    }
                )
            }
            .padding(vertical = 5.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = label,
                style = LatticeType.Caption,
                color = LatticeColors.TextSecondary
            )
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = valueLabel,
                style = LatticeType.MonoValue.copy(fontSize = 11.sp),
                color = tone
            )
        }
        Spacer(modifier = Modifier.height(7.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .clip(CircleShape)
                .background(LatticeColors.SurfaceHigh)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(animated)
                    .height(3.dp)
                    .clip(CircleShape)
                    .background(tone.copy(alpha = 0.85f))
            )
        }
    }
}

// ---------------------------------------------------------------------------
//  Enrolled node
// ---------------------------------------------------------------------------

@Composable
private fun ProvisionedRow(
    peer: ProvisionedPeerInfo,
    title: String?,
    safety: ByteArray,
    nowMs: Long,
    showDivider: Boolean
) {
    var expanded by remember { mutableStateOf(false) }
    val age = formatRelativeTime(peer.issuedAt * 1000L, nowMs)
    val remainingMs = peer.expiresAt * 1000L - nowMs
    val expired = remainingMs <= 0L
    val tone = if (expired) LatticeColors.Amber else LatticeColors.Cyan

    Column(modifier = Modifier.fillMaxWidth()) {
        if (showDivider) HairlineDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(LatticeColors.CyanGhost)
                    .border(1.dp, LatticeColors.Cyan.copy(alpha = 0.24f), RoundedCornerShape(9.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = null,
                    tint = LatticeColors.Cyan,
                    modifier = Modifier.size(15.dp)
                )
            }
            Spacer(modifier = Modifier.width(11.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title?.takeIf { it.isNotBlank() }
                        ?: bytesToHex(peer.peerEd).take(12).uppercase(),
                    style = LatticeType.ItemTitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = roleSummary(peer.roleFlags) +
                        " · ${formatBytes(peer.storageBytes.toLong())} · " +
                        if (expired) "expired" else "${formatTtlCompact(remainingMs)} left",
                    style = LatticeType.MonoMetric,
                    color = LatticeColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Icon(
                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = if (expanded) "Hide grant details" else "Grant details",
                tint = LatticeColors.TextTertiary,
                modifier = Modifier.size(16.dp)
            )
        }

        if (expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 41.dp, bottom = 12.dp)
            ) {
                KeyValueRow(
                    label = "Safety",
                    value = bytesToHex(safety).take(6).uppercase(),
                    valueColor = LatticeColors.TextPrimary
                )
                Spacer(modifier = Modifier.height(6.dp))
                KeyValueRow(
                    label = "Grant expires",
                    value = if (expired) "EXPIRED" else formatTtlCompact(remainingMs),
                    valueColor = tone
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = if (age == "now") "Granted just now" else "Granted $age ago",
                    style = LatticeType.Caption,
                    color = LatticeColors.TextTertiary
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
//  Countdown + micro ring
// ---------------------------------------------------------------------------

@Composable
private fun GrantExpiryRow(label: String, expiresAtSec: Long, nowMs: Long) {
    val remainingMs = expiresAtSec * 1000L - nowMs
    val expired = remainingMs <= 0L
    val tone = if (expired) LatticeColors.Amber else LatticeColors.Cyan

    // A 24-hour window makes the ring a coarse clock, but a steady one.
    val progress = (remainingMs.toFloat() / (24f * 60f * 60f * 1000f)).coerceIn(0f, 1f)

    Row(verticalAlignment = Alignment.CenterVertically) {
        MicroRing(progress = progress, color = tone)
        Spacer(modifier = Modifier.width(9.dp))
        Column {
            Text(
                text = label.uppercase(),
                style = LatticeType.Caption.copy(letterSpacing = 0.6.sp),
                color = LatticeColors.TextTertiary
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = if (expired) "EXPIRED" else formatTtlCompact(remainingMs),
                style = LatticeType.MonoValue.copy(fontSize = 11.sp),
                color = tone
            )
        }
    }
}

@Composable
private fun MicroRing(progress: Float, color: Color) {
    Canvas(modifier = Modifier.size(20.dp)) {
        val stroke = 1.5f
        drawCircle(
            color = color.copy(alpha = 0.18f),
            style = Stroke(width = stroke)
        )
        drawArc(
            color = color,
            startAngle = -90f,
            sweepAngle = 360f * progress.coerceIn(0f, 1f),
            useCenter = false,
            style = Stroke(width = stroke)
        )
    }
}

// ---------------------------------------------------------------------------
//  Empty states
// ---------------------------------------------------------------------------

@Composable
private fun EmptyInvitesCard() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .latticeSurface(color = LatticeColors.SurfaceLow, borderColor = LatticeColors.Border)
            .padding(horizontal = 16.dp, vertical = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Filled.BluetoothSearching,
            contentDescription = null,
            tint = LatticeColors.Purple,
            modifier = Modifier.size(24.dp)
        )
        Spacer(modifier = Modifier.height(9.dp))
        Text(text = "No unconfigured nodes", style = LatticeType.ItemTitle)
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "A factory-fresh node advertises itself the moment it comes up. " +
                "Bring one within Bluetooth range.",
            style = LatticeType.BodySecondary,
            color = LatticeColors.TextTertiary,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
    }
}

@Composable
private fun EmptyProvisionedCard() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .latticeSurface(color = LatticeColors.SurfaceLow, borderColor = LatticeColors.Border)
            .padding(horizontal = 16.dp, vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(text = "No nodes enrolled yet", style = LatticeType.ItemTitle)
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "Seal a grant above and the node becomes part of the network.",
            style = LatticeType.BodySecondary,
            color = LatticeColors.TextTertiary,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
    }
}

// ---------------------------------------------------------------------------
//  Helpers
// ---------------------------------------------------------------------------

/** Compact role summary, e.g. "RELAY+STORE". */
private fun roleSummary(flags: Int): String {
    if (flags == 0) return "NONE"
    val parts = mutableListOf<String>()
    if (flags and MeshRole.RELAY != 0) parts += "RELAY"
    if (flags and MeshRole.STORE != 0) parts += "STORE"
    if (flags and MeshRole.ANNOUNCE != 0) parts += "ANNOUNCE"
    if (flags and MeshRole.DIRECT != 0) parts += "DIRECT"
    return parts.joinToString("+")
}

/** Human-readable role summary for sans-serif copy, e.g. "Relay · Store". */
private fun roleWords(flags: Int): String {
    if (flags == 0) return "No special roles"
    val parts = mutableListOf<String>()
    if (flags and MeshRole.RELAY != 0) parts += "Relay"
    if (flags and MeshRole.STORE != 0) parts += "Store"
    if (flags and MeshRole.ANNOUNCE != 0) parts += "Announce"
    if (flags and MeshRole.DIRECT != 0) parts += "Direct"
    return parts.joinToString(" · ")
}

/** Label in sans, value in monospace — hardware data only. */
@Composable
private fun KeyValueRow(
    label: String,
    value: String,
    valueColor: Color = LatticeColors.TextPrimary
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = LatticeType.Caption,
            color = LatticeColors.TextSecondary
        )
        Spacer(modifier = Modifier.weight(1f))
        Text(
            text = value,
            style = LatticeType.MonoValue.copy(fontSize = 11.sp),
            color = valueColor
        )
    }
}

// ---------------------------------------------------------------------------
//  Local pill button
// ---------------------------------------------------------------------------

@Composable
private fun PillButton(
    label: String,
    icon: @Composable () -> Unit,
    color: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.97f else 1f,
        animationSpec = LatticeMotion.ElasticSqueeze,
        label = "pillSqueeze"
    )

    Row(
        modifier = modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(LatticeShapes.Chip)
            .background(color.copy(alpha = 0.10f))
            .clickable(interactionSource = interaction, indication = null) { onClick() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        icon()
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = label.uppercase(),
            style = LatticeType.MonoLabel.copy(letterSpacing = 0.6.sp),
            color = color,
            maxLines = 1
        )
    }
}
