package mesh.ui.lattice

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import mesh.transport.EnrollmentInfo
import mesh.transport.DutyPlanInfo
import mesh.transport.FragmentProgressInfo
import mesh.transport.LinkCapabilityInfo
import mesh.transport.LiveNode
import mesh.transport.MeshForegroundService
import mesh.transport.MeshHealthInfo
import mesh.transport.MeshRole
import mesh.transport.PeerInfo
import mesh.transport.ProvisionInviteInfo
import mesh.transport.ProvisionedPeerInfo
import mesh.transport.ProvisioningState
import mesh.transport.QueuedBundleInfo
import mesh.transport.TransmissionLogEntry
import mesh.transport.UiMessage
import mesh.ui.bytesToHex

/**
 * The Lattice shell: primary destinations, message threads and system screens.
 *
 * Messaging stays separate from People, Groups and the Network explorer, while
 * administrative controls remain in the Settings drawer.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun LatticeApp(
    bound: Boolean,
    service: MeshForegroundService?,
    status: String,
    refreshKey: Int,
    onScanQr: () -> Unit,
    onRefreshRequest: () -> Unit,
    demo: Boolean = false
) {
    val now = remember { System.currentTimeMillis() }
    val demoNodes = remember {
        val keyA = ByteArray(32) { (it + 1).toByte() }
        val keyB = ByteArray(32) { (it + 33).toByte() }
        val keyC = ByteArray(32) { (it + 65).toByte() }
        listOf(
            LiveNode(
                address = "AA:BB:CC:00:11:22",
                nickname = "Node_Echo_Alpha",
                peerEd = keyA,
                peerX = keyA,
                rssi = -64,
                connected = true,
                trustLevel = 2,
                lastSeenAt = now - 8_000L
            ),
            LiveNode(
                address = "AA:BB:CC:33:44:55",
                nickname = "Node_Sierra_Relay",
                peerEd = keyB,
                peerX = keyB,
                rssi = -78,
                connected = true,
                trustLevel = 1,
                lastSeenAt = now - 21_000L
            ),
            LiveNode(
                address = "",
                nickname = "Dave",
                peerEd = keyC,
                peerX = keyC,
                rssi = Int.MIN_VALUE,
                connected = false,
                trustLevel = 1,
                lastSeenAt = now - 1_800_000L
            )
        )
    }
    val demoMessages = remember {
        val keyA = ByteArray(32) { (it + 1).toByte() }
        val keyC = ByteArray(32) { (it + 65).toByte() }
        val keySarah = ByteArray(32) { (it + 97).toByte() }
        mutableStateOf(
            listOf(
                UiMessage("A1B2C3D4", keyA, "Transmit command received.", false, true, now - 320_000L),
                UiMessage("C18842", keyA, "Acknowledged command. Moving to secondary waypoint.", true, true, now - 280_000L),
                UiMessage("C1884203", keyA, "I will confirm once we reach the secondary location.", true, true, now - 150_000L),
                UiMessage("C2D4E6F8", keyC, "Packet securely cached in local storage database", false, true, now - 24_000L),
                UiMessage("51A9B7C2", keySarah, "Sarah: Transmitting field topography coordinates...", false, true, now - 10_000L)
            )
        )
    }

    val demoIdentity = remember { ByteArray(32) { (it * 7 + 3).toByte() } }
    val demoProvisionInvites = remember {
        listOf(
            ProvisionInviteInfo(
                peerEd = ByteArray(32) { (it * 11 + 7).toByte() },
                peerX = ByteArray(32) { (it * 13 + 5).toByte() },
                factoryTag = ByteArray(8) { (it * 7 + 3).toByte() },
                model = "LATTICE-NODE-01"
            )
        )
    }
    val demoProvisionPeers = remember {
        listOf(
            ProvisionedPeerInfo(
                peerEd = ByteArray(32) { (it + 33).toByte() },
                networkId = ByteArray(16) { (it + 1).toByte() },
                roleFlags = 3,
                ttlSecs = 86_400,
                storageBytes = 1_048_576,
                grantId = ByteArray(16) { (it * 3 + 2).toByte() },
                grantedBy = demoIdentity,
                issuedAt = (now / 1000L) - 3_600L,
                expiresAt = (now / 1000L) + 86_400L
            )
        )
    }
    var demoEnrollment by remember { mutableStateOf<EnrollmentInfo?>(null) }
    var demoStrategy by remember { mutableStateOf("epidemic") }
    var demoEmergency by remember { mutableStateOf(false) }
    val demoLogs = remember {
        listOf(
            TransmissionLogEntry(
                logId = ByteArray(16) { 1 },
                packetId = ByteArray(16) { (it * 3 + 2).toByte() },
                peerHint = ByteArray(8) { (it + 7).toByte() },
                action = 1,
                timestampMs = now - 42_000L,
                signature = ByteArray(64) { (it * 5).toByte() }
            ),
            TransmissionLogEntry(
                logId = ByteArray(16) { 2 },
                packetId = ByteArray(16) { (it * 3 + 2).toByte() },
                peerHint = ByteArray(8) { (it + 7).toByte() },
                action = 3,
                timestampMs = now - 36_000L,
                signature = ByteArray(64) { (it * 7).toByte() }
            ),
            TransmissionLogEntry(
                logId = ByteArray(16) { 3 },
                packetId = ByteArray(16) { (it * 11 + 4).toByte() },
                peerHint = ByteArray(8) { (it + 21).toByte() },
                action = 0,
                timestampMs = now - 12_000L,
                signature = ByteArray(64) { (it * 9).toByte() }
            )
        )
    }
    val demoPeers = remember {
        listOf(
            PeerInfo(
                peerEd = ByteArray(32) { (it + 1).toByte() },
                peerX = ByteArray(32) { (it * 3 + 5).toByte() },
                nickname = "Node_Echo_Alpha",
                trustLevel = 2,
                lastSeenAt = now - 8_000L
            ),
            PeerInfo(
                peerEd = ByteArray(32) { (it + 33).toByte() },
                peerX = ByteArray(32) { (it * 5 + 11).toByte() },
                nickname = "Node_Sierra_Relay",
                trustLevel = 1,
                lastSeenAt = now - 21_000L
            ),
            PeerInfo(
                peerEd = ByteArray(32) { (it + 65).toByte() },
                peerX = ByteArray(32) { (it * 9 + 2).toByte() },
                nickname = "Dave",
                trustLevel = 1,
                lastSeenAt = now - 1_800_000L
            )
        )
    }
    var demoQueuedBundles by remember {
        mutableStateOf(
        listOf(
            QueuedBundleInfo(
                packetId = ByteArray(16) { (it * 3 + 2).toByte() },
                destHint = ByteArray(8) { (it + 7).toByte() },
                ttl = 7,
                maxHops = 7,
                hopCount = 2,
                priority = 50,
                status = 0,
                custody = false,
                sizeBytes = 184,
                expiresAtMs = now + 23 * 60 * 60 * 1_000L + 54 * 60 * 1_000L,
                createdAtMs = now - 6 * 60 * 1_000L
            ),
            QueuedBundleInfo(
                packetId = ByteArray(16) { (it * 7 + 5).toByte() },
                destHint = ByteArray(8) { (it + 19).toByte() },
                ttl = 7,
                maxHops = 7,
                hopCount = 1,
                priority = 20,
                status = 0,
                custody = true,
                sizeBytes = 96,
                expiresAtMs = now + 21 * 60 * 60 * 1_000L + 12 * 60 * 1_000L,
                createdAtMs = now - 2 * 60 * 60 * 1_000L
            )
        )
        )
    }
    val demoFragments = remember {
        listOf(
            FragmentProgressInfo(
                total = 7,
                received = listOf(0, 1, 2, 3),
                missing = listOf(4, 5, 6),
                msgId = ByteArray(16) { (it * 5 + 3).toByte() }
            )
        )
    }

    val nodes: List<LiveNode> = if (demo) {
        demoNodes
    } else {
        service?.nodesState?.value ?: emptyList()
    }
    val messages: List<UiMessage> = if (demo) {
        demoMessages.value
    } else {
        service?.messagesState?.value ?: emptyList()
    }
    val health: MeshHealthInfo = if (demo) {
        MeshHealthInfo(
            queued = 3,
            queuedBytes = 12_480,
            seen = 42,
            neighbors = nodes.size,
            custody = 1,
            links = 1,
            strategy = demoStrategy
        )
    } else {
        service?.healthState?.value ?: MeshHealthInfo()
    }
    val duty: DutyPlanInfo? = if (demo) {
        DutyPlanInfo(
            mode = if (demoEmergency) 2 else 1,
            scanWindowMs = 4_000,
            scanIntervalMs = 30_000,
            advertiseIntervalMs = 5_000,
            connectWindowMs = 6_000,
            reason = if (demoEmergency) "emergency override" else "stable neighbourhood"
        )
    } else {
        service?.dutyState?.value
    }
    var demoConvergence by remember {
        mutableStateOf(listOf(LinkCapabilityInfo(0, 512, true, false, 240, true)))
    }
    val convergence: List<LinkCapabilityInfo> = if (demo) {
        demoConvergence
    } else {
        service?.convergenceState?.value ?: emptyList()
    }
    val txLogs: List<TransmissionLogEntry> = if (demo) {
        demoLogs
    } else {
        service?.transmissionLogsState?.value ?: emptyList()
    }
    val queuedBundles: List<QueuedBundleInfo> = if (demo) {
        demoQueuedBundles
    } else {
        service?.queuedBundlesState?.value ?: emptyList()
    }
    val fragments: List<FragmentProgressInfo> = if (demo) {
        demoFragments
    } else {
        service?.fragmentsState?.value ?: emptyList()
    }

    var search by remember { mutableStateOf("") }
    var tab by remember { mutableStateOf(LatticeTab.CHATS) }
    var settingsOpen by remember { mutableStateOf(false) }
    var logsOpen by remember { mutableStateOf(false) }
    var custodyOpen by remember { mutableStateOf(false) }
    var groupOpen by remember { mutableStateOf(false) }
    var identityOpen by remember { mutableStateOf(false) }
    var provisionOpen by remember { mutableStateOf(false) }
    var selectedNode by remember { mutableStateOf<LiveNode?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var demoNextId by remember { mutableStateOf(100) }

    val haptics = rememberLatticeHaptics()
    val scope = rememberCoroutineScope()

    // System back unwinds one level of the in-app navigation stack at a
    // time: admin screens and overlays first, then thread/group, then the
    // search query. Only at the inbox root does back fall through to the
    // activity, finishing it — the standard messenger contract. Without
    // this, back inside a conversation finished the whole activity.
    BackHandler(
        enabled = settingsOpen || logsOpen || custodyOpen ||
            identityOpen || provisionOpen || groupOpen ||
            selectedNode != null || search.isNotBlank() || tab != LatticeTab.CHATS
    ) {
        when {
            custodyOpen -> custodyOpen = false
            logsOpen -> logsOpen = false
            identityOpen -> identityOpen = false
            provisionOpen -> provisionOpen = false
            settingsOpen -> {
                settingsOpen = false
                if (tab == LatticeTab.SETTINGS) tab = LatticeTab.CHATS
            }
            groupOpen -> groupOpen = false
            selectedNode != null -> selectedNode = null
            search.isNotBlank() -> search = ""
            tab != LatticeTab.CHATS -> tab = LatticeTab.CHATS
        }
    }

    // Keep the selected node fresh (new RSSI / link state) without changing key.
    LaunchedEffect(nodes, refreshKey) {
        val current = selectedNode ?: return@LaunchedEffect
        val fresh = nodes.firstOrNull {
            it.peerEd.isNotEmpty() && it.peerEd.contentEquals(current.peerEd)
        }
        if (fresh != null) selectedNode = fresh
    }

    LaunchedEffect(notice) {
        if (notice != null) {
            delay(2_200)
            notice = null
        }
    }

    val screenKey = when {
        logsOpen -> "logs"
        custodyOpen -> "custody"
        identityOpen -> "keys"
        provisionOpen -> "provision"
        groupOpen -> "group"
        selectedNode != null -> "node"
        else -> when (tab) {
            LatticeTab.CHATS, LatticeTab.SETTINGS -> "inbox"
            LatticeTab.PEOPLE -> "people"
            LatticeTab.NETWORK -> "network"
            LatticeTab.GROUPS -> "groups"
        }
    }

    val threadNode = selectedNode
    val threadMessages = when {
        groupOpen -> messages
        threadNode != null && threadNode.peerEd.isNotEmpty() ->
            messages.filter { it.senderEd.contentEquals(threadNode.peerEd) }
        else -> emptyList()
    }

    fun openNode(node: LiveNode) {
        selectedNode = node
        groupOpen = false
    }

    fun appendDemoMessage(senderEd: ByteArray, text: String, willConfirm: Boolean): String {
        val id = "local-${demoNextId++}"
        demoMessages.value = demoMessages.value + UiMessage(
            id = id,
            senderEd = senderEd,
            body = text,
            isOutgoing = true,
            confirmed = false,
            timestampMs = System.currentTimeMillis()
        )
        if (willConfirm) {
            scope.launch {
                delay(900)
                demoMessages.value = demoMessages.value.map { message ->
                    if (message.id == id) message.copy(confirmed = true) else message
                }
            }
        }
        return id
    }

    fun sendToNode(node: LiveNode, text: String): Boolean {
        if (demo) {
            appendDemoMessage(node.peerEd, text, willConfirm = node.connected)
            return true
        }
        if (node.peerEd.size != 32 || node.peerX.size != 32) return false
        return service?.sendDirectMessage(
            node.peerEd,
            node.peerX,
            text.toByteArray(Charsets.UTF_8)
        ) ?: false
    }

    fun sendGroup(text: String): Boolean {
        if (demo) {
            val target = nodes.firstOrNull { it.connected } ?: nodes.firstOrNull()
                ?: return false
            appendDemoMessage(demoIdentity, text, willConfirm = target.connected)
            return true
        }
        val targets = nodes.filter {
            it.connected && it.peerEd.size == 32 && it.peerX.size == 32
        }
        if (targets.isEmpty()) return false
        var any = false
        for (target in targets) {
            any = sendToNode(target, text) || any
        }
        return any
    }

    fun cycleStrategy() {
        val current = health.strategy.lowercase()
        val next = when (current) {
            "epidemic" -> "prophet"
            "prophet" -> "spray"
            else -> "epidemic"
        }
        if (demo) demoStrategy = next else service?.setStrategy(next)
        notice = "ROUTING • ${next.uppercase()}"
    }

    fun toggleEmergency() {
        val active = if (demo) demoEmergency else duty?.mode == 2
        val next = !active
        if (demo) demoEmergency = next else service?.setEmergencyBoost(next)
        notice = "POWER • ${if (next) "EMERGENCY BOOST" else "ADAPTIVE"}"
    }

    fun openTransmissionLog() {
        logsOpen = true
        custodyOpen = false
        identityOpen = false
        provisionOpen = false
        groupOpen = false
        selectedNode = null
        service?.refreshTransmissionLogs()
    }

    fun openCustodyQueue() {
        custodyOpen = true
        logsOpen = false
        identityOpen = false
        provisionOpen = false
        groupOpen = false
        selectedNode = null
        service?.refreshQueue()
    }

    /**
     * Accept custody of a queued bundle.
     *
     * The act is deliberate: it signs a receipt that tells the mesh this node
     * will not drop the bundle silently, so it only happens from the admin
     * surface and never from the conversation itself.
     */
    fun acceptCustody(bundle: QueuedBundleInfo): Boolean {
        if (demo) {
            demoQueuedBundles = demoQueuedBundles.map { held ->
                if (held.packetId.contentEquals(bundle.packetId)) {
                    held.copy(custody = true)
                } else {
                    held
                }
            }
            notice = "CUSTODY ACCEPTED • ${shortPacketId(bundle.packetId.joinToString("") { "%02x".format(it) })}"
            return true
        }
        val ok = service?.takeCustody(bundle.packetId) == true
        notice = if (ok) {
            "CUSTODY ACCEPTED • RECEIPT SIGNED"
        } else {
            "CUSTODY REFUSED • BUNDLE NOT HELD"
        }
        return ok
    }

    /** Cycle a convergence layer on or off. */
    fun toggleConvergence(layer: LinkCapabilityInfo) {
        if (demo) {
            demoConvergence = demoConvergence.map { held ->
                if (held.kind == layer.kind) held.copy(available = !held.available) else held
            }
            notice = "LAYER • ${layer.label} ${if (layer.available) "OFF" else "ON"}"
            return
        }
        val ok = service?.setConvergence(layer.kind, !layer.available) == true
        notice = if (ok) {
            "LAYER • ${layer.label} ${if (layer.available) "OFF" else "ON"}"
        } else {
            "LAYER • ${layer.label} UNCHANGED"
        }
    }

    /**
     * Nodes that already hold the latest group message, counting this device.
     *
     * The router only knows how many *peers* have handled a bundle, so this
     * device is added back in — it obviously holds its own copy.
     */
    val groupCarriers = remember(messages, nodes) {
        if (demo) {
            7
        } else {
            messages.lastOrNull()?.id?.takeIf { it.length == 32 }?.let { id ->
                val packet = ByteArray(16) { i ->
                    id.substring(i * 2, i * 2 + 2).toInt(16).toByte()
                }
                (service?.bundleCarriers(packet) ?: 0) + 1
            } ?: 1
        }
    }

    /** Nodes in the mesh group, counting this device. */
    val groupMembers = remember(nodes) {
        if (demo) 9 else nodes.size + 1
    }
    val animationsEnabled = rememberLatticeAnimationsEnabled()
    val showsPrimaryNavigation = screenKey in setOf("inbox", "people", "network", "groups")
    val contentKey = if (showsPrimaryNavigation) "primary" else screenKey
    val primaryTabs = remember {
        listOf(LatticeTab.CHATS, LatticeTab.PEOPLE, LatticeTab.NETWORK, LatticeTab.GROUPS)
    }
    val pagerState = rememberPagerState(
        initialPage = primaryTabs.indexOf(tab).coerceAtLeast(0),
        pageCount = { primaryTabs.size }
    )

    // Bottom-bar taps and direct destination changes animate the same physical
    // page that a horizontal swipe moves. Reduced-motion jumps preserve access
    // without an animated transition.
    LaunchedEffect(tab, showsPrimaryNavigation) {
        if (showsPrimaryNavigation) {
            val page = primaryTabs.indexOf(tab).coerceAtLeast(0)
            if (pagerState.currentPage != page) {
                if (animationsEnabled) {
                    pagerState.animateScrollToPage(page)
                } else {
                    pagerState.scrollToPage(page)
                }
            }
        }
    }
    LaunchedEffect(pagerState.currentPage, settingsOpen) {
        if (!settingsOpen) {
            val destination = primaryTabs[pagerState.currentPage]
            if (tab != destination) tab = destination
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(LatticeColors.Canvas)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        AnimatedContent(
            targetState = contentKey,
            transitionSpec = {
                if (animationsEnabled) {
                    (
                        fadeIn(tween(LatticeMotion.CARD_OPEN_MS, easing = LatticeMotion.FluidEase)) +
                            slideInVertically(
                                animationSpec = tween(
                                    LatticeMotion.CARD_OPEN_MS,
                                    easing = LatticeMotion.FluidEase
                                )
                            ) { it / 16 }
                        ).togetherWith(fadeOut(tween(140)))
                } else {
                    fadeIn(tween(0)).togetherWith(fadeOut(tween(0)))
                }
            },
            label = "screen"
        ) { key ->
            when (key) {
                "primary" -> HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                    userScrollEnabled = !settingsOpen
                ) { page ->
                    when (page) {
                        0 -> Column(modifier = Modifier.fillMaxSize()) {
                            if (!bound && !demo) {
                                ServiceBanner(status = status)
                            }
                            InboxScreen(
                                nodes = nodes,
                                messages = messages,
                                search = search,
                                onSearchChange = { search = it },
                                onOpenGroup = { groupOpen = true; selectedNode = null },
                                onOpenNode = { openNode(it) },
                                onPing = { node ->
                                    val ok = if (demo) {
                                        node.connected
                                    } else {
                                        service?.pingNode(node) ?: false
                                    }
                                    notice = if (ok) {
                                        "PING SENT • ${node.nickname}"
                                    } else {
                                        "NO LIVE LINK • ${node.nickname} is DTN-cached"
                                    }
                                },
                                onRouteCheck = { node ->
                                    notice = if (node.connected) {
                                        "ROUTE • Self → ${node.nickname} • 1 hop (direct)"
                                    } else {
                                        "ROUTE • Self → ${node.nickname} • store-and-forward"
                                    }
                                },
                                onIsolate = { node ->
                                    if (!demo) service?.isolateNode(node)
                                    notice = "NODE ISOLATED • ${node.nickname}"
                                },
                                onOpenRadar = {
                                    haptics.softTap()
                                    tab = LatticeTab.NETWORK
                                    service?.refreshNodes()
                                },
                                groupMembers = groupMembers,
                                groupCarriers = groupCarriers
                            )
                        }

                        1 -> PeopleScreen(
                            nodes = nodes,
                            messages = messages,
                            onOpenNode = { openNode(it) },
                            onScanQr = onScanQr
                        )

                        2 -> RadarScreen(
                            nodes = nodes,
                            onOpenNode = { node ->
                                tab = LatticeTab.CHATS
                                openNode(node)
                            },
                            onClose = { tab = LatticeTab.CHATS },
                            onRefresh = {
                                service?.refreshNodes()
                                onRefreshRequest()
                                notice = "SCAN • checking for nearby devices"
                            },
                            health = health,
                            duty = duty,
                            convergence = convergence,
                            fragments = fragments
                        )

                        3 -> GroupsScreen(
                            messages = messages,
                            memberCount = groupMembers,
                            carriers = groupCarriers,
                            onOpenGroup = { groupOpen = true }
                        )
                    }
                }

                "logs" -> TransmissionLogScreen(
                    entries = txLogs,
                    onBack = { logsOpen = false },
                    onRefresh = { service?.refreshTransmissionLogs() }
                )

                "custody" -> CustodyQueueScreen(
                    bundles = queuedBundles,
                    onBack = { custodyOpen = false },
                    onRefresh = { service?.refreshQueue() },
                    onAcceptCustody = { bundle -> acceptCustody(bundle) }
                )

                "keys" -> IdentityScreen(
                    ourEd = if (demo) demoIdentity else service?.identityState?.value ?: ByteArray(0),
                    peers = if (demo) demoPeers else service?.peersInfoState?.value ?: emptyList(),
                    safetyOf = { ed ->
                        if (demo) {
                            ByteArray(8) { i -> (ed[i] * 31 + i * 17).toByte() }
                        } else {
                            service?.computeSafetyNumber(ed) ?: ByteArray(8)
                        }
                    },
                    onBack = { identityOpen = false },
                    onVerify = { peer ->
                        service?.verifyPeer(peer)
                        notice = "VERIFIED • ${peer.nickname}"
                    },
                    onRevoke = { peer ->
                        service?.revokePeer(peer)
                        notice = "VERIFICATION REVOKED • ${peer.nickname}"
                    },
                    onReset = { service?.resetIdentity() ?: false },
                    recoveryCode = {
                        service?.loadIdentitySeeds()?.let { (ed, x) ->
                            "lattice-key:v1:${bytesToHex(ed)}:${bytesToHex(x)}"
                        }
                    },
                    onNotice = { notice = it }
                )

                "provision" -> ProvisioningScreen(
                    state = if (demo) {
                        ProvisioningState(
                            enrollment = demoEnrollment,
                            ownEd = demoIdentity,
                            ownFactoryTag = ByteArray(8) { (it * 5 + 1).toByte() },
                            authorityNetworkId = demoIdentity.copyOfRange(0, 16),
                            invites = demoProvisionInvites,
                            provisioned = demoProvisionPeers,
                            pending = emptyList()
                        )
                    } else {
                        service?.provisioningState?.value ?: ProvisioningState()
                    },
                    safetyOf = { ed ->
                        if (demo) {
                            ByteArray(8) { i -> (ed[i] * 31 + i * 17).toByte() }
                        } else {
                            service?.computeSafetyNumber(ed) ?: ByteArray(8)
                        }
                    },
                    nameOf = { ed ->
                        if (demo) {
                            demoPeers.firstOrNull { it.peerEd.contentEquals(ed) }?.nickname
                        } else {
                            service?.peersInfoState?.value
                                ?.firstOrNull { it.peerEd.contentEquals(ed) }
                                ?.nickname
                        }
                    },
                    onBack = { provisionOpen = false },
                    onCreateNetwork = {
                        if (demo) {
                            val grantedAt = now / 1000L
                            demoEnrollment = EnrollmentInfo(
                                networkId = demoIdentity.copyOfRange(0, 16),
                                roleFlags = MeshRole.ALL,
                                ttlSecs = MeshForegroundService.ROOT_NETWORK_TTL_SECS,
                                storageBytes = MeshForegroundService.ROOT_NETWORK_STORAGE_BYTES,
                                grantedBy = demoIdentity,
                                grantId = ByteArray(16) { (it * 5 + 11).toByte() },
                                issuedAt = grantedAt,
                                expiresAt = grantedAt +
                                    MeshForegroundService.ROOT_NETWORK_TTL_SECS,
                                enrolledAt = grantedAt
                            )
                            true
                        } else {
                            service?.createNetwork() ?: false
                        }
                    },
                    onBroadcastInvite = {
                        if (demo) {
                            true
                        } else {
                            service?.broadcastProvisionInvite() ?: false
                        }
                    },
                    onIssueGrant = { invite, role, ttl, storage, validity ->
                        if (demo) {
                            true
                        } else {
                            service?.issueProvisionGrant(invite, role, ttl, storage, validity)
                                ?: false
                        }
                    },
                    onRevokeOwn = {
                        if (demo) {
                            true
                        } else {
                            service?.revokeOwnEnrollment() ?: false
                        }
                    },
                    onNotice = { notice = it }
                )

                else -> ThreadScreen(
                    title = if (key == "group") "Mesh Broadcast" else (threadNode?.nickname ?: "Node"),
                    node = if (key == "group") null else threadNode,
                    messages = threadMessages,
                    onBack = {
                        groupOpen = false
                        selectedNode = null
                    },
                    onSend = { text ->
                        val ok = if (key == "group") {
                            sendGroup(text)
                        } else {
                            threadNode?.let { sendToNode(it, text) } ?: false
                        }
                        notice = if (ok) {
                            "QUEUED • optimistic render"
                        } else {
                            "NO LIVE LINK • move within BLE range"
                        }
                    },
                    resolveSender = { ed ->
                        nodes.firstOrNull {
                            it.peerEd.isNotEmpty() && it.peerEd.contentEquals(ed)
                        }?.nickname
                    },
                    carriersFor = { id ->
                        if (demo) {
                            2
                        } else if (id.length == 32) {
                            val packet = ByteArray(16) { i ->
                                id.substring(i * 2, i * 2 + 2).toInt(16).toByte()
                            }
                            service?.bundleCarriers(packet) ?: 0
                        } else {
                            0
                        }
                    },
                    fragment = fragments.firstOrNull(),
                    onAttach = {
                        notice = "ATTACHMENTS • not enabled in this build"
                    }
                )
            }
        }

        AnimatedVisibility(
            visible = screenKey == "inbox" && !settingsOpen,
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 20.dp, bottom = 82.dp),
            enter = fadeIn(tween(180)) + slideInVertically(tween(220)) { it / 2 },
            exit = fadeOut(tween(140))
        ) {
            NewMessageFab(
                onClick = {
                    haptics.lightImpact()
                    tab = LatticeTab.PEOPLE
                }
            )
        }

        // Five primary destinations, with Settings still using the existing
        // drawer so the administrative controls stay out of the message flow.
        AnimatedVisibility(
            visible = showsPrimaryNavigation,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = fadeIn(tween(180)) + slideInVertically(tween(220)) { it / 2 },
            exit = fadeOut(tween(140))
        ) {
            LatticeBottomBar(
                selected = tab,
                onSelect = { destination ->
                    haptics.softTap()
                    when (destination) {
                        LatticeTab.SETTINGS -> {
                            tab = LatticeTab.SETTINGS
                            settingsOpen = true
                        }
                        LatticeTab.NETWORK -> {
                            tab = destination
                            service?.refreshNodes()
                            onRefreshRequest()
                        }
                        else -> tab = destination
                    }
                }
            )
        }

        SettingsDrawer(
            visible = settingsOpen,
            onDismiss = {
                settingsOpen = false
                if (tab == LatticeTab.SETTINGS) tab = LatticeTab.CHATS
            },
            onOpenIdentity = {
                settingsOpen = false
                tab = LatticeTab.CHATS
                identityOpen = true
                groupOpen = false
                provisionOpen = false
                selectedNode = null
            },
            onOpenProvisioning = {
                settingsOpen = false
                tab = LatticeTab.CHATS
                provisionOpen = true
                identityOpen = false
                groupOpen = false
                selectedNode = null
                service?.refreshProvisioning()
            },
            onScanQr = {
                settingsOpen = false
                tab = LatticeTab.CHATS
                onScanQr()
            },
            onRefresh = {
                settingsOpen = false
                tab = LatticeTab.CHATS
                service?.refreshNodes()
                onRefreshRequest()
                notice = "NODE FEED REFRESHED"
            },
            onRunGc = {
                settingsOpen = false
                tab = LatticeTab.CHATS
                service?.runGc()
                notice = "Expired bundles cleared"
            },
            strategy = health.strategy,
            powerLabel = duty?.label ?: "—",
            emergency = duty?.mode == 2,
            onCycleStrategy = { cycleStrategy() },
            onToggleEmergency = { toggleEmergency() },
            onOpenLogs = {
                settingsOpen = false
                tab = LatticeTab.CHATS
                openTransmissionLog()
            },
            onOpenCustody = {
                settingsOpen = false
                tab = LatticeTab.CHATS
                openCustodyQueue()
            },
            convergence = convergence,
            onToggleConvergence = { layer -> toggleConvergence(layer) }
        )

        // Transient action feedback, in place of a toast.
        val currentNotice = notice
        if (currentNotice != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .imePadding()
                    .padding(bottom = if (showsPrimaryNavigation) 94.dp else 26.dp)
                    .latticeSurface(shape = LatticeShapes.Chip, color = LatticeColors.SurfaceHigh)
                    .padding(horizontal = 14.dp, vertical = 9.dp)
            ) {
                Text(
                    text = currentNotice,
                    style = LatticeType.MonoLabel.copy(letterSpacing = 0.6.sp),
                    color = LatticeColors.Cyan,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}


@Composable
private fun NewMessageFab(onClick: () -> Unit) {
    Box(
        modifier = Modifier
            // The only shadow in the interface: the FAB glow.
            .shadow(
                elevation = 20.dp,
                shape = CircleShape,
                ambientColor = LatticeColors.Cyan.copy(alpha = 0.50f),
                spotColor = LatticeColors.Cyan.copy(alpha = 0.30f)
            )
            .size(56.dp)
            .clip(CircleShape)
            .background(LatticeColors.Cyan)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = Icons.Default.Edit,
            contentDescription = "New message",
            tint = Color.Black,
            modifier = Modifier.size(22.dp)
        )
    }
}

@Composable
private fun ServiceBanner(status: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(LatticeColors.Amber.copy(alpha = 0.08f))
            .padding(horizontal = 16.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        StatusDot(color = LatticeColors.Amber, pulse = true)
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = "LINK SERVICE • $status",
            style = LatticeType.MonoLabel.copy(letterSpacing = 0.6.sp),
            color = LatticeColors.Amber
        )
    }
}
