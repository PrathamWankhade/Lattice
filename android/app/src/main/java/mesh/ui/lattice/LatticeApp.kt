package mesh.ui.lattice

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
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
import mesh.ui.hexToBytes

/**
 * One entry on the real navigation stack. The primary tab shell stays at the
 * root; every pushed screen (Settings, About, Identity, threads, ...) can be
 * popped one at a time so Back always returns to the exact previous page.
 */
private sealed interface LatticeDestination {
    data object Settings : LatticeDestination
    data object About : LatticeDestination
    data object Identity : LatticeDestination
    data object Provisioning : LatticeDestination
    data object Logs : LatticeDestination
    data object Custody : LatticeDestination
    data object Profile : LatticeDestination
    data class NodeThread(val node: LiveNode) : LatticeDestination
    data class GroupThread(val groupId: String) : LatticeDestination
    data class ContactInfo(val node: LiveNode) : LatticeDestination
    data class GroupInfo(val groupId: String) : LatticeDestination
}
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
    demo: Boolean = false,
    demoEmpty: Boolean = false,
    themeMode: LatticeThemeMode = LatticeThemeMode.SYSTEM,
    onThemeModeChange: (LatticeThemeMode) -> Unit = {},
    updateManifestUrl: String = "",
    openPeerHex: String? = null,
    onOpenPeerHandled: () -> Unit = {},
    openGroupId: String? = null,
    onOpenGroupHandled: () -> Unit = {}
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
        if (demoEmpty) emptyList() else demoNodes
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

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = rememberLatticeHaptics()
    val profileStore = remember { LatticeProfileStore(context) }
    var profile by remember { mutableStateOf(profileStore.load()) }
    val identityKey = if (demo) demoIdentity else service?.identityState?.value ?: ByteArray(0)
    val userId = remember(identityKey) { LatticeUserId.of(identityKey) }
    val selfKey = bytesToHex(identityKey)
    val updater = remember(updateManifestUrl) { LatticeUpdater(context, updateManifestUrl) }
    DisposableEffect(updater) {
        onDispose { updater.dispose() }
    }
    // Quiet automatic check shortly after launch; newer builds download and
    // hand off to the system installer inside the app. Disabling automatic
    // updates skips this launch check; manual Check stays available.
    LaunchedEffect(updater) {
        if (!demo && updater.channelConfigured && updater.autoUpdate) {
            delay(1_200)
            if (updater.autoUpdate) updater.check(silent = true)
        }
    }

    // Stores are available before onboarding completes so the v2.4.0
    // migration screen can restore identity and a data backup from first run.
    val groupStore = remember { LatticeGroupStore(context) }
    val chatMetaStore = remember { LatticeChatMetaStore(context) }
    val reactionStore = remember { LatticeReactionStore(context) }
    val peerProfileStore = remember { LatticePeerProfileStore(context) }
    val identityRestoreTracker = remember(context) {
        IdentityRestoreTracker(PrefsIdentityRestoreStorage(context))
    }
    // Load recovery state, handling absent/valid/corrupt journals explicitly.
    var identityRecoveryOutcome by remember {
        mutableStateOf(if (demo) null else loadIdentityRestore(context))
    }
    var restoreRecoveryOutcome by remember {
        mutableStateOf(if (demo) null else loadRestoreProgress(context))
    }
    // Derived states for backward compatibility with existing UI
    var identityRecovery by remember {
        mutableStateOf(if (demo) null else {
            val o = identityRecoveryOutcome
            when (o) {
                is JournalLoadOutcome.Valid -> o.value
                else -> null
            }
        })
    }
    var restoreRecovery by remember {
        mutableStateOf(if (demo) null else {
            val o = restoreRecoveryOutcome
            when (o) {
                is JournalLoadOutcome.Valid -> o.value
                else -> null
            }
        })
    }
    // Resume the clean-break migration after process death: if identity restore
    // already completed, reopen on the backup-restore step instead of ordinary
    // onboarding.
    var showMigration by rememberSaveable {
        mutableStateOf(migrationIdentityRestored(context))
    }

    // Remove orphan restore temp files left by a process killed mid-restore.
    LaunchedEffect(Unit) {
        if (!demo) {
            withContext(Dispatchers.IO) {
                runCatching { LatticeBackup.cleanupRestoreTemps(context) }
            }
        }
    }

    fun bumpPeerAvatars() {
        service?.let { svc -> svc.peerAvatarState.value = svc.peerAvatarState.value + 1 }
    }

    fun finishIdentityRestoreBookkeeping(): Boolean {
        val onboarded = profileStore.load().onboarded
        val completed = completeIdentityRestoreTracking(
            tracker = identityRestoreTracker,
            profileOnboarded = onboarded,
            markMigrationIdentityRestored = { markMigrationIdentityRestored(context) }
        )
        identityRecoveryOutcome = loadIdentityRestore(context)
        val identityOutcome = identityRecoveryOutcome
        identityRecovery = when (identityOutcome) {
            is JournalLoadOutcome.Valid -> identityOutcome.value
            else -> null
        }
        profile = profileStore.load()
        if (!onboarded && migrationIdentityRestored(context)) {
            showMigration = true
        }
        return completed
    }

    fun finishOnboarding(saved: LatticeProfile) {
        profile = saved
        clearMigrationIdentityRestored(context)
        restoreRecoveryOutcome = loadRestoreProgress(context)
        val restoreOutcome = restoreRecoveryOutcome
        restoreRecovery = when (restoreOutcome) {
            is JournalLoadOutcome.Valid -> restoreOutcome.value
            else -> null
        }
        if (!demo) {
            service?.broadcastProfile(
                saved.displayName,
                saved.about,
                LatticeAvatarTransport.encode(saved.photoPath),
                saved.profileRevision
            )
        }
        haptics.softTap()
    }

    LaunchedEffect(profile.onboarded) {
        if (profile.onboarded) clearMigrationIdentityRestored(context)
    }

    // Handle corrupt identity journal: show blocking recovery screen.
    val identityOutcome = identityRecoveryOutcome
    when (identityOutcome) {
        is JournalLoadOutcome.Corrupt -> {
            CorruptJournalRecoveryScreen(
                journalType = "identity",
                reason = identityOutcome.reason,
                onRetry = {
                    identityRecoveryOutcome = loadIdentityRestore(context)
                    identityRecovery = when (val r = identityRecoveryOutcome) {
                        is JournalLoadOutcome.Valid -> r.value
                        else -> null
                    }
                }
            )
            return
        }
        is JournalLoadOutcome.Valid -> {
            // Valid interrupted identity restore - show existing recovery screen
            IdentityRecoveryScreen(
                progress = identityOutcome.value,
                currentIdentityHex = selfKey.takeIf {
                    identityKey.size == 32 && identityKey.any { byte -> byte != 0.toByte() }
                },
                onRestoreIdentity = { edSeed, xSeed ->
                    val ok = service?.restoreIdentity(
                        edSeed,
                        xSeed,
                        confirmedReplace = true
                    ) ?: false
                    if (service != null) {
                        profile = profileStore.load()
                        bumpPeerAvatars()
                    }
                    if (ok) {
                        finishIdentityRestoreBookkeeping()
                    } else {
                        identityRecoveryOutcome = loadIdentityRestore(context)
                        identityRecovery = when (val r = identityRecoveryOutcome) {
                            is JournalLoadOutcome.Valid -> r.value
                            else -> null
                        }
                    }
                    ok
                },
                onContinueRestored = {
                    val ok = service?.finishInterruptedIdentityRestore() ?: false
                    if (ok) {
                        finishIdentityRestoreBookkeeping()
                        bumpPeerAvatars()
                    } else {
                        identityRecoveryOutcome = loadIdentityRestore(context)
                        identityRecovery = when (val r = identityRecoveryOutcome) {
                            is JournalLoadOutcome.Valid -> r.value
                            else -> null
                        }
                    }
                    ok
                }
            )
            return
        }
        is JournalLoadOutcome.Absent -> {
            // No interrupted identity restore, proceed normally
        }
        else -> {
            // Exhaustiveness - should never reach here
        }
    }

    // Handle corrupt metadata restore journal: show blocking recovery screen.
    val restoreOutcome = restoreRecoveryOutcome
    when (restoreOutcome) {
        is JournalLoadOutcome.Corrupt -> {
            CorruptJournalRecoveryScreen(
                journalType = "metadata",
                reason = restoreOutcome.reason,
                onRetry = {
                    restoreRecoveryOutcome = loadRestoreProgress(context)
                    restoreRecovery = when (val r = restoreRecoveryOutcome) {
                        is JournalLoadOutcome.Valid -> r.value
                        else -> null
                    }
                }
            )
            return
        }
        is JournalLoadOutcome.Valid -> {
            // Valid interrupted metadata restore - will be handled later in the UI
        }
        is JournalLoadOutcome.Absent -> {
            // No interrupted metadata restore
        }
        else -> {
            // Exhaustiveness - should never reach here
        }
    }

    // First launch after install/update: explain Lattice and create the local
    // identity before the conversation shell is shown. Existing v2.4.0 users
    // can instead follow the explicit clean-break migration guide.
    if (!profile.onboarded) {
        if (showMigration) {
            MigrationScreen(
                profileStore = profileStore,
                currentIdentityHex = selfKey.takeIf {
                    identityKey.size == 32 && identityKey.any { byte -> byte != 0.toByte() }
                },
                onBack = { showMigration = false },
                onRestoreIdentity = { edSeed, xSeed ->
                    val ok = service?.restoreIdentity(
                        edSeed,
                        xSeed,
                        confirmedReplace = true
                    ) ?: false
                    // Refresh even on failure: teardown may have wiped local
                    // state before the rebuilt node failed to start.
                    if (service != null) {
                        profile = profileStore.load()
                        bumpPeerAvatars()
                    }
                    ok
                },
                inspectBackup = { uri -> LatticeBackup.inspect(context, uri) },
                restoreBackup = { uri, passphrase ->
                    LatticeBackup.restore(
                        context = context,
                        uri = uri,
                        passphrase = passphrase,
                        service = service,
                        profileStore = profileStore,
                        groupStore = groupStore,
                        metaStore = chatMetaStore,
                        reactionStore = reactionStore,
                        peerProfileStore = peerProfileStore
                    )
                },
                onComplete = { saved ->
                    finishOnboarding(saved)
                    showMigration = false
                }
            )
            return
        }
        OnboardingScreen(
            store = profileStore,
            userId = userId,
            onOpenMigration = { showMigration = true },
            onComplete = { saved -> finishOnboarding(saved) }
        )
        return
    }

    var groups by remember { mutableStateOf(groupStore.loadGroups()) }
    var groupMessages by remember { mutableStateOf(groupStore.loadMessages()) }
    var threadMeta by remember { mutableStateOf(chatMetaStore.snapshot()) }
    // The service writes peer avatars; watch its counter so contact info and
    // chat headers refresh when a photo arrives (even from the background).
    val peerAvatarTick = service?.peerAvatarState?.value
    var notice by remember { mutableStateOf<String?>(null) }
    var showBackupDialog by remember { mutableStateOf(false) }
    var pendingBackupPassphrase by remember { mutableStateOf<String?>(null) }
    var restorePlan by remember { mutableStateOf<LatticeRestorePlan?>(null) }
    var restoreBusy by remember { mutableStateOf(false) }
    var restoreError by remember { mutableStateOf<String?>(null) }

    // The service recreates member-side groups from incoming group-chat
    // envelopes; reload whenever it reports a change so they appear live.
    val groupInboxTick = service?.groupInboxState?.value
    LaunchedEffect(groupInboxTick, demo) {
        if (!demo && service != null) {
            groups = groupStore.loadGroups()
            groupMessages = groupStore.loadMessages()
        }
    }

    fun refreshThreadMeta() {
        threadMeta = chatMetaStore.snapshot()
    }

    val backupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(LatticeBackup.MIME_TYPE)
    ) { uri ->
        val passphrase = pendingBackupPassphrase
        pendingBackupPassphrase = null
        if (uri == null) {
            if (passphrase != null) notice = "BACKUP CANCELLED"
            return@rememberLauncherForActivityResult
        }
        if (passphrase == null) {
            notice = "BACKUP FAILED • PASSPHRASE CLEARED, TRY AGAIN"
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            notice = "BACKING UP…"
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    LatticeBackup.export(
                        context = context,
                        uri = uri,
                        passphrase = passphrase,
                        service = service,
                        profile = profile,
                        groupStore = groupStore,
                        metaStore = chatMetaStore,
                        reactionStore = reactionStore,
                        peerProfileStore = peerProfileStore
                    ).getOrThrow()
                }
            }
            notice = result.fold(
                onSuccess = {
                    "BACKUP SAVED • ${it.messageCount} MESSAGES • ${it.groupCount} GROUPS"
                },
                onFailure = {
                    "BACKUP FAILED • ${it.message?.takeIf(String::isNotBlank) ?: "unknown error"}"
                }
            )
        }
    }
    val restoreLauncher = rememberLauncherForActivityResult(
        // GetContent accepts every MIME type on OEM document providers that
        // report backup files as octet-stream or 0 bytes.
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            notice = "CHECKING BACKUP…"
            val result = withContext(Dispatchers.IO) {
                LatticeBackup.inspect(context, uri)
            }
            result.fold(
                onSuccess = { kind ->
                    if (kind == LatticeBackupFileKind.UNKNOWN) {
                        notice = "NOT A LATTICE BACKUP"
                    } else {
                        notice = null
                        restoreError = null
                        restoreBusy = false
                        restorePlan = LatticeRestorePlan(uri, kind)
                    }
                },
                onFailure = { error ->
                    restoreRecoveryOutcome = loadRestoreProgress(context)
                    val restoreOutcome = restoreRecoveryOutcome
                    restoreRecovery = when (restoreOutcome) {
                        is JournalLoadOutcome.Valid -> restoreOutcome.value
                        else -> null
                    }
                    notice = "RESTORE FAILED • ${error.message.orEmpty()}"
                }
            )
        }
    }
    // Control envelopes stay in the raw stream for state derivation but never
    // appear as rows in lists or previews.
    val visibleMessages = remember(messages) {
        messages.filter { LatticePayload.isRenderable(it.body) }
    }
    val peerProfiles = remember(messages) {
        latestPeerProfiles(messages) { hex -> peerProfileStore.acceptedProfile(hex) }
    }

    fun presentedFor(
        threadKey: String,
        source: List<UiMessage>
    ): LatticePresentedMessages {
        val meta = threadMeta[threadKey] ?: LatticeThreadMeta()
        return presentThreadMessages(
            messages = source,
            clearedAtMs = meta.clearedAtMs,
            locallyDeletedIds = chatMetaStore.localDeletedIds(threadKey)
        )
    }

    var search by remember { mutableStateOf("") }
    var tab by remember { mutableStateOf(LatticeTab.CHATS) }
    var newMessageOpen by remember { mutableStateOf(false) }
    var createGroupOpen by remember { mutableStateOf(false) }
    var demoNextId by remember { mutableStateOf(100) }
    var backStack by remember { mutableStateOf<List<LatticeDestination>>(emptyList()) }
    var activeNode by remember { mutableStateOf<LiveNode?>(null) }
    var activeGroupId by remember { mutableStateOf(LatticeGroupStore.DEFAULT_GROUP_ID) }
    val settingsScrollState = rememberScrollState()

    fun push(destination: LatticeDestination) {
        backStack = backStack + destination
    }

    fun pop() {
        if (backStack.isNotEmpty()) backStack = backStack.dropLast(1)
    }

    fun openNode(node: LiveNode) {
        activeNode = node
        push(LatticeDestination.NodeThread(node))
    }

    fun openGroup(groupId: String) {
        activeGroupId = groupId
        push(LatticeDestination.GroupThread(groupId))
    }

    // System back unwinds one level of the real navigation stack at a time:
    // overlays first, then the top pushed screen (Settings, About, Identity,
    // thread, ...), then search, then non-Chats tabs back to Chats. Only at
    // the Chats root does back fall through to the activity.
    BackHandler(
        enabled = createGroupOpen || newMessageOpen || backStack.isNotEmpty() ||
            search.isNotBlank() || tab != LatticeTab.CHATS
    ) {
        when {
            createGroupOpen -> createGroupOpen = false
            newMessageOpen -> newMessageOpen = false
            backStack.isNotEmpty() -> pop()
            tab != LatticeTab.CHATS -> tab = LatticeTab.CHATS
            search.isNotBlank() -> search = ""
        }
    }

    // Keep the active conversation node fresh (new RSSI / link state).
    LaunchedEffect(nodes, refreshKey) {
        val current = activeNode ?: return@LaunchedEffect
        val fresh = nodes.firstOrNull {
            it.peerEd.isNotEmpty() && current.peerEd.isNotEmpty() &&
                it.peerEd.contentEquals(current.peerEd)
        } ?: return@LaunchedEffect
        if (fresh != current) {
            activeNode = fresh
            val top = backStack.lastOrNull()
            if (top is LatticeDestination.NodeThread) {
                backStack = backStack.dropLast(1) + LatticeDestination.NodeThread(fresh)
            }
        }
    }

    LaunchedEffect(notice) {
        if (notice != null) {
            delay(2_200)
            notice = null
        }
    }

    // QR / notification deep links wait until the scanned peer's signed beacon
    // has produced a usable node, then open its direct thread exactly once.
    LaunchedEffect(openPeerHex, nodes) {
        val hex = openPeerHex ?: return@LaunchedEffect
        val expected = hex.trim().lowercase()
        val target = nodes.firstOrNull {
            it.peerEd.size == 32 &&
                bytesToHex(it.peerEd).equals(expected, ignoreCase = true)
        } ?: return@LaunchedEffect
        if (!demo) {
            val key = LatticeChatMetaStore.nodeKey(bytesToHex(target.peerEd))
            if (threadMeta[key]?.deletedAtMs != 0L) {
                chatMetaStore.restoreThread(key)
                refreshThreadMeta()
            }
        }
        tab = LatticeTab.CHATS
        openNode(target)
        onOpenPeerHandled()
    }

    // A group notification deep link waits until the service has recreated the
    // member-side group, then opens that group's thread exactly once.
    LaunchedEffect(openGroupId, groups) {
        val groupId = openGroupId ?: return@LaunchedEffect
        val group = groups.firstOrNull { it.id == groupId } ?: return@LaunchedEffect
        if (!demo) {
            val key = LatticeChatMetaStore.groupKey(group.id)
            if (threadMeta[key]?.deletedAtMs != 0L) {
                chatMetaStore.restoreThread(key)
                refreshThreadMeta()
            }
        }
        tab = LatticeTab.CHATS
        openGroup(group.id)
        onOpenGroupHandled()
    }

    fun keyOf(node: LiveNode): String = bytesToHex(node.peerEd)

    val groupUiMessages: Map<String, List<UiMessage>> = remember(
        groupMessages, groups, messages, nodes, demo
    ) {
        val byId = groups.associateBy { it.id }
        groupMessages.groupBy { it.groupId }.mapValues { (groupId, stored) ->
            val group = byId[groupId]
            stored.sortedBy { it.timestampMs }.map { saved ->
                val confirmed = when {
                    !saved.isOutgoing -> true
                    demo -> saved.confirmed
                    group == null -> false
                    else -> {
                        val targets = if (group.memberKeys.isEmpty()) {
                            nodes.filter {
                                it.connected && it.peerEd.size == 32 && it.peerX.size == 32
                            }
                        } else {
                            nodes.filter {
                                keyOf(it) in group.memberKeys &&
                                    it.peerEd.size == 32 && it.peerX.size == 32
                            }
                        }
                        targets.isNotEmpty() && targets.all { target ->
                            messages.any { message ->
                                message.isOutgoing &&
                                    message.senderEd.contentEquals(target.peerEd) &&
                                    LatticePayload.innerBody(message.body) == saved.body &&
                                    message.timestampMs >= saved.timestampMs - 1_500L &&
                                    message.confirmed
                            }
                        }
                    }
                }
                UiMessage(
                    id = saved.id,
                    senderEd = if (!saved.isOutgoing && !saved.senderKey.isNullOrBlank()) {
                        hexToBytes(saved.senderKey)
                    } else {
                        demoIdentity
                    },
                    body = saved.body,
                    isOutgoing = saved.isOutgoing,
                    confirmed = confirmed,
                    timestampMs = saved.timestampMs
                )
            }
        }
    }

    val groupSummaries: List<GroupChatSummary> = remember(
        groups, groupUiMessages, nodes, messages, demo, threadMeta, selfKey
    ) {
        groups.map { group ->
            val meta = threadMeta[LatticeChatMetaStore.groupKey(group.id)] ?: LatticeThreadMeta()
            val conversation = groupUiMessages[group.id]
                .orEmpty()
                .filter { it.timestampMs > meta.clearedAtMs }
            val expected = latticeGroupMemberCount(group, selfKey, nodes.size)
            val memberCount = expected.coerceAtLeast(1)
            val targets = if (group.memberKeys.isEmpty()) {
                nodes.filter { it.connected }
            } else {
                nodes.filter { keyOf(it) in group.memberKeys }
            }
            val latest = conversation.lastOrNull { LatticePayload.isRenderable(it.body) }
            val latestActivity = conversation.lastOrNull {
                LatticePayload.activityPreview(it.body) != null
            }
            val held = when {
                latest == null -> 0
                !latest.isOutgoing -> memberCount
                demo -> if (latest.confirmed) {
                    memberCount
                } else {
                    (1 + targets.size).coerceAtMost(memberCount)
                }
                else -> {
                    val candidates = if (group.memberKeys.isEmpty()) {
                        nodes.filter {
                            it.connected && it.peerEd.size == 32 && it.peerX.size == 32
                        }
                    } else {
                        nodes.filter {
                            keyOf(it) in group.memberKeys &&
                                it.peerEd.size == 32 && it.peerX.size == 32
                        }
                    }
                    val delivered = candidates.count { target ->
                        messages.any { message ->
                            message.isOutgoing &&
                                message.senderEd.contentEquals(target.peerEd) &&
                                LatticePayload.innerBody(message.body) == latest.body &&
                                message.timestampMs >= latest.timestampMs - 1_500L &&
                                message.confirmed
                        }
                    }
                    (1 + delivered).coerceAtMost(memberCount)
                }
            }
            GroupChatSummary(
                id = group.id,
                name = group.name,
                memberCount = memberCount,
                carriers = held,
                latest = latest,
                latestActivity = latestActivity,
                memberNames = nodes
                    .filter { keyOf(it) in group.memberKeys }
                    .map { it.nickname }
            )
        }
    }

    val topDestination = backStack.lastOrNull()

    val screenKey = when (topDestination) {
        null -> when (tab) {
            LatticeTab.CHATS -> "inbox"
            LatticeTab.PEOPLE -> "people"
            LatticeTab.NETWORK -> "network"
            LatticeTab.GROUPS -> "groups"
        }
        is LatticeDestination.Settings -> "settings"
        is LatticeDestination.About -> "about"
        is LatticeDestination.Identity -> "keys"
        is LatticeDestination.Provisioning -> "provision"
        is LatticeDestination.Logs -> "logs"
        is LatticeDestination.Custody -> "custody"
        is LatticeDestination.Profile -> "profile"
        is LatticeDestination.NodeThread -> "node"
        is LatticeDestination.GroupThread -> "group"
        is LatticeDestination.ContactInfo -> "contact"
        is LatticeDestination.GroupInfo -> "groupinfo"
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

    /**
     * Tell every selected member about a freshly created group so it appears
     * on their devices right away instead of waiting for the first message.
     * Best-effort: queued in the DTN store when a member is out of range.
     */
    fun announceGroup(group: LatticeGroup) {
        if (demo) return
        val myKey = bytesToHex(identityKey)
        val senderName = profile.displayName.trim().ifEmpty { "Lattice user" }
        val memberKeys = (group.memberKeys + myKey)
            .filter { it.isNotBlank() }
            .distinct()
        if (memberKeys.size <= 1) return
        val envelope = LatticePayload.encode(
            LatticePayload.Content.GroupCreate(
                groupId = group.id,
                groupName = group.name,
                members = memberKeys,
                senderName = senderName
            )
        ).toByteArray(Charsets.UTF_8)
        for (target in nodes.filter { keyOf(it) in group.memberKeys }) {
            if (target.peerEd.size == 32 && target.peerX.size == 32) {
                service?.sendDirectMessage(target.peerEd, target.peerX, envelope)
            }
        }
    }

    fun sendGroupMessage(group: LatticeGroup, text: String): Boolean {
        val nowMs = System.currentTimeMillis()
        val myKey = bytesToHex(identityKey)
        val senderName = profile.displayName.trim().ifEmpty { "Lattice user" }
        // The wire has no group envelope, so carry the group identity and full
        // member list (including the creator) inside each direct copy. Members
        // use it to recreate the group and route the message into the group
        // thread instead of the personal chat.
        val memberKeys = (group.memberKeys + myKey)
            .filter { it.isNotBlank() }
            .distinct()
        val envelope = LatticePayload.encode(
            LatticePayload.Content.GroupChat(
                groupId = group.id,
                groupName = group.name,
                members = memberKeys,
                senderName = senderName,
                body = text
            )
        )
        val selectedTargets = if (group.memberKeys.isEmpty()) {
            nodes.filter { it.connected }.ifEmpty { nodes.take(1) }
        } else {
            nodes.filter { keyOf(it) in group.memberKeys }
        }
        val ok: Boolean
        val willConfirm: Boolean
        if (demo) {
            val target = selectedTargets.firstOrNull()
            ok = if (group.memberKeys.isEmpty()) {
                target != null
            } else {
                selectedTargets.isNotEmpty()
            }
            willConfirm = selectedTargets.any { it.connected }
        } else {
            val sendable = selectedTargets.filter { it.peerEd.size == 32 && it.peerX.size == 32 }
            if (sendable.isEmpty()) return false
            var any = false
            for (target in sendable) {
                any = sendToNode(target, envelope) || any
            }
            ok = any
            willConfirm = false
        }
        if (!ok) return false

        val localId = "group-msg-${UUID.randomUUID()}"
        val message = LatticeGroupMessage(
            id = localId,
            groupId = group.id,
            body = text,
            isOutgoing = true,
            confirmed = false,
            timestampMs = nowMs,
            senderKey = myKey,
            senderName = senderName
        )
        groupMessages = groupMessages + message
        groupStore.saveMessages(groupMessages)
        if (demo && willConfirm) {
            scope.launch {
                delay(900)
                groupMessages = groupMessages.map { held ->
                    if (held.id == localId) held.copy(confirmed = true) else held
                }
                groupStore.saveMessages(groupMessages)
            }
        }
        return true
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

    val animationsEnabled = rememberLatticeAnimationsEnabled()
    val showsPrimaryNavigation = screenKey in setOf("inbox", "people", "network", "groups")
    val contentKey = if (showsPrimaryNavigation) "primary" else screenKey

    val currentScreenKey by rememberUpdatedState(screenKey)
    val currentActiveNode by rememberUpdatedState(activeNode)
    val currentActiveGroupId by rememberUpdatedState(activeGroupId)
    val lifecycleOwner = LocalLifecycleOwner.current
    var appResumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            appResumed = when (event) {
                Lifecycle.Event.ON_RESUME -> true
                Lifecycle.Event.ON_PAUSE -> false
                else -> appResumed
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val currentAppResumed by rememberUpdatedState(appResumed)
    DisposableEffect(service, demo) {
        val svc = service
        val previousListener = svc?.incomingMessageListener
        val previousFilter = svc?.incomingNotificationFilter
        if (svc != null) {
            svc.incomingMessageListener = { message ->
                val content = LatticePayload.decode(message.body)
                val viewingSource = when (content) {
                    is LatticePayload.Content.GroupChat ->
                        currentScreenKey == "group" &&
                            currentActiveGroupId == content.groupId
                    else ->
                        currentScreenKey == "node" &&
                            currentActiveNode?.peerEd?.contentEquals(message.senderEd) == true
                }
                if (currentAppResumed && viewingSource) {
                    if (!demo) svc.dismissMessageNotification(message.id)
                }
            }
            svc.incomingNotificationFilter = { message ->
                val content = LatticePayload.decode(message.body)
                val alwaysQuiet = content is LatticePayload.Content.Profile ||
                    content is LatticePayload.Content.Reaction ||
                    content is LatticePayload.Content.Edit ||
                    content is LatticePayload.Content.Delete ||
                    content is LatticePayload.Content.LiveUpdate
                val inOpenThread = when (content) {
                    is LatticePayload.Content.GroupChat ->
                        currentScreenKey == "group" &&
                            currentActiveGroupId == content.groupId
                    else ->
                        currentScreenKey == "node" &&
                            currentActiveNode?.peerEd?.contentEquals(message.senderEd) == true
                }
                !alwaysQuiet && currentAppResumed && inOpenThread
            }
        }
        onDispose {
            if (svc != null) {
                if (svc.incomingMessageListener === previousListener) {
                    svc.incomingMessageListener = null
                }
                if (svc.incomingNotificationFilter === previousFilter) {
                    svc.incomingNotificationFilter = null
                }
            }
        }
    }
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
            if (pagerState.settledPage != page) {
                if (animationsEnabled) {
                    pagerState.animateScrollToPage(page)
                } else {
                    pagerState.scrollToPage(page)
                }
            }
        }
    }
    // Sync the bar from the page the pager has *settled* on, never the page
    // merely passing under the viewport mid-scroll (a Chats -> Groups jump
    // crosses People and Network first). Using currentPage here cancels the
    // in-flight scroll and leaves the pager stranded between destinations.
    LaunchedEffect(pagerState.settledPage, showsPrimaryNavigation) {
        if (showsPrimaryNavigation) {
            val destination = primaryTabs[pagerState.settledPage]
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
                if (!animationsEnabled) {
                    fadeIn(tween(0)).togetherWith(fadeOut(tween(0)))
                } else {
                    val pushedScreens = setOf(
                        "settings", "about", "logs", "custody", "keys", "provision",
                        "profile", "contact", "groupinfo"
                    )
                    val threadScreens = setOf("node", "group")
                    val enter = when (targetState) {
                        "primary" ->
                            fadeIn(tween(LatticeMotion.SCREEN_MS, easing = LatticeMotion.FluidEase)) +
                                slideInVertically(
                                    animationSpec = tween(
                                        LatticeMotion.SCREEN_MS,
                                        easing = LatticeMotion.FluidEase
                                    )
                                ) { it / 24 }
                        in pushedScreens ->
                            fadeIn(tween(280, easing = LatticeMotion.FluidEase)) +
                                slideInHorizontally(
                                    animationSpec = tween(
                                        LatticeMotion.SCREEN_MS,
                                        easing = LatticeMotion.FluidEase
                                    )
                                ) { it / 8 }
                        in threadScreens ->
                            fadeIn(tween(240, easing = LatticeMotion.FluidEase)) +
                                slideInHorizontally(
                                    animationSpec = tween(
                                        LatticeMotion.SCREEN_MS,
                                        easing = LatticeMotion.FluidEase
                                    )
                                ) { it / 3 }
                        else -> fadeIn(
                            tween(LatticeMotion.SCREEN_MS, easing = LatticeMotion.FluidEase)
                        )
                    }
                    val exit = if (initialState in pushedScreens || initialState in threadScreens) {
                        fadeOut(tween(170)) +
                            slideOutHorizontally(
                                animationSpec = tween(260, easing = LatticeMotion.FluidExitEase)
                            ) { -it / 12 }
                    } else {
                        fadeOut(tween(190))
                    }
                    (enter togetherWith exit).using(SizeTransform(clip = false))
                }
            },
            label = "screen"
        ) { key ->
            when (key) {
                "primary" -> HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                    userScrollEnabled = !newMessageOpen && !createGroupOpen
                ) { page ->
                    when (page) {
                        0 -> Column(modifier = Modifier.fillMaxSize()) {
                            if (!bound && !demo) {
                                ServiceBanner(status = status)
                            }
                            InboxScreen(
                                nodes = nodes,
                                messages = messages,
                                groups = groupSummaries,
                                search = search,
                                onSearchChange = { search = it },
                                onOpenGroup = { groupId -> openGroup(groupId) },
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
                                onOpenSettings = {
                                    haptics.softTap()
                                    push(LatticeDestination.Settings)
                                },
                                onRefresh = {
                                    if (!demo) service?.refreshNodes()
                                    onRefreshRequest()
                                },
                                threadMeta = threadMeta,
                                onOpenNodeInfo = { node -> push(LatticeDestination.ContactInfo(node)) },
                                onOpenGroupInfo = { groupId -> push(LatticeDestination.GroupInfo(groupId)) },
                                onToggleNodePin = { node ->
                                    val key = LatticeChatMetaStore.nodeKey(bytesToHex(node.peerEd))
                                    val next = !(threadMeta[key]?.pinned == true)
                                    chatMetaStore.setPinned(key, next)
                                    refreshThreadMeta()
                                    notice = if (next) "PINNED • ${node.nickname}" else "UNPINNED • ${node.nickname}"
                                },
                                onToggleGroupPin = { groupId ->
                                    val key = LatticeChatMetaStore.groupKey(groupId)
                                    val next = !(threadMeta[key]?.pinned == true)
                                    chatMetaStore.setPinned(key, next)
                                    refreshThreadMeta()
                                    notice = if (next) "GROUP PINNED" else "GROUP UNPINNED"
                                },
                                onClearNode = { node ->
                                    chatMetaStore.clearThread(
                                        LatticeChatMetaStore.nodeKey(bytesToHex(node.peerEd))
                                    )
                                    refreshThreadMeta()
                                    notice = "CHAT HISTORY CLEARED • ${node.nickname}"
                                },
                                onClearGroup = { groupId ->
                                    chatMetaStore.clearThread(LatticeChatMetaStore.groupKey(groupId))
                                    refreshThreadMeta()
                                    notice = "GROUP HISTORY CLEARED"
                                },
                                onDeleteNode = { node ->
                                    chatMetaStore.deleteThread(
                                        LatticeChatMetaStore.nodeKey(bytesToHex(node.peerEd))
                                    )
                                    refreshThreadMeta()
                                    notice = "CHAT DELETED • ${node.nickname}"
                                },
                                onDeleteGroup = { groupId ->
                                    chatMetaStore.deleteThread(LatticeChatMetaStore.groupKey(groupId))
                                    refreshThreadMeta()
                                    notice = "GROUP CHAT DELETED"
                                }
                            )
                        }

                        1 -> PeopleScreen(
                            nodes = nodes,
                            messages = visibleMessages,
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
                            fragments = fragments,
                            active = showsPrimaryNavigation && tab == LatticeTab.NETWORK
                        )

                        3 -> GroupsScreen(
                            groups = groupSummaries,
                            nodes = nodes,
                            onOpenGroup = { groupId -> openGroup(groupId) },
                            onNewGroup = {
                                haptics.softTap()
                                createGroupOpen = true
                            },
                            threadMeta = threadMeta,
                            onOpenGroupInfo = { groupId -> push(LatticeDestination.GroupInfo(groupId)) },
                            onToggleGroupPin = { groupId ->
                                val key = LatticeChatMetaStore.groupKey(groupId)
                                val next = !(threadMeta[key]?.pinned == true)
                                chatMetaStore.setPinned(key, next)
                                refreshThreadMeta()
                                notice = if (next) "GROUP PINNED" else "GROUP UNPINNED"
                            },
                            onClearGroup = { groupId ->
                                chatMetaStore.clearThread(LatticeChatMetaStore.groupKey(groupId))
                                refreshThreadMeta()
                                notice = "GROUP HISTORY CLEARED"
                            },
                            onDeleteGroup = { groupId ->
                                chatMetaStore.deleteThread(LatticeChatMetaStore.groupKey(groupId))
                                refreshThreadMeta()
                                notice = "GROUP CHAT DELETED"
                            }
                        )
                    }
                }

                "settings" -> SettingsDrawer(
                    scrollState = settingsScrollState,
                    onDismiss = { pop() },
                    onOpenAbout = { push(LatticeDestination.About) },
                    onOpenIdentity = { push(LatticeDestination.Identity) },
                    onOpenProvisioning = {
                        service?.refreshProvisioning()
                        push(LatticeDestination.Provisioning)
                    },
                    onScanQr = { onScanQr() },
                    onRefresh = {
                        service?.refreshNodes()
                        onRefreshRequest()
                        notice = "NODE FEED REFRESHED"
                    },
                    onRunGc = {
                        service?.runGc()
                        notice = "Expired bundles cleared"
                    },
                    strategy = health.strategy,
                    powerLabel = duty?.label ?: "—",
                    emergency = duty?.mode == 2,
                    onCycleStrategy = { cycleStrategy() },
                    onToggleEmergency = { toggleEmergency() },
                    onOpenLogs = {
                        service?.refreshTransmissionLogs()
                        push(LatticeDestination.Logs)
                    },
                    onOpenCustody = {
                        service?.refreshQueue()
                        push(LatticeDestination.Custody)
                    },
                    convergence = convergence,
                    onToggleConvergence = { layer -> toggleConvergence(layer) },
                    themeMode = themeMode,
                    onThemeModeChange = onThemeModeChange,
                    profile = profile,
                    userId = userId,
                    onOpenProfile = {
                        haptics.softTap()
                        push(LatticeDestination.Profile)
                    },
                    onBackup = {
                        haptics.softTap()
                        restorePlan = null
                        restoreError = null
                        if (demo) {
                            notice = "BACKUP IS UNAVAILABLE IN DEMO MODE"
                        } else {
                            showBackupDialog = true
                        }
                    },
                    onRestore = {
                        haptics.softTap()
                        if (demo) {
                            notice = "RESTORE IS UNAVAILABLE IN DEMO MODE"
                        } else {
                            restoreLauncher.launch("*/*")
                        }
                    }
                )

                "about" -> AboutScreen(
                    onBack = { pop() },
                    updater = updater
                )

                "logs" -> TransmissionLogScreen(
                    entries = txLogs,
                    onBack = { pop() },
                    onRefresh = { service?.refreshTransmissionLogs() }
                )

                "custody" -> CustodyQueueScreen(
                    bundles = queuedBundles,
                    onBack = { pop() },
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
                    onBack = { pop() },
                    onVerify = { peer ->
                        service?.verifyPeer(peer)
                        notice = "VERIFIED • ${peer.nickname}"
                    },
                    onRevoke = { peer ->
                        service?.revokePeer(peer)
                        notice = "VERIFICATION REVOKED • ${peer.nickname}"
                    },
                    onReset = {
                        val ok = service?.resetIdentity() ?: false
                        if (ok) {
                            profile = profileStore.load()
                            groups = groupStore.loadGroups()
                            groupMessages = groupStore.loadMessages()
                            refreshThreadMeta()
                            bumpPeerAvatars()
                        }
                        ok
                    },
                    recoveryCode = { passphrase ->
                        service?.loadIdentitySeeds()?.let { (ed, x) ->
                            try {
                                runCatching {
                                    RecoveryCode.encodeEncrypted(ed, x, passphrase)
                                }.getOrNull()
                            } finally {
                                ed.fill(0)
                                x.fill(0)
                            }
                        }
                    },
                    onRestore = { edSeed, xSeed ->
                        val ok = service?.restoreIdentity(
                            edSeed,
                            xSeed,
                            confirmedReplace = true
                        ) ?: false
                        val completed = if (ok) finishIdentityRestoreBookkeeping() else false
                        // Refresh even on failure: teardown may have wiped local
                        // state before the rebuilt node failed to start.
                        if (service != null) {
                            profile = profileStore.load()
                            groups = groupStore.loadGroups()
                            groupMessages = groupStore.loadMessages()
                            refreshThreadMeta()
                            bumpPeerAvatars()
                        }
                        ok && completed
                    },
                    onRestoreDataBackup = {
                        restoreLauncher.launch("*/*")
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
                    onBack = { pop() },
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

                "profile" -> ProfileScreen(
                    profile = profile,
                    userId = userId,
                    store = profileStore,
                    onSaved = { saved ->
                        profile = saved
                        if (!demo) {
                            service?.broadcastProfile(
                                saved.displayName,
                                saved.about,
                                LatticeAvatarTransport.encode(saved.photoPath),
                                saved.profileRevision
                            )
                        }
                        pop()
                        notice = "PROFILE SAVED • NAME UPDATED"
                    },
                    onBack = { pop() },
                    onOpenIdentity = { push(LatticeDestination.Identity) }
                )

                "contact" -> {
                    val contactNode = (topDestination as? LatticeDestination.ContactInfo)?.node
                    val contactVisible = contactNode?.let { node ->
                        presentedFor(
                            LatticeChatMetaStore.nodeKey(bytesToHex(node.peerEd)),
                            messages.filter { it.senderEd.contentEquals(node.peerEd) }
                        ).messages
                    }.orEmpty()
                    val contactProfile = contactNode?.let { node ->
                        peerProfiles[bytesToHex(node.peerEd)]
                    }
                    val peerAvatarPath = remember(peerAvatarTick, contactNode) {
                        contactNode?.let {
                            peerProfileStore.fileFor(bytesToHex(it.peerEd))?.absolutePath
                        }
                    }
                    val safety = when {
                        contactNode == null -> ByteArray(0)
                        demo -> ByteArray(8) { i ->
                            ((contactNode.peerEd.getOrElse(i) { 0 } * 31 + i * 17)).toByte()
                        }
                        else -> service?.computeSafetyNumber(contactNode.peerEd) ?: ByteArray(0)
                    }
                    fun updateNodeTrust(node: LiveNode, level: Int) {
                        val updated = node.copy(trustLevel = level)
                        if (activeNode?.peerEd?.contentEquals(node.peerEd) == true) {
                            activeNode = updated
                        }
                        if (backStack.lastOrNull() is LatticeDestination.ContactInfo) {
                            backStack = backStack.dropLast(1) + LatticeDestination.ContactInfo(updated)
                        }
                    }
                    fun peerInfoOf(node: LiveNode): PeerInfo? {
                        val source = if (demo) demoPeers else {
                            service?.peersInfoState?.value ?: emptyList()
                        }
                        return source.firstOrNull { it.peerEd.contentEquals(node.peerEd) }
                            ?: if (!demo) service?.getPeers()?.firstOrNull {
                                it.peerEd.contentEquals(node.peerEd)
                            } else {
                                null
                            }
                    }
                    ContactInfoScreen(
                        node = contactNode,
                        name = contactProfile?.displayName?.takeIf { it.isNotBlank() }
                            ?: contactNode?.nickname
                            ?: "Unknown contact",
                        about = contactProfile?.about?.takeIf { it.isNotBlank() }
                            ?: "Available on the Lattice mesh",
                        photoPath = peerAvatarPath,
                        safetyNumber = safety,
                        messageCount = contactVisible.size,
                        mediaCount = contactVisible.count { msg ->
                            val content = LatticePayload.decode(msg.body)
                            content is LatticePayload.Content.Photo ||
                                content is LatticePayload.Content.Gif
                        },
                        onBack = { pop() },
                        onMessage = { pop() },
                        onVerify = {
                            val node = contactNode
                            if (node != null) {
                                if (!demo) peerInfoOf(node)?.let { service?.verifyPeer(it) }
                                updateNodeTrust(node, 3)
                                notice = "VERIFIED • ${node.nickname}"
                            }
                        },
                        onRevoke = {
                            val node = contactNode
                            if (node != null) {
                                if (!demo) peerInfoOf(node)?.let { service?.revokePeer(it) }
                                updateNodeTrust(node, 1)
                                notice = "VERIFICATION REVOKED • ${node.nickname}"
                            }
                        }
                    )
                }

                "groupinfo" -> {
                    val targetGroupId = (topDestination as? LatticeDestination.GroupInfo)?.groupId
                        ?: activeGroupId
                    val group = groups.firstOrNull { it.id == targetGroupId }
                        ?: groups.firstOrNull()
                        ?: LatticeGroupStore.defaultGroup()
                    val conversation = groupUiMessages[group.id].orEmpty()
                    val renderable = conversation.filter { LatticePayload.isRenderable(it.body) }
                    val isMeshBroadcast = group.memberKeys.isEmpty()
                    val members = if (isMeshBroadcast) {
                        nodes
                    } else {
                        nodes.filter { keyOf(it) in group.memberKeys }
                    }
                    val totalMembers = latticeGroupMemberCount(group, selfKey, nodes.size)
                    GroupInfoScreen(
                        groupName = group.name,
                        groupId = group.id,
                        members = members,
                        totalMembers = totalMembers,
                        messageCount = renderable.size,
                        mediaCount = renderable.count { msg ->
                            val content = LatticePayload.decode(msg.body)
                            content is LatticePayload.Content.Photo ||
                                content is LatticePayload.Content.Gif
                        },
                        onBack = { pop() },
                        onMessage = { pop() }
                    )
                }

                else -> {
                    val resolveSender: (ByteArray) -> String? = { ed ->
                        val hex = bytesToHex(ed)
                        peerProfiles[hex]?.displayName?.takeIf { it.isNotBlank() }
                            ?: nodes.firstOrNull {
                                it.peerEd.isNotEmpty() && it.peerEd.contentEquals(ed)
                            }?.nickname
                    }
                    val carriersFor: (String) -> Int = { id ->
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
                    }
                    if (key == "group") {
                        val activeGroup = groups.firstOrNull { it.id == activeGroupId }
                            ?: groups.firstOrNull()
                            ?: LatticeGroupStore.defaultGroup()
                        val conversation = groupUiMessages[activeGroup.id].orEmpty()
                        val presented = presentedFor(
                            LatticeChatMetaStore.groupKey(activeGroup.id),
                            conversation
                        )
                        val memberCount =
                            latticeGroupMemberCount(activeGroup, selfKey, nodes.size)
                        val isMeshBroadcast = activeGroup.memberKeys.isEmpty()
                        ThreadScreen(
                            title = activeGroup.name,
                            node = null,
                            messages = presented.messages,
                            onBack = { pop() },
                            onSend = { text ->
                                val content = LatticePayload.decode(text)
                                val silent = content is LatticePayload.Content.LiveUpdate ||
                                    content is LatticePayload.Content.Reaction ||
                                    content is LatticePayload.Content.Edit ||
                                    content is LatticePayload.Content.Delete ||
                                    content is LatticePayload.Content.Profile
                                val ok = sendGroupMessage(activeGroup, text)
                                if (!silent) {
                                    notice = if (ok) {
                                        richSendNotice(content) ?: "QUEUED • optimistic render"
                                    } else {
                                        "NO LIVE LINK • move within BLE range"
                                    }
                                }
                            },
                            onMessageDeletedLocally = { messageId ->
                                chatMetaStore.markMessageDeleted(
                                    LatticeChatMetaStore.groupKey(activeGroup.id),
                                    messageId
                                )
                                notice = "MESSAGE DELETED"
                            },
                            groupStatus = if (isMeshBroadcast) {
                                "Mesh broadcast · $memberCount node${if (memberCount == 1) "" else "s"}"
                            } else {
                                "Group chat · ${memberCountLabel(memberCount)}"
                            },
                            resolveSender = resolveSender,
                            carriersFor = carriersFor,
                            fragment = fragments.firstOrNull(),
                            onOpenInfo = { push(LatticeDestination.GroupInfo(activeGroup.id)) },
                            onNotice = { notice = it }
                        )
                    } else {
                        val threadNode = activeNode
                        val threadKey = threadNode?.let {
                            LatticeChatMetaStore.nodeKey(bytesToHex(it.peerEd))
                        }
                        val threadMessages = if (
                            threadNode != null && threadNode.peerEd.isNotEmpty() &&
                            threadKey != null
                        ) {
                            presentedFor(
                                threadKey,
                                messages.filter { it.senderEd.contentEquals(threadNode.peerEd) }
                            ).messages
                        } else {
                            emptyList()
                        }
                        val threadProfile = threadNode?.let {
                            peerProfiles[bytesToHex(it.peerEd)]
                        }
                        val threadAvatarPath = remember(peerAvatarTick, threadNode) {
                            threadNode?.let {
                                peerProfileStore.fileFor(bytesToHex(it.peerEd))?.absolutePath
                            }
                        }
                        ThreadScreen(
                            title = threadProfile?.displayName?.takeIf { it.isNotBlank() }
                                ?: threadNode?.nickname
                                ?: "Node",
                            node = threadNode,
                            avatarPath = threadAvatarPath,
                            messages = threadMessages,
                            onBack = { pop() },
                            onSend = { text ->
                                val content = LatticePayload.decode(text)
                                val silent = content is LatticePayload.Content.LiveUpdate ||
                                    content is LatticePayload.Content.Reaction ||
                                    content is LatticePayload.Content.Edit ||
                                    content is LatticePayload.Content.Delete ||
                                    content is LatticePayload.Content.Profile
                                val ok = threadNode?.let { sendToNode(it, text) } ?: false
                                if (!silent) {
                                    notice = if (ok) {
                                        richSendNotice(content) ?: "QUEUED • optimistic render"
                                    } else {
                                        "NO LIVE LINK • move within BLE range"
                                    }
                                }
                            },
                            onMessageDeletedLocally = { messageId ->
                                if (threadKey != null) {
                                    chatMetaStore.markMessageDeleted(threadKey, messageId)
                                    notice = "MESSAGE DELETED"
                                }
                            },
                            resolveSender = resolveSender,
                            carriersFor = carriersFor,
                            fragment = fragments.firstOrNull(),
                            onOpenInfo = threadNode?.let { node ->
                                { push(LatticeDestination.ContactInfo(node)) }
                            },
                            onNotice = { notice = it }
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = screenKey == "inbox" && !newMessageOpen && !createGroupOpen,
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 20.dp, bottom = 86.dp),
            enter = fadeIn(tween(220, easing = LatticeMotion.FluidEase)) +
                scaleIn(tween(260, easing = LatticeMotion.FluidEase), initialScale = 0.8f),
            exit = fadeOut(tween(150)) + scaleOut(tween(180), targetScale = 0.86f)
        ) {
            NewMessageFab(
                onClick = {
                    haptics.lightImpact()
                    newMessageOpen = true
                }
            )
        }

        // Four primary destinations. Settings is not a tab: it is a system
        // surface reached from the gear in the Chats header and pushed onto
        // the navigation stack.
        AnimatedVisibility(
            visible = showsPrimaryNavigation && !newMessageOpen && !createGroupOpen,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = fadeIn(tween(200)) +
                slideInVertically(tween(280, easing = LatticeMotion.FluidEase)) { it / 2 },
            exit = fadeOut(tween(160)) +
                slideOutVertically(tween(220, easing = LatticeMotion.FluidExitEase)) { it / 3 }
        ) {
            LatticeBottomBar(
                selected = tab,
                onSelect = { destination ->
                    haptics.softTap()
                    when (destination) {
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

        NewMessageOverlay(
            visible = newMessageOpen,
            nodes = nodes,
            messages = visibleMessages,
            groups = groupSummaries,
            onDismiss = { newMessageOpen = false },
            onPickNode = { node ->
                newMessageOpen = false
                haptics.softTap()
                tab = LatticeTab.CHATS
                openNode(node)
            },
            onPickGroup = { groupId ->
                newMessageOpen = false
                haptics.softTap()
                tab = LatticeTab.CHATS
                openGroup(groupId)
            },
            onNewGroup = {
                newMessageOpen = false
                haptics.softTap()
                // New Message is only reachable from Chats, so a group created
                // from this sheet should return to Chats after the chat closes.
                tab = LatticeTab.CHATS
                createGroupOpen = true
            }
        )

        CreateGroupOverlay(
            visible = createGroupOpen,
            nodes = nodes,
            onDismiss = { createGroupOpen = false },
            onCreate = { name, memberKeys ->
                val newGroup = LatticeGroup(
                    id = LatticeGroupStore.newGroupId(),
                    name = name,
                    memberKeys = memberKeys,
                    createdAtMs = System.currentTimeMillis()
                )
                val updated = groups + newGroup
                groups = updated
                groupStore.saveGroups(updated)
                createGroupOpen = false
                haptics.softTap()
                // Existing group members should see the group immediately,
                // even before the first message is sent.
                announceGroup(newGroup)
                // Keep the current tab as the back target: creating a group
                // from Groups returns to Groups; from New Message it returns
                // to Chats (set when the sheet opened).
                openGroup(newGroup.id)
            }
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
                    color = LatticeColors.Accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }

    if (showBackupDialog) {
        BackupExportDialog(
            onDismiss = { showBackupDialog = false },
            onConfirm = { passphrase ->
                showBackupDialog = false
                val stamp = java.text.SimpleDateFormat(
                    "yyyyMMdd-HHmm",
                    java.util.Locale.US
                ).format(java.util.Date())
                pendingBackupPassphrase = passphrase
                val launched = runCatching {
                    backupLauncher.launch(
                        "lattice-backup-$stamp.${LatticeBackup.FILE_EXTENSION}"
                    )
                }.isSuccess
                if (!launched) {
                    pendingBackupPassphrase = null
                    notice = "NO FILE PICKER AVAILABLE"
                }
            }
        )
    }

    restorePlan?.let { plan ->
        BackupRestoreDialog(
            plan = plan,
            busy = restoreBusy,
            error = restoreError,
            onDismiss = {
                if (!restoreBusy) {
                    restorePlan = null
                    restoreError = null
                }
            },
            onConfirm = { passphrase ->
                if (!restoreBusy) {
                    restoreBusy = true
                    restoreError = null
                    scope.launch {
                        val result = runCatching {
                            withContext(Dispatchers.IO) {
                                LatticeBackup.restore(
                                    context = context,
                                    uri = plan.uri,
                                    passphrase = passphrase,
                                    service = service,
                                    profileStore = profileStore,
                                    groupStore = groupStore,
                                    metaStore = chatMetaStore,
                                    reactionStore = reactionStore,
                                    peerProfileStore = peerProfileStore
                                ).getOrThrow()
                            }
                        }
                        restoreBusy = false
                        result.fold(
                            onSuccess = { summary ->
                                restorePlan = null
                                restoreError = null
                                restoreRecoveryOutcome = loadRestoreProgress(context)
                                restoreRecovery = when (val outcome = restoreRecoveryOutcome) {
                                    is JournalLoadOutcome.Valid -> outcome.value
                                    else -> null
                                }
                                profile = profileStore.load()
                                groups = groupStore.loadGroups()
                                groupMessages = groupStore.loadMessages()
                                refreshThreadMeta()
                                service?.reloadMessages()
                                bumpPeerAvatars()
                                notice = buildString {
                                    append("RESTORED • ")
                                    append(summary.messageCount)
                                    append(" MESSAGES • ")
                                    append(summary.groups)
                                    append(" GROUPS")
                                }
                            },
                            onFailure = { error ->
                                // Metadata application can fail after the SQL
                                // snapshot import committed; reflect any partial
                                // local change and let the user retry safely.
                                profile = profileStore.load()
                                groups = groupStore.loadGroups()
                                groupMessages = groupStore.loadMessages()
                                refreshThreadMeta()
                                service?.reloadMessages()
                                bumpPeerAvatars()
                                restoreRecoveryOutcome = loadRestoreProgress(context)
                                val restoreOutcome = restoreRecoveryOutcome
                                restoreRecovery = when (restoreOutcome) {
                                    is JournalLoadOutcome.Valid -> restoreOutcome.value
                                    else -> null
                                }
                                restoreError = error.message
                                    ?.takeIf(String::isNotBlank)
                                    ?: "Restore failed"
                                notice = "RESTORE FAILED"
                            }
                        )
                    }
                }
            }
        )
    }

    // Handle interrupted metadata restore (valid journal) in normal shell.
    if (restorePlan == null && restoreRecovery != null) {
        val interrupted = restoreRecovery!!
        RestoreIncompleteDialog(
            progress = interrupted,
            onRetry = {
                restoreRecoveryOutcome = loadRestoreProgress(context)
                val restoreOutcome = restoreRecoveryOutcome
                restoreRecovery = when (restoreOutcome) {
                    is JournalLoadOutcome.Valid -> restoreOutcome.value
                    else -> null
                }
                notice = null
                restoreLauncher.launch("*/*")
            },
            onNotNow = {
                // Keep the durable marker so the next launch offers recovery
                // again; only dismiss the prompt for this session.
                restoreRecovery = null
            }
        )
    }

    // Corruption is blocked before the shell is composed above; valid
    // interrupted restores keep the retry prompt in the normal shell.
}

/**
 * Group headcount. `memberKeys` is meant to hold the *other* members, with this
 * device added as +1. Some member-side stores can still contain our own key, so
 * count the distinct others explicitly to avoid double-counting. The mesh
 * broadcast group (empty member list) means "every known node plus me".
 */
private fun latticeGroupMemberCount(
    group: LatticeGroup,
    selfKey: String,
    knownPeerCount: Int
): Int {
    if (group.memberKeys.isEmpty()) return knownPeerCount + 1
    val others = group.memberKeys.count {
        it.isNotBlank() && !it.equals(selfKey, true)
    }
    return others + 1
}

/** Optional send feedback for rich envelopes; null keeps the default notice. */
private fun richSendNotice(content: LatticePayload.Content): String? = when (content) {
    is LatticePayload.Content.Photo -> "PHOTO QUEUED • sealed for delivery"
    is LatticePayload.Content.Gif -> "GIF QUEUED • sealed for delivery"
    is LatticePayload.Content.Location -> if (content.live) {
        "LIVE LOCATION SHARED • ${LatticeLocation.LIVE_DURATION_MS / 60_000} min"
    } else {
        "LOCATION QUEUED • sealed for delivery"
    }
    else -> null
}

@Composable
private fun NewMessageFab(onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.92f else 1f,
        animationSpec = LatticeMotion.ElasticSqueeze,
        label = "fabPress"
    )
    Box(
        modifier = Modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .shadow(
                elevation = 14.dp,
                shape = LatticeShapes.Button,
                ambientColor = LatticeColors.Accent.copy(alpha = 0.34f),
                spotColor = LatticeColors.Accent.copy(alpha = 0.24f)
            )
            .size(56.dp)
            .clip(LatticeShapes.Button)
            .background(LatticeColors.BrandBrush)
            .clickable(interactionSource = interaction, indication = null) { onClick() },
        contentAlignment = Alignment.Center
    ) {
        LatticeIcon(
            glyph = LatticeGlyph.EDIT,
            contentDescription = "New message",
            tint = LatticeColors.OnGradient,
            gradient = false,
            modifier = Modifier.size(24.dp)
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
