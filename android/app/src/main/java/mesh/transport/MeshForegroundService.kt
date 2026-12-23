package mesh.transport

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelUuid
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import mesh.transport.KeystoreHelper
import mesh.ui.MeshDiagnosticActivity
import mesh.ui.lattice.IdentityRestoreStage
import mesh.ui.lattice.IdentityRestoreTracker
import mesh.ui.lattice.JournalLoadResult
import mesh.ui.lattice.LatticeBackup
import mesh.ui.lattice.MeshServiceStartupDeps
import mesh.ui.lattice.MeshServiceStartupOutcome
import mesh.ui.lattice.PrefsIdentityRestoreStorage
import mesh.ui.lattice.PrefsRestoreProgressStorage
import mesh.ui.lattice.loadRestoreProgress
import mesh.ui.lattice.runMeshServiceStartup
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.sqrt

/** A message shown in the diagnostic UI. */
data class UiMessage(
    val id: String,
    val senderEd: ByteArray,
    val body: String,
    val isOutgoing: Boolean,
    val confirmed: Boolean,
    val timestampMs: Long
)

/**
 * A node as rendered by the Lattice UI: a known peer (direct or DTN-cached)
 * merged with its live BLE link state.
 */
data class LiveNode(
    val address: String,
    val nickname: String,
    val peerEd: ByteArray,
    val peerX: ByteArray,
    val rssi: Int,
    val connected: Boolean,
    val trustLevel: Int,
    val lastSeenAt: Long
) {
    val hasLiveSignal: Boolean get() = rssi != Int.MIN_VALUE

    /** Estimated hop count for display: direct links are 1 hop. */
    val hops: Int get() = if (connected) 1 else 0
}

/** Aggregate counters rendered in the Lattice system bar. */
data class LatticeStats(
    val directPeers: Int = 0,
    val knownPeers: Int = 0,
    val queuedMessages: Int = 0,
    val queuedBytes: Long = 0,
    val deliveredMessages: Int = 0
)

/**
 * A grant this device issued that the node has not acknowledged yet.
 *
 * The UI renders this optimistically: the card turns cyan the moment the grant
 * leaves, and rolls back to amber when the acknowledgement never arrives.
 */
data class PendingGrant(
    val peerEd: ByteArray,
    val peerX: ByteArray,
    val issuedAtMs: Long,
    val deadlineMs: Long,
    val roleFlags: Int,
    val ttlSecs: Int,
    val storageBytes: Int
)

/** Everything the provisioning panel needs to render. */
data class ProvisioningState(
    val enrollment: EnrollmentInfo? = null,
    /** This device's Ed25519 public key, so it can show what it is. */
    val ownEd: ByteArray = ByteArray(0),
    /** Stable factory tag derived from [ownEd]. */
    val ownFactoryTag: ByteArray = ByteArray(8),
    /** The network this device administers; nodes it enrolls join this one. */
    val authorityNetworkId: ByteArray = ByteArray(16),
    val invites: List<ProvisionInviteInfo> = emptyList(),
    val provisioned: List<ProvisionedPeerInfo> = emptyList(),
    val pending: List<PendingGrant> = emptyList()
) {
    /** True when this device has never been enrolled into a network. */
    val isEnrolled: Boolean get() = enrollment != null

    /**
     * True when this device is the root of the network it would enroll into.
     *
     * A device enrolled by somebody else is a member, not an authority, so it
     * must not hand out grants.
     */
    val administersNetwork: Boolean
        get() = enrollment != null && enrollment.networkId.contentEquals(authorityNetworkId)
}

@SuppressLint("MissingPermission")
class MeshForegroundService : Service() {

    companion object {
        private const val TAG = "OneBitMeshBLE"
        private const val CHANNEL_ID = "onebit_mesh_channel"
        private const val NOTIF_ID = 1001
        /** Recent rows mirrored into UI state; the database keeps the full history. */
        private const val MAX_UI_MESSAGES = 10_000
        private const val MESSAGE_CHANNEL_ID = "lattice_messages_v1"
        const val EXTRA_OPEN_PEER_HEX = "lattice_open_peer_hex"
        const val EXTRA_OPEN_GROUP_ID = "lattice_open_group_id"
        const val EXTRA_OPEN_MESSAGE_ID = "lattice_open_message_id"

        // Custom 128-bit GATT Service & Characteristics
        val SERVICE_UUID: UUID = UUID.fromString("0000b701-0000-1000-8000-00805f9b34fb")
        val RX_CHAR_UUID: UUID = UUID.fromString("0000b702-0000-1000-8000-00805f9b34fb")
        val TX_CHAR_UUID: UUID = UUID.fromString("0000b703-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        val PRESENCE_BEACON_INTERVAL_MS = 30_000L
        val PACKET_TYPE_PRESENCE = 0x01
        val PACKET_TYPE_PROVISIONING = 0x07
        /** Rotating scan-response token length (no stable hint or key material). */
        private const val ADV_PAYLOAD_BYTES = 12
        /** Outer frame header on the wire: 40 bytes before the payload. */
        private const val FRAME_HEADER_BYTES = 40
        private const val WAKELOCK_TAG = "OneBitMesh:ble"
        private const val BLE_RESTART_INTERVAL_MS = 60_000L

        /**
         * After losing the central tie-breaker a node stays peripheral-only for
         * this long. A short retry throttle on the winning side prevents a
         * tight connect/fail loop.
         */
        private const val TIE_BREAK_COOLDOWN_MS = 45_000L
        private const val CENTRAL_RETRY_COOLDOWN_MS = 10_000L

        /** How long a grant may sit unacknowledged before the UI rolls back. */
        const val PROVISION_ACK_TIMEOUT_MS = 15_000L

        /** The authority network lives for ten years. */
        const val ROOT_NETWORK_TTL_SECS = 10 * 365 * 24 * 60 * 60

        /** 256 MB for the authority's own relay queue. */
        const val ROOT_NETWORK_STORAGE_BYTES = 256 * 1024 * 1024
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null

    private lateinit var bluetoothManager: BluetoothManager
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var gattServer: BluetoothGattServer? = null
    private var txCharacteristic: BluetoothGattCharacteristic? = null

    /** The Rust MeshNode (one per service). */
    var meshNode: MeshNodeWrapper? = null

    private var listener: MeshNodeWrapper.Listener? = null

    /**
     * Incoming-message callback for the UI. The service posts the system
     * notification; the app uses the same hook to suppress it when its thread
     * is already open on the sender.
     */
    var incomingMessageListener: ((UiMessage) -> Unit)? = null

    /** UI policy hook: true suppresses the system notification for a message. */
    var incomingNotificationFilter: ((UiMessage) -> Boolean)? = null

    /**
     * Bumped whenever an incoming group-chat envelope creates or updates a
     * group in [mesh.ui.lattice.LatticeGroupStore]. The UI watches this and
     * reloads its group lists so member-side groups appear immediately.
     */
    val groupInboxState = mutableStateOf(0)

    /**
     * Bumped whenever a peer avatar is written to
     * [mesh.ui.lattice.LatticePeerProfileStore]. The UI watches this so contact
     * info and chat headers pick up a newly shared photo.
     */
    val peerAvatarState = mutableStateOf(0)

    /** Messages observed by the diagnostic UI. */
    val messagesState = mutableStateOf<List<UiMessage>>(emptyList())
    private val uiMessages = mutableListOf<UiMessage>()

    /** Live node list and aggregate counters for the Lattice UI. */
    val nodesState = mutableStateOf<List<LiveNode>>(emptyList())
    val statsState = mutableStateOf(LatticeStats())

    /** Radar health, adaptive power plan, neighbours and accountability log. */
    val healthState = mutableStateOf(MeshHealthInfo())
    val dutyState = mutableStateOf<DutyPlanInfo?>(null)
    val neighborsState = mutableStateOf<List<NeighborInfo>>(emptyList())
    val convergenceState = mutableStateOf<List<LinkCapabilityInfo>>(emptyList())
    val transmissionLogsState = mutableStateOf<List<TransmissionLogEntry>>(emptyList())

    /** Bundles held for store-and-forward, and transfers still being reassembled. */
    val queuedBundlesState = mutableStateOf<List<QueuedBundleInfo>>(emptyList())
    val fragmentsState = mutableStateOf<List<FragmentProgressInfo>>(emptyList())

    /** Our own Ed25519 public key and the full trust list for the key screen. */
    val identityState = mutableStateOf<ByteArray>(ByteArray(0))
    val peersInfoState = mutableStateOf<List<PeerInfo>>(emptyList())

    /** Enrollment, discovered invites and in-flight grants for the provisioning screen. */
    val provisioningState = mutableStateOf(ProvisioningState())

    /** Unconfigured nodes that advertised themselves, keyed by Ed25519 hex. */
    private val provisionInvites = LinkedHashMap<String, ProvisionInviteInfo>()

    /** Grants waiting for an acknowledgement, keyed by the node's Ed25519 hex. */
    private val pendingGrants = ConcurrentHashMap<String, PendingGrant>()

    /** Last scan RSSI per BLE address. */
    private val addressRssi = ConcurrentHashMap<String, Int>()

    /** Address -> presence identity, learned from beacons on that link. */
    private val addressPeer = ConcurrentHashMap<String, PresenceBeaconInfo>()

    /** Battery, movement and radio-schedule state for adaptive duty cycling. */
    private val batteryManager by lazy {
        getSystemService(Context.BATTERY_SERVICE) as BatteryManager
    }
    private val sensorManager by lazy {
        getSystemService(Context.SENSOR_SERVICE) as SensorManager
    }
    @Volatile private var isMoving = false
    @Volatile private var emergencyMode = false
    private var movementBaseline = 9.81f
    @Volatile private var advertiseMode = AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
    @Volatile private var scanMode = ScanSettings.SCAN_MODE_LOW_LATENCY
    @Volatile private var scanActive = false
    @Volatile private var advertiseActive = false
    @Volatile private var lastScanResultMs = 0L
    @Volatile private var appliedDutyMode = -1
    private var lastDutyApplyMs = 0L
    private var scanGateJob: Job? = null
    private var backgroundLoopsStarted = false

    private val movementListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val x = event.values[0]
            val y = event.values[1]
            val z = event.values[2]
            val magnitude = sqrt(x * x + y * y + z * z)
            // Low-pass baseline tracks gravity; the residual is movement.
            movementBaseline = movementBaseline * 0.92f + magnitude * 0.08f
            isMoving = abs(magnitude - movementBaseline) > 1.4f
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    @Volatile
    private var lastNodesRefreshMs = 0L

    /** Refresh at most once per second so scanner callbacks stay cheap. */
    private fun maybeRefreshNodes() {
        val now = System.currentTimeMillis()
        if (now - lastNodesRefreshMs < 1_000L) return
        lastNodesRefreshMs = now
        refreshNodes()
    }

    private var localNickname: String = "mesh-device"

    private enum class LinkRole { CENTRAL, PERIPHERAL }

    private data class PeerSession(
        val address: String,
        val role: LinkRole,
        var usableMtu: Int = 20,
        var gattClient: BluetoothGatt? = null,
        var rxChar: BluetoothGattCharacteristic? = null,
        var device: BluetoothDevice? = null,
        val outboundQueue: Channel<ByteArray> = Channel(128),
        var inFlightAck: CompletableDeferred<Boolean>? = null,
        var writerJob: Job? = null,
        val connectedAtMs: Long = System.currentTimeMillis()
    )

    private val activePeers = ConcurrentHashMap<String, PeerSession>()
    private val pendingOutgoing = ConcurrentHashMap<String, Long>()
    /** Addresses whose peer won the central tie-breaker; do not dial them. */
    private val tieBreakCooldownUntil = ConcurrentHashMap<String, Long>()
    /**
     * Ephemeral advertisement token observed from each scanned address. The
     * 12-byte token rotates every advertising epoch and on process restart, so
     * it only correlates duplicate sightings of one phone within the current
     * epoch. Once a signed presence beacon arrives, duplicate links are
     * resolved against the authenticated Ed25519 identity instead.
     */
    private val addressAdvToken = ConcurrentHashMap<String, String>()

    private val binder = LocalBinder()

    inner class LocalBinder : Binder() {
        val service: MeshForegroundService = this@MeshForegroundService
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        startAsForeground()
        acquireWakeLock()

        localNickname = (Build.MODEL ?: "mesh-device").replace(Regex("\\s+"), "-")

        bluetoothManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = bluetoothManager.adapter

        if (bluetoothAdapter == null) {
            Log.e(TAG, "Bluetooth unavailable on this device")
            stopSelf()
            return
        }

        if (!hasBlePermissions()) {
            Log.e(TAG, "Missing Bluetooth runtime permissions; stopping service")
            stopSelf()
            return
        }

        try {
            if (bluetoothAdapter?.isEnabled != true) {
                Log.e(TAG, "Bluetooth is disabled; stopping service")
                stopSelf()
                return
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "Bluetooth permission denied", e)
            stopSelf()
            return
        }

        // Initialize the Rust MeshNode through JNA.
        listener = object : MeshNodeWrapper.Listener {
            override fun onSendFrames(peerAddr: String, frames: List<List<ByteArray>>) {
                sendFramesToPeer(peerAddr, frames)
            }

            override fun onMessageReceived(
                msgId: ByteArray,
                senderId: ByteArray,
                body: String
            ) {
                Log.d(TAG, "Message received: id=${msgId.joinToString("") { "%02x".format(it) }} sender=${senderId.joinToString("") { "%02x".format(it) }} len=${body.length}")
            }

            override fun onDeliveryConfirmed(msgId: ByteArray) {
                Log.d(
                    TAG,
                    "Delivery confirmed: ${msgId.joinToString("") { "%02x".format(it) }}"
                )
            }

            override fun onFfiError(throwable: Throwable) {
                Log.e(TAG, "FFI error", throwable)
            }
        }

        // Any restore temp file present before this service process initializes
        // is orphaned from a previous process that died mid-restore.
        runCatching { LatticeBackup.cleanupRestoreTemps(this) }

        // An interrupted identity restore must never silently generate a new
        // replacement identity on startup. Stay bound for the recovery screen
        // and wait for explicit recovery-code retry or a verified continue.
        // A corrupt metadata restore-progress journal must likewise block
        // before database-key initialization, node open, BLE setup, scanning,
        // advertising, or background mesh loops.
        val startupOutcome = runMeshServiceStartup(
            MeshServiceStartupDeps(
                loadIdentityJournal = {
                    IdentityRestoreTracker(PrefsIdentityRestoreStorage(this))
                        .currentOrCorrupt()
                },
                loadRestoreProgressJournal = {
                    loadRestoreProgress(PrefsRestoreProgressStorage(this))
                },
                initializeDatabaseKey = {
                    val keystore = KeystoreHelper.getInstance(this)
                    keystore.unwrapDbKey() ?: keystore.generateAndWrapDbKey().also {
                        Log.i(TAG, "Generated new database encryption key")
                    }
                },
                openNode = { dbKey ->
                    meshNode = this@MeshForegroundService.openNode(dbKey)
                },
                onIdentityRecoveryRequired = { interruptedIdentity ->
                    Log.w(
                        TAG,
                        "Interrupted identity restore (${interruptedIdentity.stage.wire}); " +
                            "deferring node startup for explicit recovery"
                    )
                },
                onCorruptIdentityJournal = { reason ->
                    Log.e(
                        TAG,
                        "Corrupted identity restore journal: $reason; refusing to start node"
                    )
                },
                onCorruptRestoreProgressJournal = { reason ->
                    Log.e(
                        TAG,
                        "Corrupted restore progress journal: $reason; refusing to start node"
                    )
                },
                onOpenNodeFailed = { t ->
                    Log.e(TAG, "Failed to initialize native MeshNode", t)
                },
                stopService = { stopSelf() },
                setupGattServer = ::setupGattServer,
                startAdvertising = ::startAdvertising,
                startScanning = ::startScanning,
                startBackgroundLoops = ::startBackgroundLoops,
                restoreMessages = ::restoreMessages,
                refreshNodes = ::refreshNodes
            )
        )
        if (startupOutcome != MeshServiceStartupOutcome.STARTED) return
        Log.d(TAG, "MeshForegroundService created, nickname=$localNickname")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        try {
            scanGateJob?.cancel()
            sensorManager.unregisterListener(movementListener)
            stopScanning()
            advertiser?.stopAdvertising(advertiseCallback)
            advertiseActive = false
            activePeers.keys.toList().forEach { cleanupPeer(it) }
            gattServer?.close()
            meshNode?.shutdown()
        } catch (t: Throwable) {
            Log.w(TAG, "Error while shutting down BLE", t)
        }
        backgroundLoopsStarted = false
        serviceScope.cancel()
        releaseWakeLock()
        super.onDestroy()
        Log.d(TAG, "MeshForegroundService destroyed")
    }

    private fun startBackgroundLoops() {
        if (backgroundLoopsStarted) return
        backgroundLoopsStarted = true
        startMovementDetection()
        startMaintenanceLoop()
        startPresenceBeaconLoop()
        startSyncLoop()
        startBleRestartLoop()
        startDutyCycleLoop()
    }

    private fun hasBlePermissions(): Boolean {
        val required = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                android.Manifest.permission.BLUETOOTH_SCAN,
                android.Manifest.permission.BLUETOOTH_CONNECT,
                android.Manifest.permission.BLUETOOTH_ADVERTISE
            )
        } else {
            listOf(android.Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return required.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun startAsForeground() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Lattice - offline messaging",
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }

        val notification: Notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    // =========================================================================
    // 1. PERIPHERAL ROLE: GATT SERVER + ADVERTISING
    // =========================================================================

    private fun setupGattServer() {
        gattServer = bluetoothManager.openGattServer(this, gattServerCallback)

        val service = BluetoothGattService(
            SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY
        )

        val rxChar = BluetoothGattCharacteristic(
            RX_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )

        val txChar = BluetoothGattCharacteristic(
            TX_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        val cccd = BluetoothGattDescriptor(
            CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
        )
        txChar.addDescriptor(cccd)

        service.addCharacteristic(rxChar)
        service.addCharacteristic(txChar)
        txCharacteristic = txChar

        gattServer?.addService(service)
        Log.i(TAG, "GATT Server initialized with RX/TX characteristics")
    }

    private fun startAdvertising() {
        advertiser = bluetoothAdapter?.bluetoothLeAdvertiser
        if (advertiser == null) {
            Log.e(TAG, "BLE advertising not supported on this device")
            return
        }
        val payload = meshNode?.advertisingPayload() ?: return

        advertiseActive = false
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(advertiseMode)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()

        // Primary packet: only the 128-bit service UUID (fits in 31 bytes).
        val primaryData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()

        // Scan response: 12-byte ephemeral rotating token as service data.
        // It changes every advertising epoch and never carries the stable
        // routing hint or public key.
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceData(ParcelUuid(SERVICE_UUID), payload)
            .build()

        advertiser?.startAdvertising(settings, primaryData, scanResponse, advertiseCallback)
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            advertiseActive = true
            Log.i(TAG, "BLE Advertising started")
        }

        override fun onStartFailure(errorCode: Int) {
            advertiseActive = false
            Log.e(TAG, "BLE Advertising failed: errorCode=$errorCode")
        }
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            val addr = device.address
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                val existing = activePeers[addr]
                if (existing != null && existing.role == LinkRole.CENTRAL) {
                    // We won the tie-breaker and already hold a central link.
                    // A simultaneous peripheral connection would overwrite the
                    // session and orphan its writer, so refuse this duplicate.
                    Log.i(TAG, "[Peripheral] Refusing duplicate link to $addr (central already up)")
                    try {
                        gattServer?.cancelConnection(device)
                    } catch (t: Throwable) {
                        Log.w(TAG, "cancelConnection failed for $addr", t)
                    }
                    return
                }
                if (existing != null) return

                // BLE addresses are random and change whenever advertising
                // restarts. Within one advertising epoch the same phone
                // advertises the same ephemeral token, so use it to avoid
                // holding two simultaneous links. Across epoch boundaries the
                // authenticated presence identity below resolves duplicates.
                val token = addressAdvToken[addr]
                if (token != null) {
                    val duplicates = activePeers.entries
                        .filter { it.key != addr && addressAdvToken[it.key] == token }
                        .toList()
                    if (duplicates.any { it.value.role == LinkRole.CENTRAL }) {
                        Log.i(
                            TAG,
                            "[Peripheral] Refusing duplicate link to $addr " +
                                "(central link for ephemeral token already up)"
                        )
                        try {
                            gattServer?.cancelConnection(device)
                        } catch (t: Throwable) {
                            Log.w(TAG, "cancelConnection failed for $addr", t)
                        }
                        return
                    }
                    for (dup in duplicates) {
                        Log.i(
                            TAG,
                            "[Peripheral] Replacing stale link ${dup.key} with $addr " +
                                "(same ephemeral token)"
                        )
                        dropPeerLink(dup.key)
                    }
                }

                Log.i(TAG, "[Peripheral] Peer connected: $addr")
                val session = PeerSession(
                    address = addr,
                    role = LinkRole.PERIPHERAL,
                    device = device
                )
                activePeers[addr] = session
                startSingleFlightSender(session)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val existing = activePeers[addr]
                if (existing != null && existing.role != LinkRole.PERIPHERAL) {
                    // This is the refused duplicate going away; the central
                    // session is still healthy.
                    Log.d(TAG, "[Peripheral] Duplicate link to $addr disconnected")
                    return
                }
                Log.i(TAG, "[Peripheral] Peer disconnected: $addr")
                cleanupPeer(addr)
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            val session = activePeers[device.address] ?: return
            if (session.role != LinkRole.PERIPHERAL) return
            session.usableMtu = (mtu - 3).coerceAtLeast(20)
            Log.d(TAG, "[Peripheral] MTU updated for ${device.address}: $mtu")
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }

            if (descriptor.uuid == CCCD_UUID &&
                value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            ) {
                val addr = device.address
                val session = activePeers[addr] ?: return
                if (session.role != LinkRole.PERIPHERAL) return
                Log.i(TAG, "[Peripheral] Central subscribed to TX notifications: $addr")

                serviceScope.launch {
                    val initialFrames =
                        meshNode?.onPeerConnected(addr, session.usableMtu) ?: emptyList()
                    initialFrames.forEach { frags ->
                        frags.forEach { session.outboundQueue.trySend(it) }
                    }
                    sendPresenceBeaconToPeer(addr)
                    refreshTelemetry()
                }
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            }
            if (characteristic.uuid == RX_CHAR_UUID && value.isNotEmpty()) {
                processIncomingBytes(device.address, value)
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            activePeers[device.address]?.inFlightAck?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }
    }

    // =========================================================================
    // 2. CENTRAL ROLE: SCANNER + TIE-BREAKER + GATT CLIENT
    // =========================================================================

    private fun startScanning() {
        if (scanActive) return
        scanner = bluetoothAdapter?.bluetoothLeScanner
        if (scanner == null) {
            Log.e(TAG, "BLE scanner not available")
            return
        }
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(scanMode)
            .build()

        try {
            scanner?.startScan(listOf(filter), settings, scanCallback)
            scanActive = true
            Log.i(TAG, "BLE Scanner started (mode=$scanMode)")
        } catch (t: Throwable) {
            Log.w(TAG, "BLE scan start failed", t)
        }
    }

    private fun stopScanning() {
        try {
            scanner?.stopScan(scanCallback)
        } catch (_: Throwable) {
        }
        scanActive = false
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            val addr = device.address
            addressRssi[addr] = result.rssi
            lastScanResultMs = System.currentTimeMillis()
            maybeRefreshNodes()

            if (activePeers.containsKey(addr) || pendingOutgoing.containsKey(addr)) return

            val peerAdv = result.scanRecord?.getServiceData(ParcelUuid(SERVICE_UUID))
                ?: ByteArray(0)
            if (peerAdv.size >= ADV_PAYLOAD_BYTES) {
                val token = hexKey(peerAdv)
                addressAdvToken[addr] = token
                // The same phone can appear under several random addresses
                // within one advertising epoch. Never open a second link to a
                // peer we are already connected to under the same token.
                if (activePeers.any { (linkedAddr, _) ->
                        linkedAddr != addr && addressAdvToken[linkedAddr] == token
                    }
                ) {
                    Log.d(TAG, "Already linked to ephemeral token ${token.take(12)}; not dialing $addr")
                    return
                }
            }
            val action = meshNode?.onScanResult(addr, result.rssi, peerAdv)

            if (action != 2) return // InitiateConnection

            // Symmetric tie-breaker over the whole ephemeral payload. Both
            // sides compare the same 12-byte tokens, so exactly one side dials.
            // Tokens rotate every epoch, which is why link identity is settled
            // by the signed presence beacon after connecting.
            val localAdv = meshNode?.advertisingPayload() ?: return
            val now = System.currentTimeMillis()
            if (compareAdvertisements(localAdv, peerAdv) > 0) {
                val retryAfter = tieBreakCooldownUntil[addr] ?: 0L
                if (now < retryAfter) return
                Log.i(TAG, "[Central] Won tie-breaker, connecting to $addr")
                connectAsCentral(device)
            } else {
                // Never fall back to a central connection while losing the
                // tie-breaker: when both phones did that they each connected
                // to the other in both roles and the duplicate GATT sessions
                // repeatedly tore the working link down.
                tieBreakCooldownUntil[addr] = now + TIE_BREAK_COOLDOWN_MS
                Log.d(TAG, "[Peripheral] Lost tie-breaker to $addr; waiting for its central link")
            }
        }
    }

    private fun connectAsCentral(device: BluetoothDevice) {
        val addr = device.address
        if (activePeers.containsKey(addr)) return
        val now = System.currentTimeMillis()
        val retryAfter = tieBreakCooldownUntil[addr] ?: 0L
        if (now < retryAfter) return

        pendingOutgoing[addr] = now
        val session = PeerSession(address = addr, role = LinkRole.CENTRAL, device = device)
        activePeers[addr] = session
        startSingleFlightSender(session)

        session.gattClient = device.connectGatt(
            this,
            false,
            gattClientCallback,
            BluetoothDevice.TRANSPORT_LE
        )
    }

    private val gattClientCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            val addr = gatt.device.address
            pendingOutgoing.remove(addr)

            val existing = activePeers[addr]
            if (existing != null && existing.role != LinkRole.CENTRAL) {
                // A peripheral session is the live link; this client is stale.
                try {
                    gatt.close()
                } catch (_: Throwable) {
                }
                return
            }

            if (newState == BluetoothProfile.STATE_CONNECTED &&
                status == BluetoothGatt.GATT_SUCCESS
            ) {
                // We won the tie-breaker, so our central link is authoritative.
                // If the same phone is also connected to our GATT server under
                // an older random address that still carries the same ephemeral
                // token, drop that peripheral duplicate now.
                val token = addressAdvToken[addr]
                if (token != null) {
                    val duplicates = activePeers.entries
                        .filter {
                            it.key != addr &&
                                it.value.role == LinkRole.PERIPHERAL &&
                                addressAdvToken[it.key] == token
                        }
                        .toList()
                    for (dup in duplicates) {
                        Log.i(
                            TAG,
                            "[Central] Dropping redundant peripheral link ${dup.key} " +
                                "for ephemeral token"
                        )
                        dropPeerLink(dup.key)
                    }
                }
                Log.i(TAG, "[Central] Connected to $addr, requesting MTU 512")
                gatt.requestMtu(512)
            } else {
                Log.i(TAG, "[Central] Disconnected from $addr (status=$status)")
                tieBreakCooldownUntil[addr] =
                    System.currentTimeMillis() + CENTRAL_RETRY_COOLDOWN_MS
                cleanupPeer(addr)
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            val addr = gatt.device.address
            activePeers[addr]?.usableMtu = (mtu - 3).coerceAtLeast(20)
            Log.i(TAG, "[Central] Negotiated MTU=$mtu with $addr, discovering services")
            gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val addr = gatt.device.address
            val session = activePeers[addr]
            if (session == null || session.role != LinkRole.CENTRAL) {
                try {
                    gatt.close()
                } catch (_: Throwable) {
                }
                return
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                cleanupPeer(addr)
                return
            }

            val service = gatt.getService(SERVICE_UUID) ?: run {
                cleanupPeer(addr)
                return
            }
            val rxChar = service.getCharacteristic(RX_CHAR_UUID)
            val txChar = service.getCharacteristic(TX_CHAR_UUID)
            if (rxChar == null || txChar == null) {
                cleanupPeer(addr)
                return
            }

            activePeers[addr]?.rxChar = rxChar

            gatt.setCharacteristicNotification(txChar, true)
            val cccd = txChar.getDescriptor(CCCD_UUID)
            if (cccd != null) {
                writeDescriptorCompat(gatt, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                onCentralLinkReady(addr)
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (descriptor.uuid == CCCD_UUID && status == BluetoothGatt.GATT_SUCCESS) {
                onCentralLinkReady(gatt.device.address)
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            activePeers[gatt.device.address]?.inFlightAck?.complete(
                status == BluetoothGatt.GATT_SUCCESS
            )
        }

        // Android 13+ (API 33+)
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == TX_CHAR_UUID && value.isNotEmpty()) {
                processIncomingBytes(gatt.device.address, value)
            }
        }

        // Android 12 and lower (API < 33)
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            val bytes = characteristic.value ?: return
            if (characteristic.uuid == TX_CHAR_UUID && bytes.isNotEmpty()) {
                processIncomingBytes(gatt.device.address, bytes)
            }
        }
    }

    private fun onCentralLinkReady(addr: String) {
        val session = activePeers[addr] ?: return
        if (session.role != LinkRole.CENTRAL) return
        Log.i(TAG, "[Central] Link ready with $addr (usableMtu=${session.usableMtu})")
        serviceScope.launch {
            val initialFrames = meshNode?.onPeerConnected(addr, session.usableMtu) ?: emptyList()
            initialFrames.forEach { frags ->
                frags.forEach { session.outboundQueue.trySend(it) }
            }
            sendPresenceBeaconToPeer(addr)
            refreshTelemetry()
        }
    }

    // =========================================================================
    // 3. UNIFIED SINGLE-FLIGHT TX QUEUE
    // =========================================================================

    private fun startSingleFlightSender(session: PeerSession) {
        if (session.writerJob != null) return
        session.writerJob = serviceScope.launch {
            for (frame in session.outboundQueue) {
                val ack = CompletableDeferred<Boolean>()
                session.inFlightAck = ack

                val dispatched = when (session.role) {
                    LinkRole.CENTRAL -> writeCentralCharacteristic(session, frame)
                    LinkRole.PERIPHERAL -> notifyPeripheralCharacteristic(session, frame)
                }

                if (!dispatched) {
                    session.inFlightAck = null
                    continue
                }

                // Wait for the GATT callback before the next frame (3s cap).
                withTimeoutOrNull(3_000) { ack.await() }
                session.inFlightAck = null
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun writeCentralCharacteristic(session: PeerSession, frame: ByteArray): Boolean {
        val gatt = session.gattClient ?: return false
        val rx = session.rxChar ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // BluetoothStatusCodes.SUCCESS == 0; avoid referencing the API 31
            // class on older devices.
            // Use a write *with* response: Android only invokes
            // onCharacteristicWrite() for that type, and the single-flight
            // queue waits for that callback before sending the next frame.
            gatt.writeCharacteristic(
                rx,
                frame,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ) == 0
        } else {
            rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            rx.value = frame
            gatt.writeCharacteristic(rx)
        }
    }

    @Suppress("DEPRECATION")
    private fun notifyPeripheralCharacteristic(session: PeerSession, frame: ByteArray): Boolean {
        val server = gattServer ?: return false
        val device = session.device ?: return false
        val tx = txCharacteristic ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            server.notifyCharacteristicChanged(device, tx, false, frame) == 0
        } else {
            tx.value = frame
            server.notifyCharacteristicChanged(device, tx, false)
        }
    }

    @Suppress("DEPRECATION")
    private fun writeDescriptorCompat(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        value: ByteArray
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, value)
        } else {
            descriptor.value = value
            gatt.writeDescriptor(descriptor)
        }
    }

    private fun sendFramesToPeer(peerAddr: String, frames: List<List<ByteArray>>) {
        for (frags in frames) {
            for (frag in frags) {
                enqueueWrite(peerAddr, frag)
            }
        }
    }

    private fun enqueueWrite(peerAddr: String, data: ByteArray) {
        activePeers[peerAddr]?.outboundQueue?.trySend(data)
    }

    /**
     * Apply a profile edit immediately: future signed beacons carry the new
     * display name, and every active link hears it before the UI pops back.
     */
    fun updateLocalProfile(displayName: String, about: String) {
        val clean = displayName.trim()
        if (clean.isNotEmpty()) {
            localNickname = clean.replace(Regex("\\s+"), "-").take(32)
        }
        Log.d(TAG, "Local profile updated: name=$localNickname aboutChars=${about.length}")
        val nowMs = System.currentTimeMillis()
        val beaconFrames = meshNode?.composePresenceBeacon(localNickname, nowMs).orEmpty()
        if (beaconFrames.isNotEmpty()) {
            for (session in activePeers.values) {
                beaconFrames.forEach { frags ->
                    frags.forEach { session.outboundQueue.trySend(it) }
                }
            }
        }
        refreshNodes()
    }

    /**
     * Send a signed profile control envelope to every known peer with a usable
     * X25519 key. Peers use the signed sender identity for attribution, so a
     * name change becomes visible in their contact sheet without a new QR.
     *
     * The envelope carries a monotonic revision signed by this identity's
     * Ed25519 key over the canonical `mesh/profile/v1` bytes. Callers that
     * just saved a [mesh.ui.lattice.LatticeProfile] pass its allocated
     * [revision]; otherwise a fresh revision is allocated here.
     */
    fun broadcastProfile(
        displayName: String,
        about: String,
        photoBase64: String? = null,
        revision: Long? = null
    ) {
        val cleanName = displayName.trim()
        val cleanAbout = about.trim()
        val cleanPhoto = photoBase64?.takeIf { it.isNotBlank() }
        val profileRevision = revision?.takeIf { it > 0L }
            ?: mesh.ui.lattice.LatticeProfileStore(this).nextRevision()
        val photoBytes = mesh.ui.lattice.LatticeProfileSigning.decodePhoto(cleanPhoto)
        if (photoBytes == null) {
            Log.w(TAG, "Skipping profile broadcast: photo is not valid base64")
            return
        }
        val signer = meshNode
        if (signer == null) {
            Log.w(TAG, "Skipping profile broadcast: mesh node not initialized")
            return
        }
        val signature = signer.signProfile(profileRevision, cleanName, cleanAbout, photoBytes)
        if (signature == null) {
            Log.w(TAG, "Skipping profile broadcast: profile signing failed")
            return
        }
        updateLocalProfile(cleanName, cleanAbout)
        val body = mesh.ui.lattice.LatticePayload.encode(
            mesh.ui.lattice.LatticePayload.Content.Profile(
                displayName = cleanName,
                about = cleanAbout,
                photoBase64 = cleanPhoto,
                revision = profileRevision,
                signature = mesh.ui.lattice.LatticeProfileSigning.encodeSignature(signature)
            )
        ).toByteArray(Charsets.UTF_8)
        val ourEd = signer.ourPublicKey()
        val peers = signer.getAllPeers()
        Log.i(TAG, "Broadcasting signed profile rev=$profileRevision to ${peers.size} stored peers")
        for (peer in peers) {
            if (peer.peerEd.size != 32 || peer.peerEd.contentEquals(ourEd)) continue
            if (peer.peerX.size != 32 || peer.peerX.all { it == 0.toByte() }) {
                Log.w(TAG, "Skipping profile for ${peer.nickname}: no X25519 key")
                continue
            }
            val ok = sendDirectMessage(peer.peerEd, peer.peerX, body)
            Log.i(TAG, "Profile envelope rev=$profileRevision to ${peer.nickname}: ok=$ok")
        }
    }

    // ── Public test API ──

    fun sendDirectMessage(recipientEd: ByteArray, recipientX: ByteArray, body: ByteArray): Boolean {
        // Prefer the link whose presence beacon named this recipient. Falling
        // back to "any active peer" is only a relay hint: the store-and-forward
        // queue still carries the bundle if the recipient is not adjacent.
        val recipientAddr = addressPeer.entries
            .firstOrNull {
                activePeers.containsKey(it.key) &&
                    it.value.peerEd.contentEquals(recipientEd)
            }
            ?.key
        val addr = recipientAddr ?: activePeers.keys.firstOrNull()
        // Size fragments to the negotiated ATT MTU so every frame (40-byte
        // header + payload) fits one write-with-response. Falls back to the
        // conservative 185-byte budget when no link is up yet.
        val usableMtu = addr?.let { activePeers[it]?.usableMtu } ?: 185
        val maxPayload = (usableMtu - FRAME_HEADER_BYTES).coerceAtLeast(32)
        val frames = meshNode?.sendDirectMessage(
            recipientEd, recipientX, body, System.currentTimeMillis(), maxPayload
        ) ?: return false
        if (frames.isEmpty()) return false

        if (addr != null) sendFramesToPeer(addr, frames)

        // Track the outgoing message for ACK display. The packet ID is derived
        // from the frame header (bytes 8..24).
        val firstFrame = frames.firstOrNull()?.firstOrNull()
        if (firstFrame != null && firstFrame.size >= 24) {
            val packetId = firstFrame.copyOfRange(8, 24)
            val id = packetId.joinToString("") { "%02x".format(it) }
            if (uiMessages.none { it.id == id }) {
                uiMessages.add(
                    UiMessage(
                        id = id,
                        senderEd = recipientEd,
                        body = String(body, Charsets.UTF_8),
                        isOutgoing = true,
                        confirmed = false,
                        timestampMs = System.currentTimeMillis()
                    )
                )
                messagesState.value = uiMessages.toList()
            }
        }
        refreshNodes()
        refreshTelemetry()
        return true
    }

    /**
     * Rebuild the in-memory thread from the local SQLCipher database.
     *
     * The relay queue only retains the sealed frame, which the sender cannot
     * decrypt, so outgoing text is mirrored into `messages` when composed and
     * incoming text when delivered. Restored backups are imported into the
     * same database before this runs; no plaintext message overlay is kept.
     */
    private fun restoreMessages() {
        val stored = meshNode?.getMessages(MAX_UI_MESSAGES) ?: return

        uiMessages.clear()
        for (message in stored) {
            uiMessages.add(
                UiMessage(
                    id = message.msgId.joinToString("") { "%02x".format(it) },
                    senderEd = message.peerEd,
                    body = message.body,
                    isOutgoing = message.isOutgoing,
                    confirmed = if (message.isOutgoing) message.confirmed else true,
                    timestampMs = message.timestampMs
                )
            )
        }
        uiMessages.sortBy { it.timestampMs }
        messagesState.value = uiMessages.toList()
        Log.i(TAG, "Restored ${stored.size} messages from the local store")
    }

    /** Rebuild threads after a local backup restore. */
    fun reloadMessages() = restoreMessages()

    /** Snapshot the full SQLCipher store for an encrypted backup. */
    fun exportBackupSnapshot(): SnapshotExportInfo? = meshNode?.exportSnapshot()

    /**
     * Restore snapshot rows into SQLCipher in one transaction, then refresh
     * the UI-facing message, peer and provisioning state. Returns >= 0
     * processed messages, -1 for invalid/oversized input, -2 for malformed
     * data or a failed transaction.
     */
    fun importBackupSnapshot(snapshot: ByteArray): Int {
        val node = meshNode ?: return -1
        val result = node.importSnapshot(snapshot)
        if (result >= 0) {
            restoreMessages()
            refreshNodes()
            publishProvisioningState()
        }
        return result
    }

    /**
     * Import legacy v2.4.0 messages into SQLCipher (deduplicated) and refresh
     * UI state. Returns >= 0 processed messages, or -1/-2/-3 on failure
     * (-3 means the legacy backup belongs to another identity).
     */
    fun importLegacyBackupMessages(encoded: ByteArray): Int {
        val node = meshNode ?: return -1
        val result = node.importLegacyMessages(encoded)
        if (result >= 0) {
            restoreMessages()
            refreshNodes()
            publishProvisioningState()
        }
        return result
    }

    fun runGc() {
        Log.d(TAG, "GC evicted ${meshNode?.tickGc() ?: 0} expired bundles")
        refreshTelemetry()
    }

    /** Get all known peers from the local database. */
    fun getPeers(): List<PeerInfo> = meshNode?.getAllPeers() ?: emptyList()

    /** Rebuild the live node feed and system-bar counters from peer + link state. */
    fun refreshNodes() {
        val ourEd = meshNode?.ourPublicKey() ?: ByteArray(0)
        val peers = (meshNode?.getAllPeers() ?: emptyList())
            .filter { ourEd.isEmpty() || !it.peerEd.contentEquals(ourEd) }
        val out = mutableListOf<LiveNode>()
        val matchedAddresses = HashSet<String>()
        val seenPeers = HashSet<String>()

        // One address per presence identity. A peer can be seen both through
        // its signed beacon and through the raw BLE address; preferring the
        // connected one keeps a single row per physical device.
        val addressByPeer = HashMap<String, String>()
        for ((addr, info) in addressPeer) {
            if (ourEd.isNotEmpty() && info.peerEd.contentEquals(ourEd)) continue
            val key = info.peerEd.joinToString("") { "%02x".format(it) }
            val current = addressByPeer[key]
            if (current == null ||
                (activePeers.containsKey(addr) && !activePeers.containsKey(current))
            ) {
                addressByPeer[key] = addr
            }
        }

        for (peer in peers) {
            val key = peer.peerEd.joinToString("") { "%02x".format(it) }
            if (!seenPeers.add(key)) continue

            val addr = addressByPeer[key]
            val connected = addr != null && activePeers.containsKey(addr)
            if (addr != null) matchedAddresses += addr
            out += LiveNode(
                address = addr ?: "",
                nickname = peer.nickname,
                peerEd = peer.peerEd,
                peerX = peer.peerX,
                rssi = addr?.let { addressRssi[it] } ?: Int.MIN_VALUE,
                connected = connected,
                trustLevel = peer.trustLevel,
                lastSeenAt = peer.lastSeenAt
            )
        }

        // Links that are up but whose presence beacon has not arrived yet.
        for ((addr, _) in activePeers) {
            if (addr in matchedAddresses) continue
            val info = addressPeer[addr]
            if (info != null && ourEd.isNotEmpty() && info.peerEd.contentEquals(ourEd)) continue

            val key = info?.peerEd?.joinToString("") { "%02x".format(it) } ?: addr
            if (!seenPeers.add(key)) {
                matchedAddresses += addr
                continue
            }
            matchedAddresses += addr
            out += LiveNode(
                address = addr,
                nickname = info?.nickname ?: "Node ${addr.takeLast(5)}",
                peerEd = info?.peerEd ?: ByteArray(0),
                peerX = info?.peerX ?: ByteArray(0),
                rssi = addressRssi[addr] ?: Int.MIN_VALUE,
                connected = true,
                trustLevel = 1,
                lastSeenAt = System.currentTimeMillis()
            )
        }

        nodesState.value = out.sortedWith(
            compareByDescending<LiveNode> { it.connected }
                .thenByDescending { it.rssi }
                .thenBy { it.nickname.lowercase() }
        )

        val pending = uiMessages.filter { it.isOutgoing && !it.confirmed }
        statsState.value = LatticeStats(
            directPeers = activePeers.size,
            knownPeers = out.size,
            queuedMessages = pending.size,
            queuedBytes = pending.sumOf { it.body.toByteArray(Charsets.UTF_8).size.toLong() },
            deliveredMessages = uiMessages.count { it.isOutgoing && it.confirmed }
        )

        identityState.value = if (ourEd.isNotEmpty()) ourEd else ByteArray(0)
        peersInfoState.value = peers
        refreshHealth()
    }

    /**
     * Refresh the radar/accountability surfaces and re-evaluate the radio
     * schedule. Called from [refreshNodes] and from the duty-cycle loop.
     */
    fun refreshHealth() {
        val node = meshNode ?: return
        node.health()?.let { healthState.value = it }
        node.neighbors().let { neighborsState.value = it }
        node.convergenceLayers().let { convergenceState.value = it }
        val plan = node.dutyPlan(
            batteryPct = batteryPct(),
            charging = isCharging(),
            peerDensity = activePeers.size,
            moving = isMoving,
            emergency = emergencyMode
        )
        dutyState.value = plan
        applyDutyPlan(plan)
    }

    /** Re-read the signed accountability log. */
    fun refreshTransmissionLogs() {
        transmissionLogsState.value = meshNode?.transmissionLogs(64) ?: emptyList()
    }

    /**
     * Re-read the store-and-forward queue and the partial transfers.
     *
     * Both are cheap reads from the local database, but they change whenever a
     * bundle is queued, relayed or expired, so they are refreshed together with
     * the health snapshot rather than on a timer of their own.
     */
    fun refreshQueue() {
        queuedBundlesState.value = meshNode?.queuedBundles(32) ?: emptyList()
        fragmentsState.value = meshNode?.pendingFragments() ?: emptyList()
    }

    /**
     * Refresh everything the accountability surfaces show.
     *
     * Called after every event that can move a bundle — sending, receiving,
     * taking custody, a garbage-collection pass and every link change — so the
     * radar, the custody queue and the transmission log never show stale state
     * while the 15-second duty loop keeps the plan itself up to date.
     */
    fun refreshTelemetry() {
        refreshHealth()
        refreshTransmissionLogs()
        refreshQueue()
    }

    /** Switch forwarding strategy at runtime. */
    fun setStrategy(name: String): Boolean {
        val ok = meshNode?.setStrategy(name) == true
        if (ok) refreshHealth()
        return ok
    }

    /** Enable or disable a convergence layer. */
    fun setConvergence(kind: Int, available: Boolean): Boolean {
        val ok = meshNode?.setConvergence(kind, available) == true
        if (ok) refreshHealth()
        return ok
    }

    /** Toggle the emergency power override. */
    fun setEmergencyBoost(enabled: Boolean) {
        emergencyMode = enabled
        refreshHealth()
    }

    /** Accept custody of a queued bundle and refresh the audit trail. */
    fun takeCustody(packetId: ByteArray): Boolean {
        val ok = meshNode?.takeCustody(packetId) == true
        if (ok) refreshTelemetry()
        return ok
    }

    /** Distinct peers known to carry a bundle, from the accountability log. */
    fun bundleCarriers(packetId: ByteArray): Int =
        meshNode?.bundleCarriers(packetId) ?: 0

    private fun batteryPct(): Int = try {
        batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            .coerceIn(0, 100)
    } catch (_: Throwable) {
        100
    }

    private fun isCharging(): Boolean = try {
        batteryManager.isCharging
    } catch (_: Throwable) {
        false
    }

    private fun startMovementDetection() {
        val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            ?: return
        sensorManager.registerListener(
            movementListener,
            accelerometer,
            SensorManager.SENSOR_DELAY_NORMAL
        )
    }

    /**
     * Re-evaluate battery, movement and density every fifteen seconds. The
     * planner itself is pure Rust; this loop only feeds it inputs and applies
     * the resulting radio schedule.
     */
    private fun startDutyCycleLoop() {
        serviceScope.launch {
            while (isActive) {
                refreshTelemetry()
                delay(15_000L)
            }
        }
    }

    /**
     * Apply a power plan to the real radio. Restarts are throttled so a mode
     * that flaps between Balanced and Eco does not thrash the controller.
     */
    private fun applyDutyPlan(plan: DutyPlanInfo?) {
        val plan = plan ?: return
        val now = System.currentTimeMillis()
        val modeChanged = plan.mode != appliedDutyMode
        if (!modeChanged && now - lastDutyApplyMs < 60_000L) return
        lastDutyApplyMs = now
        if (!modeChanged) return
        appliedDutyMode = plan.mode

        val nextAdvertise = when (plan.mode) {
            0 -> AdvertiseSettings.ADVERTISE_MODE_LOW_POWER
            2 -> AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
            else -> AdvertiseSettings.ADVERTISE_MODE_BALANCED
        }
        val nextScan = when (plan.mode) {
            0 -> ScanSettings.SCAN_MODE_LOW_POWER
            2 -> ScanSettings.SCAN_MODE_LOW_LATENCY
            else -> ScanSettings.SCAN_MODE_BALANCED
        }
        if (nextAdvertise != advertiseMode) {
            if (activePeers.isEmpty()) {
                advertiseMode = nextAdvertise
                try {
                    advertiser?.stopAdvertising(advertiseCallback)
                } catch (_: Throwable) {
                }
                startAdvertising()
            } else {
                // Changing the advertising mode means stopping and starting the
                // advertiser, which rotates our random BLE address and breaks
                // in-flight connections. Defer until the link goes away.
                Log.d(TAG, "Deferring advertising mode change while ${activePeers.size} link(s) are up")
            }
        }
        if (nextScan != scanMode) {
            scanMode = nextScan
            stopScanning()
        }
        scheduleScanGate(plan)
        Log.i(TAG, "Duty plan: ${plan.label} (${plan.reason}) scan=${plan.scanWindowMs}/${plan.scanIntervalMs}ms")
    }

    /**
     * Eco mode scans in windows; Balanced and Emergency scan continuously.
     * Gating is skipped while a link is active so an established transfer is
     * never cut off to save power.
     */
    private fun scheduleScanGate(plan: DutyPlanInfo) {
        scanGateJob?.cancel()
        scanGateJob = null
        if (plan.mode != 0 || activePeers.isNotEmpty()) {
            if (!scanActive) startScanning()
            return
        }
        scanGateJob = serviceScope.launch {
            while (isActive) {
                if (activePeers.isNotEmpty()) {
                    if (!scanActive) startScanning()
                    delay(5_000L)
                    continue
                }
                startScanning()
                delay(plan.scanWindowMs.toLong().coerceAtLeast(1_000L))
                stopScanning()
                val rest = (plan.scanIntervalMs - plan.scanWindowMs)
                    .coerceAtLeast(1_000)
                delay(rest.toLong())
            }
        }
    }

    /** Send a minimal presence echo to a connected node. */
    fun pingNode(node: LiveNode): Boolean {
        val addr = node.address.ifEmpty {
            addressPeer.entries
                .firstOrNull { it.value.peerEd.contentEquals(node.peerEd) }
                ?.key
                ?: return false
        }
        if (!activePeers.containsKey(addr)) return false
        sendPresenceBeaconToPeer(addr)
        return true
    }

    /** Drop a peer from the local routing tables and close its link. */
    fun isolateNode(node: LiveNode) {
        val addr = node.address.ifEmpty {
            addressPeer.entries
                .firstOrNull { it.value.peerEd.contentEquals(node.peerEd) }
                ?.key
                ?: return
        }
        cleanupPeer(addr)
        refreshNodes()
    }

    /** Our own Ed25519 public key. */
    fun ourPublicKey(): ByteArray = meshNode?.ourPublicKey() ?: ByteArray(32)

    // =========================================================================
    //  PROVISIONING
    // =========================================================================

    /**
     * Rebuild the provisioning panel state from the Rust store.
     *
     * Safe to call at any time; it only reads local state and never touches
     * the radio.
     */
    fun refreshProvisioning() {
        publishProvisioningState()
    }

    /**
     * Broadcast this device's provisioning invite to every connected peer.
     *
     * Only meaningful while the device has never been enrolled: the invite
     * advertises the keys generated on first boot so an enrolling phone can
     * seal a grant to them.
     */
    fun broadcastProvisionInvite(): Boolean {
        val node = meshNode ?: return false
        if (node.getEnrollment() != null) {
            Log.i(TAG, "Already enrolled — not advertising an invite")
            return false
        }
        val frames = node.composeProvisionInvite(localNickname, System.currentTimeMillis())
        if (frames.isEmpty()) return false

        var sent = 0
        for (session in activePeers.values) {
            frames.forEach { frags -> frags.forEach { session.outboundQueue.trySend(it) } }
            sent++
        }
        Log.i(TAG, "Broadcast provisioning invite to $sent peer(s)")
        return sent > 0
    }

    /**
     * Issue a sealed grant for a discovered node.
     *
     * The card flips to "grant sent" immediately and the background worker
     * rolls it back to amber if the node never acknowledges it.
     */
    fun issueProvisionGrant(
        invite: ProvisionInviteInfo,
        roleFlags: Int,
        ttlSecs: Int,
        storageBytes: Int,
        validSecs: Int
    ): Boolean {
        val node = meshNode ?: return false
        val enrollment = node.getEnrollment()
        if (enrollment == null || !enrollment.networkId.contentEquals(node.ownNetworkId())) {
            Log.w(TAG, "No administered network — create one before enrolling nodes")
            return false
        }
        val now = System.currentTimeMillis()
        val frames = node.issueProvisionGrant(
            invite.peerEd,
            invite.peerX,
            roleFlags,
            ttlSecs,
            storageBytes,
            validSecs,
            now
        )
        if (frames.isEmpty()) {
            Log.w(TAG, "Failed to seal a grant for ${hexKey(invite.peerEd)}")
            return false
        }

        val key = hexKey(invite.peerEd)
        val deadline = now + PROVISION_ACK_TIMEOUT_MS
        pendingGrants[key] = PendingGrant(
            peerEd = invite.peerEd,
            peerX = invite.peerX,
            issuedAtMs = now,
            deadlineMs = deadline,
            roleFlags = roleFlags,
            ttlSecs = ttlSecs,
            storageBytes = storageBytes
        )
        publishProvisioningState()

        // The grant is sealed to the node's own X25519 key, so only the node
        // can open it. Prefer the peer we know by identity; fall back to every
        // link when the presence beacon has not arrived yet.
        val target = addressForPeerEd(invite.peerEd)
        val sessions = if (target != null) {
            listOfNotNull(activePeers[target])
        } else {
            activePeers.values.toList()
        }
        sessions.forEach { session ->
            frames.forEach { frags -> frags.forEach { session.outboundQueue.trySend(it) } }
        }
        Log.i(TAG, "Issued provisioning grant to ${hexKey(invite.peerEd)}")

        // Background worker: roll back to amber when the node stays silent.
        serviceScope.launch {
            delay(PROVISION_ACK_TIMEOUT_MS)
            val current = pendingGrants[key]
            if (current != null && current.deadlineMs == deadline) {
                pendingGrants.remove(key)
                Log.w(TAG, "Provisioning grant to ${hexKey(invite.peerEd)} timed out")
                publishProvisioningState()
            }
        }
        return true
    }

    /** Revoke this device's own enrollment and go back to "unconfigured". */
    fun revokeOwnEnrollment(): Boolean {
        val node = meshNode ?: return false
        val ok = node.clearEnrollment()
        if (ok) {
            Log.i(TAG, "Own enrollment revoked")
            publishProvisioningState()
        }
        return ok
    }

    /** Pull provisioning events out of Rust and fold them into the UI state. */
    private fun drainProvisionEvents() {
        val node = meshNode ?: return
        val events = node.takeProvisionEvents()
        if (events.isEmpty()) return

        var changed = false
        for (event in events) {
            when (event) {
                is ProvisionEvent.Invite -> {
                    provisionInvites[hexKey(event.invite.peerEd)] = event.invite
                    changed = true
                }
                is ProvisionEvent.Ack -> {
                    val key = hexKey(event.nodeEd)
                    if (pendingGrants.remove(key) != null) {
                        Log.i(TAG, "Provisioning acknowledged by ${key.take(12)}…")
                    }
                    changed = true
                }
                is ProvisionEvent.Enrolled -> {
                    Log.i(TAG, "Enrolled into network ${hexKey(event.enrollment.networkId).take(12)}…")
                    changed = true
                }
            }
        }
        if (changed) {
            publishProvisioningState()
            // The ack may have written a new peer (with trust level 3), so
            // rebuild the node feed to pick up its nickname.
            refreshNodes()
        }
    }

    private fun publishProvisioningState() {
        val node = meshNode
        provisioningState.value = ProvisioningState(
            enrollment = node?.getEnrollment(),
            ownEd = node?.ourPublicKey() ?: ByteArray(0),
            ownFactoryTag = node?.factoryTag() ?: ByteArray(8),
            authorityNetworkId = node?.ownNetworkId() ?: ByteArray(16),
            invites = provisionInvites.values.toList(),
            provisioned = node?.getProvisionedPeers() ?: emptyList(),
            pending = pendingGrants.values.toList()
        )
    }

    /**
     * Create this device's own network and become its root member.
     *
     * The network is named after this device's key, so every node it enrolls
     * is recognisable as belonging to it and to nobody else.
     */
    fun createNetwork(): Boolean {
        val node = meshNode ?: return false
        val ok = node.createNetwork(
            MeshRole.ALL,
            ROOT_NETWORK_TTL_SECS,
            ROOT_NETWORK_STORAGE_BYTES,
            System.currentTimeMillis()
        )
        if (ok) {
            Log.i(TAG, "Created authority network")
            publishProvisioningState()
        }
        return ok
    }

    /** Send our invite to a peer that just came up, if we are unconfigured. */
    private fun sendProvisionInviteToPeer(addr: String) {
        val session = activePeers[addr] ?: return
        val node = meshNode ?: return
        if (node.getEnrollment() != null) return
        val frames = node.composeProvisionInvite(localNickname, System.currentTimeMillis())
        if (frames.isEmpty()) return
        frames.forEach { frags -> frags.forEach { session.outboundQueue.trySend(it) } }
        Log.i(TAG, "[$addr] Advertised provisioning invite")
    }

    private fun addressForPeerEd(peerEd: ByteArray): String? =
        addressPeer.entries.firstOrNull {
            activePeers.containsKey(it.key) && it.value.peerEd.contentEquals(peerEd)
        }?.key

    private fun hexKey(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    /** Compute the safety number between us and a peer. */
    fun computeSafetyNumber(peerEd: ByteArray): ByteArray {
        val node = meshNode ?: return ByteArray(8)
        return node.computeSafetyNumber(node.ourPublicKey(), peerEd)
    }

    /** Upgrade a peer from TOFU (1) to verified (2). */
    fun verifyPeer(peer: PeerInfo) {
        meshNode?.upsertPeer(
            peer.peerEd,
            peer.peerX,
            peer.nickname,
            2,
            System.currentTimeMillis()
        )
        Log.i(TAG, "Peer ${peer.nickname} marked as verified")
        refreshNodes()
    }

    /** Drop a peer back to TOFU (1) after a key change or lost verification. */
    fun revokePeer(peer: PeerInfo) {
        meshNode?.upsertPeer(
            peer.peerEd,
            peer.peerX,
            peer.nickname,
            1,
            System.currentTimeMillis()
        )
        Log.i(TAG, "Peer ${peer.nickname} verification revoked")
        refreshNodes()
    }

    /** Export the Ed25519/X25519 seeds for an offline backup. */
    fun loadIdentitySeeds(): Pair<ByteArray, ByteArray>? {
        KeystoreHelper.getInstance(this).unwrapIdentitySeeds()?.let { return it }
        return meshNode?.loadIdentitySeeds()
    }

    /**
     * Open the native node with identity seeds protected by Android Keystore.
     *
     * On first run the seeds are generated in Kotlin and wrapped before the
     * database is created. A pre-encryption database is migrated by Rust and
     * exports its legacy identity once so it can be wrapped before the legacy
     * columns are cleared. If an identity row already exists but protected
     * storage is empty, the open fails closed instead of silently replacing
     * the user's identity.
     */
    private fun openNode(
        dbKey: ByteArray,
        restoredSeeds: Pair<ByteArray, ByteArray>? = null,
        allowGenerateFreshIdentity: Boolean = true
    ): MeshNodeWrapper {
        val keystore = KeystoreHelper.getInstance(this)

        if (restoredSeeds != null) {
            keystore.wrapAndStoreIdentitySeeds(restoredSeeds.first, restoredSeeds.second)
            return MeshNodeWrapper.init(
                this,
                listener!!,
                restoredSeeds = restoredSeeds,
                dbKey = dbKey
            )
        }

        val stored = keystore.unwrapIdentitySeeds()
        if (stored != null) {
            try {
                val wrapper = MeshNodeWrapper.init(
                    this,
                    listener!!,
                    restoredSeeds = stored,
                    dbKey = dbKey
                )
                // A previous migration may have been interrupted before the
                // legacy columns were cleared; the encrypted database is still
                // the right place to finish that cleanup.
                wrapper.clearLegacyIdentity()
                return wrapper
            } finally {
                stored.first.fill(0)
                stored.second.fill(0)
            }
        }

        val dbFile = getDatabasePath("mesh_relay.db")
        if (!dbFile.exists() || dbFile.length() == 0L) {
            if (!allowGenerateFreshIdentity) {
                throw IllegalStateException(
                    "Restored identity seeds are missing; refusing to generate a replacement identity"
                )
            }
            // Fresh install: generate before opening so the seeds are durable
            // in Keystore even if the process dies immediately afterwards.
            val generated = keystore.generateAndWrapIdentitySeeds()
            try {
                return MeshNodeWrapper.init(
                    this,
                    listener!!,
                    restoredSeeds = generated,
                    dbKey = dbKey
                )
            } finally {
                generated.first.fill(0)
                generated.second.fill(0)
            }
        }

        // Existing database without wrapped seeds: Rust only succeeds here when
        // it migrated legacy seeds out of the old plaintext schema. Capture and
        // protect them before clearing the legacy columns.
        val wrapper = MeshNodeWrapper.init(this, listener!!, dbKey = dbKey)
        try {
            val legacy = wrapper.loadIdentitySeeds()
                ?: throw IllegalStateException(
                    "Identity seeds are missing from protected storage; refusing to replace the identity"
                )
            try {
                keystore.wrapAndStoreIdentitySeeds(legacy.first, legacy.second)
                wrapper.clearLegacyIdentity()
            } finally {
                legacy.first.fill(0)
                legacy.second.fill(0)
            }
            return wrapper
        } catch (t: Throwable) {
            wrapper.shutdown()
            throw t
        }
    }

    /**
     * Rotate the local identity: tear the node down, delete the on-device
     * database (identity seeds, peers, trust, queued bundles) and rebuild a
     * fresh node.
     */
    fun resetIdentity(): Boolean {
        if (!teardownForIdentityChange()) return false
        Log.w(TAG, "Rotating identity - wiping local database")
        val ok = startRebuiltNode(null)
        if (ok) Log.i(TAG, "Identity rotated; new fingerprint generated")
        return ok
    }

    /**
     * Restore a previously exported Ed25519/X25519 seed pair. Mirrors
     * [resetIdentity]: tears the node down, wipes the local database so no
     * peers, trust state, or queued bundles from the replaced identity remain,
     * then opens a fresh node persisted with the supplied seeds.
     *
     * An existing identity is never replaced silently: callers must first
     * verify the derived fingerprint with the user and pass
     * [confirmedReplace] = true.
     */
    fun restoreIdentity(
        edSeed: ByteArray,
        xSeed: ByteArray,
        confirmedReplace: Boolean = false
    ): Boolean {
        if (!confirmedReplace) {
            Log.w(TAG, "Identity restore refused: explicit overwrite confirmation required")
            return false
        }
        if (edSeed.size != 32 || xSeed.size != 32) return false
        val tracker = IdentityRestoreTracker(PrefsIdentityRestoreStorage(this))
        if (runCatching { tracker.markBeforeWipe() }.isFailure) {
            Log.e(TAG, "Could not persist identity restore journal; refusing to wipe")
            return false
        }
        if (!teardownForIdentityChange(tracker)) return false
        Log.w(TAG, "Restoring identity - wiping local database")
        val ok = startRebuiltNode(edSeed to xSeed)
        if (!ok) {
            Log.e(
                TAG,
                "Identity restore rebuild failed; recovery state remains " +
                    (runCatching { tracker.current()?.stage?.wire }.getOrNull() ?: "unknown")
            )
            return false
        }
        if (runCatching { tracker.markRestored() }.isFailure) {
            Log.e(TAG, "Identity restored but durable completion state could not be updated")
            return false
        }
        Log.i(TAG, "Identity restored from recovery code")
        return true
    }

    /**
     * Complete a process-death-interrupted identity restore whose journal is at
     * RESTORED. Opens the already-wrapped restored identity without ever
     * generating a fresh replacement identity. Returns false when the caller
     * must instead retry with the recovery code.
     */
    fun finishInterruptedIdentityRestore(): Boolean {
        val tracker = IdentityRestoreTracker(PrefsIdentityRestoreStorage(this))
        val loadResult = tracker.currentOrCorrupt()
        return when (loadResult) {
            is JournalLoadResult.Absent -> {
                // No interrupted identity restore to resume.
                true
            }
            is JournalLoadResult.Corrupt -> {
                Log.e(TAG, "Corrupted identity restore journal: ${loadResult.reason}; cannot auto-continue")
                false
            }
            is JournalLoadResult.Valid -> {
                val progress = loadResult.value
                if (progress.stage != IdentityRestoreStage.RESTORED) {
                    Log.w(
                        TAG,
                        "Cannot auto-continue identity restore at stage ${progress.stage.wire}; " +
                            "recovery code retry required"
                    )
                    false
                } else {
                    if (meshNode != null) true
                    else try {
                        val keystore = KeystoreHelper.getInstance(this)
                        val dbKey = keystore.unwrapDbKey()
                            ?: throw IllegalStateException("Database key is missing after identity restore")
                        try {
                            meshNode = openNode(dbKey, allowGenerateFreshIdentity = false)
                        } finally {
                            dbKey.fill(0)
                        }
                        setupGattServer()
                        startAdvertising()
                        startScanning()
                        startBackgroundLoops()
                        restoreMessages()
                        refreshNodes()
                        publishProvisioningState()
                        true
                    } catch (t: Throwable) {
                        Log.e(TAG, "Could not resume restored identity without recovery code", t)
                        try { meshNode?.shutdown() } catch (_: Throwable) {}
                        meshNode = null
                        false
                    }
                }
            }
            else -> {
                // Exhaustiveness for sealed interface.
                false
            }
        }
    }

    private fun teardownForIdentityChange(
        tracker: IdentityRestoreTracker? = null
    ): Boolean {
        val node = meshNode

        try { scanner?.stopScan(scanCallback) } catch (_: Throwable) {}
        try { advertiser?.stopAdvertising(advertiseCallback) } catch (_: Throwable) {}
        advertiseActive = false
        try {
            activePeers.keys.toList().forEach { cleanupPeer(it) }
        } catch (_: Throwable) {}
        try { gattServer?.close() } catch (_: Throwable) {}
        scanner = null
        advertiser = null
        gattServer = null
        txCharacteristic = null

        try { node?.shutdown() } catch (_: Throwable) {}
        meshNode = null
        addressPeer.clear()
        addressRssi.clear()
        addressAdvToken.clear()
        tieBreakCooldownUntil.clear()
        pendingOutgoing.clear()
        lastScanResultMs = 0L
        uiMessages.clear()
        messagesState.value = emptyList()
        nodesState.value = emptyList()
        peersInfoState.value = emptyList()
        identityState.value = ByteArray(0)
        provisionInvites.clear()
        pendingGrants.clear()
        provisioningState.value = ProvisioningState()

        if (tracker != null) {
            if (runCatching { tracker.markWiping() }.isFailure) {
                Log.e(TAG, "Could not persist wiping stage; prior journal state remains")
            }
        }
        val wiped = IdentityChangeWipe.wipe(this)
        if (!wiped) {
            Log.e(TAG, "Identity-change wipe left local files behind; refusing to continue")
            return false
        }
        if (tracker != null) {
            if (runCatching { tracker.markRebuilding() }.isFailure) {
                Log.e(TAG, "Could not persist rebuilding stage; recovery will restart earlier")
            }
        }
        return true
    }

    private fun startRebuiltNode(restoredSeeds: Pair<ByteArray, ByteArray>?): Boolean {
        return try {
            val keystore = KeystoreHelper.getInstance(this)
            val dbKey = keystore.unwrapDbKey() ?: keystore.generateAndWrapDbKey().also { Log.i(TAG, "Generated new database encryption key after identity change") }
            try {
                // Restore supplies its own seeds; reset generates a fresh
                // identity wrapped in Keystore before the database is created.
                meshNode = openNode(dbKey, restoredSeeds)
            } finally {
                dbKey.fill(0)
            }
            setupGattServer()
            startAdvertising()
            startScanning()
            startBackgroundLoops()
            restoreMessages()
            refreshNodes()
            publishProvisioningState()
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Identity change failed", t)
            try { meshNode?.shutdown() } catch (_: Throwable) {}
            meshNode = null
            false
        }
    }

    private fun cleanupPeer(addr: String) {
        pendingOutgoing.remove(addr)
        addressPeer.remove(addr)
        addressAdvToken.remove(addr)
        addressRssi.remove(addr)
        val session = activePeers.remove(addr) ?: return
        session.writerJob?.cancel()
        session.outboundQueue.close()
        session.gattClient?.close()
        meshNode?.onPeerDisconnected(addr)
        refreshNodes()
        refreshTelemetry()
    }

    /** Close a duplicate link and forget its local link state. */
    private fun dropPeerLink(addr: String) {
        val session = activePeers[addr] ?: return
        try {
            if (session.role == LinkRole.PERIPHERAL) {
                gattServer?.cancelConnection(session.device)
            } else {
                session.gattClient?.disconnect()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to close duplicate link $addr", t)
        }
        cleanupPeer(addr)
    }

    /**
     * Keep one link per authenticated peer identity. Signed presence beacons
     * reveal the peer's Ed25519 key on each link; if two random addresses map
     * to the same key (for example across an advertising-epoch rotation),
     * prefer a central link and then the older established session.
     */
    private fun reconcileIdentityLinks(addr: String, peerEd: ByteArray) {
        val candidates = activePeers.keys.filter { other ->
            other == addr ||
                addressPeer[other]?.peerEd?.contentEquals(peerEd) == true
        }
        if (candidates.size <= 1) return
        val winner = candidates.minWithOrNull(
            compareBy<String> { activePeers[it]?.role != LinkRole.CENTRAL }
                .thenBy { activePeers[it]?.connectedAtMs ?: Long.MAX_VALUE }
                .thenBy { it }
        ) ?: return
        for (loser in candidates) {
            if (loser == winner) continue
            Log.i(
                TAG,
                "Dropping duplicate link $loser for authenticated peer " +
                    "${hexKey(peerEd).take(12)} (kept $winner)"
            )
            dropPeerLink(loser)
        }
    }

    private fun startMaintenanceLoop() {
        serviceScope.launch {
            while (isActive) {
                delay(15 * 60 * 1000L)
                val evicted = meshNode?.tickGc() ?: 0
                Log.i(TAG, "DTN GC evicted $evicted expired bundles")
                drainDelivered()
            }
        }
    }

    /** Periodically re-send our Bloom summary so peers can pull missing bundles. */
    private fun startSyncLoop() {
        serviceScope.launch {
            while (isActive) {
                delay(30_000L)
                for (addr in activePeers.keys.toList()) {
                    val session = activePeers[addr] ?: continue
                    val frames = meshNode?.onPeerConnected(addr, session.usableMtu) ?: continue
                    frames.forEach { frags ->
                        frags.forEach { session.outboundQueue.trySend(it) }
                    }
                }
                drainDelivered()
                refreshNodes()
            }
        }
    }

    /** Periodically broadcast presence beacons to all connected peers. */
    private fun startPresenceBeaconLoop() {
        serviceScope.launch {
            while (isActive) {
                delay(PRESENCE_BEACON_INTERVAL_MS)
                val nowMs = System.currentTimeMillis()
                val beaconFrames = meshNode?.composePresenceBeacon(localNickname, nowMs)
                    ?: emptyList()
                if (beaconFrames.isNotEmpty()) {
                    Log.d(TAG, "Broadcasting presence beacon to ${activePeers.size} peers")
                    for (session in activePeers.values) {
                        beaconFrames.forEach { frags ->
                            frags.forEach { session.outboundQueue.trySend(it) }
                        }
                    }
                }
            }
        }
    }

    /** Send a presence beacon immediately after a connection is established. */
    private fun sendPresenceBeaconToPeer(addr: String) {
        val session = activePeers[addr] ?: return
        val nowMs = System.currentTimeMillis()
        val beaconFrames = meshNode?.composePresenceBeacon(localNickname, nowMs) ?: emptyList()
        beaconFrames.forEach { frags ->
            frags.forEach { session.outboundQueue.trySend(it) }
        }
        // An unconfigured node announces itself so an enrolling phone can pick
        // it up. An enrolled node stays quiet.
        sendProvisionInviteToPeer(addr)
        refreshNodes()
    }

    /** Parse presence beacons, then route the raw frame through Rust. */
    private fun processIncomingBytes(addr: String, data: ByteArray) {
        if (data.size > 2 && (data[2].toInt() and 0xFF) == PACKET_TYPE_PRESENCE) {
            val beaconInfo = meshNode?.parsePresenceBeacon(data)
            val ourEd = meshNode?.ourPublicKey()
            // A self-beacon is never a peer. Older builds stored and relayed
            // these, which is how this device's own identity appeared in the
            // node list and why mirrors showed duplicate beacon bundles.
            if (beaconInfo != null &&
                (ourEd == null || !beaconInfo.peerEd.contentEquals(ourEd))
            ) {
                addressPeer[addr] = beaconInfo
                Log.i(
                    TAG,
                    "Discovered peer via presence beacon: ${beaconInfo.nickname} " +
                        "(${beaconInfo.peerEd.joinToString("") { "%02x".format(it) }})"
                )
                meshNode?.upsertPeer(
                    beaconInfo.peerEd,
                    beaconInfo.peerX,
                    beaconInfo.nickname,
                    1, // TOFU until QR verification
                    beaconInfo.timestampMs
                )
                reconcileIdentityLinks(addr, beaconInfo.peerEd)
                refreshNodes()
            }
        }

        val outFrames = meshNode?.onBytesReceived(addr, data) ?: emptyList()
        outFrames.forEach { frags ->
            frags.forEach { activePeers[addr]?.outboundQueue?.trySend(it) }
        }
        drainDelivered()
        drainProvisionEvents()
    }

    /** Poll Rust for delivered messages and receipts, then dispatch them. */
    private fun drainDelivered() {
        val messages = meshNode?.takeDelivered() ?: return
        for (msg in messages) {
            val isReceipt = msg.isReceipt
            if (isReceipt) {
                val ackFor = msg.body
                Log.i(TAG, "Delivery receipt for ${ackFor.joinToString("") { "%02x".format(it) }}")
                // Mark matching outgoing message as confirmed.
                val idx = uiMessages.indexOfLast {
                    it.isOutgoing && it.id == ackFor.joinToString("") { "%02x".format(it) }
                }
                if (idx >= 0) {
                    uiMessages[idx] = uiMessages[idx].copy(confirmed = true)
                    messagesState.value = uiMessages.toList()
                }
                listener?.onDeliveryConfirmed(ackFor)
            } else {
                val body = String(msg.body, Charsets.UTF_8)
                Log.i(TAG, "Delivered message from ${msg.senderEd.joinToString("") { "%02x".format(it) }.take(16)}… len=${body.length}")
                val message = UiMessage(
                    id = msg.packetId.joinToString("") { "%02x".format(it) },
                    senderEd = msg.senderEd,
                    body = body,
                    isOutgoing = false,
                    confirmed = true,
                    timestampMs = System.currentTimeMillis()
                )
                if (!acceptIncomingProfile(message)) continue
                uiMessages.add(message)
                messagesState.value = uiMessages.toList()
                // Group-create/group-chat envelopes belong to a group
                // conversation, not the personal thread. Recreate the group
                // (and route any inner body into it) before notifications.
                routeGroupCreate(message)
                routeGroupChat(message)
                // Materialise any shared peer avatar so contact info and chat
                // headers can show it even when the UI is not in the foreground.
                routeProfileAvatar(message)
                listener?.onMessageReceived(msg.packetId, msg.senderEd, body)
                incomingMessageListener?.invoke(message)
                if (incomingNotificationFilter?.invoke(message) != true) {
                    postMessageNotification(message)
                }
            }
        }
        refreshNodes()
        refreshTelemetry()
    }

    /**
     * Route an incoming group-chat envelope into the local group store so the
     * member side sees the same group the admin created. The transport fans
     * group messages out over direct links, so the envelope carries the group
     * id, name and member list; we only accept it when this device is a member
     * (or it is the open mesh broadcast group).
     */
    /**
     * Create a locally unknown group on this device if the envelope names us
     * as a member. Returns true when the group exists after this call (either
     * newly added or already present) and the envelope is addressed to us.
     */
    private fun ensureGroupFromEnvelope(
        groupId: String,
        groupName: String,
        members: List<String>,
        source: String
    ): Boolean {
        if (groupId.isBlank()) return false
        val ourEd = meshNode?.ourPublicKey() ?: return false
        val ourHex = ourEd.joinToString("") { "%02x".format(it) }
        val isBroadcast = groupId == mesh.ui.lattice.LatticeGroupStore.DEFAULT_GROUP_ID
        if (!isBroadcast && members.none { it.equals(ourHex, true) }) {
            Log.i(TAG, "Ignoring $source $groupId: this device is not a member")
            return false
        }
        val store = mesh.ui.lattice.LatticeGroupStore(this)
        val groups = store.loadGroups().toMutableList()
        if (groups.none { it.id == groupId }) {
            // The app's convention is "memberKeys = the other members, not me";
            // the member count adds this device separately. Drop our own key so
            // the member side matches the admin side instead of double-counting.
            val others = members.filterNot { it.equals(ourHex, true) }
            groups += mesh.ui.lattice.LatticeGroup(
                id = groupId,
                name = groupName.ifBlank { "Group" },
                memberKeys = others,
                createdAtMs = System.currentTimeMillis()
            )
            store.saveGroups(groups)
            Log.i(TAG, "Auto-created group $groupId ($groupName) from an incoming $source")
        }
        return true
    }

    /**
     * A newly created group announced by an admin. Show it on this member's
     * device right away instead of waiting for the first group message.
     */
    private fun routeGroupCreate(message: UiMessage) {
        val content = mesh.ui.lattice.LatticePayload.decode(message.body)
        val create =
            content as? mesh.ui.lattice.LatticePayload.Content.GroupCreate ?: return
        if (ensureGroupFromEnvelope(create.groupId, create.groupName, create.members, "group creation")) {
            groupInboxState.value++
        }
    }

    private fun routeGroupChat(message: UiMessage) {
        val content = mesh.ui.lattice.LatticePayload.decode(message.body)
        val group = content as? mesh.ui.lattice.LatticePayload.Content.GroupChat ?: return
        if (group.groupId.isBlank() || group.body.isBlank()) return
        if (!ensureGroupFromEnvelope(group.groupId, group.groupName, group.members, "chat")) return
        val store = mesh.ui.lattice.LatticeGroupStore(this)
        val stored = store.loadMessages().toMutableList()
        if (stored.none { it.id == message.id }) {
            stored += mesh.ui.lattice.LatticeGroupMessage(
                id = message.id,
                groupId = group.groupId,
                body = group.body,
                isOutgoing = false,
                confirmed = true,
                timestampMs = message.timestampMs,
                senderKey = message.senderEd.joinToString("") { "%02x".format(it) },
                senderName = group.senderName
            )
            store.saveMessages(stored)
        }
        groupInboxState.value++
    }

    /**
     * Verify and rate-limit profile control envelopes before they are shown.
     *
     * Signed profiles must carry a positive monotonic revision and a valid
     * Ed25519 signature by the sender's identity key. Once a signed revision
     * is accepted, unsigned profiles and revisions that are not strictly newer
     * are ignored. Unsigned legacy profiles are still accepted while no signed
     * revision is stored, keeping v2.4.0 peers compatible.
     */
    @Synchronized
    private fun acceptIncomingProfile(message: UiMessage): Boolean {
        val profile = mesh.ui.lattice.LatticePayload.decode(message.body)
            as? mesh.ui.lattice.LatticePayload.Content.Profile ?: return true
        val senderEd = message.senderEd
        if (senderEd.size != 32) return false
        val senderHex = senderEd.joinToString("") { "%02x".format(it) }
        val store = mesh.ui.lattice.LatticePeerProfileStore(this)
        val accepted = store.acceptedProfile(senderHex)
        if (!profile.isSigned) {
            if (accepted != null) {
                Log.w(
                    TAG,
                    "Ignoring unsigned profile from ${senderHex.take(12)}…: " +
                        "signed revision ${accepted.revision} already stored"
                )
                return false
            }
            return true
        }
        if (profile.revision <= 0L || profile.signature == null) {
            Log.w(TAG, "Ignoring malformed signed profile from ${senderHex.take(12)}…")
            return false
        }
        if (accepted != null && profile.revision <= accepted.revision) {
            Log.w(
                TAG,
                "Ignoring profile revision ${profile.revision} <= ${accepted.revision} " +
                    "from ${senderHex.take(12)}…"
            )
            return false
        }
        val photoBytes = mesh.ui.lattice.LatticeProfileSigning.decodePhoto(profile.photoBase64)
            ?: return false
        val signature = mesh.ui.lattice.LatticeProfileSigning.decodeSignature(profile.signature)
            ?: return false
        val node = meshNode ?: return false
        if (!node.verifyProfile(
                senderEd,
                profile.revision,
                profile.displayName,
                profile.about,
                photoBytes,
                signature
            )
        ) {
            Log.w(
                TAG,
                "Rejected profile signature for revision ${profile.revision} " +
                    "from ${senderHex.take(12)}…"
            )
            return false
        }
        val contentDigest = mesh.ui.lattice.LatticeProfileSigning.profileContentDigest(
            profile.revision,
            profile.displayName,
            profile.about,
            profile.photoBase64
        ) ?: return false
        if (!store.recordAcceptedProfile(
                senderHex,
                profile.revision,
                profile.signature,
                contentDigest
            )
        ) {
            Log.e(TAG, "Failed to persist accepted profile revision ${profile.revision}")
            return false
        }
        Log.i(TAG, "Accepted signed profile revision ${profile.revision} from ${senderHex.take(12)}…")
        return true
    }

    /**
     * Persist a peer's shared avatar (carried inside an already accepted
     * profile envelope) so the UI can show it in contact info and chat
     * headers. Runs in the service so a photo still arrives when the
     * conversation UI is not in the foreground.
     */
    private fun routeProfileAvatar(message: UiMessage) {
        val content = mesh.ui.lattice.LatticePayload.decode(message.body)
        val profile = content as? mesh.ui.lattice.LatticePayload.Content.Profile ?: return
        val photo = profile.photoBase64 ?: return
        if (photo.isBlank()) return
        val senderHex = message.senderEd.joinToString("") { "%02x".format(it) }
        val store = mesh.ui.lattice.LatticePeerProfileStore(this)
        val path = store.saveAvatar(senderHex, photo)
        if (path != null) {
            Log.i(TAG, "Stored peer avatar for $senderHex")
            peerAvatarState.value++
        }
    }

    private fun extractNonce(payload: ByteArray): Long {
        if (payload.size < 4) return 0L
        val offset = payload.size - 4
        return ByteBuffer.wrap(payload, offset, 4)
            .order(ByteOrder.BIG_ENDIAN)
            .int
            .toLong() and 0xFFFFFFFFL
    }

    /**
     * Lexicographic comparison of the 12-byte ephemeral advertised tokens.
     * Both nodes compare the same token pair, so they never disagree about
     * which side dials unless the tokens are identical.
     */
    private fun compareAdvertisements(local: ByteArray, peer: ByteArray): Int {
        val shared = minOf(local.size, peer.size)
        for (i in 0 until shared) {
            val a = local[i].toInt() and 0xFF
            val b = peer[i].toInt() and 0xFF
            if (a != b) return a - b
        }
        return local.size - peer.size
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
            acquire(10 * 60 * 60 * 1000L) // 10 hours max
        }
        Log.i(TAG, "WakeLock acquired")
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        Log.i(TAG, "WakeLock released")
    }

    /** Periodically restart advertising/scanning to recover from Doze. */
    private fun startBleRestartLoop() {
        serviceScope.launch {
            while (isActive) {
                delay(BLE_RESTART_INTERVAL_MS)
                // Only recover a radio that is actually down. Bouncing a
                // healthy advertiser allocates a new random BLE address, which
                // invalidates the address a peer is currently dialing (this was
                // the cause of the once-a-minute connect/fail cycle).
                if (!advertiseActive) {
                    Log.i(TAG, "BLE liveness: advertiser down, restarting")
                    startAdvertising()
                }
                // In Eco mode the scan gate owns the schedule; restarting the
                // scan here would defeat the duty cycle.
                if (!scanActive && (appliedDutyMode != 0 || activePeers.isNotEmpty())) {
                    Log.i(TAG, "BLE liveness: scanner down, restarting")
                    startScanning()
                }
            }
        }
    }

    private fun ensureMessageChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(MESSAGE_CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            MESSAGE_CHANNEL_ID,
            "Lattice messages",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "New messages received over the offline mesh"
            enableLights(true)
        }
        manager.createNotificationChannel(channel)
    }

    private fun notificationIconRes(): Int =
        if (mesh.ui.lattice.LatticeThemePrefs.resolveDark(
                this,
                mesh.ui.lattice.LatticeThemePrefs.loadMode(this)
            )
        ) {
            mesh.app.R.drawable.ic_notification_dark
        } else {
            mesh.app.R.drawable.ic_notification_light
        }

    private fun postMessageNotification(message: UiMessage) {
        val content = mesh.ui.lattice.LatticePayload.decode(message.body)
        val group = content as? mesh.ui.lattice.LatticePayload.Content.GroupChat
        val body = if (group != null) {
            mesh.ui.lattice.LatticePayload.activityPreview(group.body)
                ?: "Group message"
        } else {
            mesh.ui.lattice.LatticePayload.activityPreview(message.body) ?: return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        ensureMessageChannel()
        val senderName = addressPeer.values.firstOrNull {
            it.peerEd.contentEquals(message.senderEd)
        }?.nickname ?: "Lattice peer"
        val title = if (group != null) {
            group.groupName.ifBlank { senderName }
        } else {
            senderName
        }
        val intent = Intent(this, MeshDiagnosticActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            if (group != null) {
                putExtra(EXTRA_OPEN_GROUP_ID, group.groupId)
            } else {
                putExtra(EXTRA_OPEN_PEER_HEX, message.senderEd.joinToString("") { "%02x".format(it) })
            }
            putExtra(EXTRA_OPEN_MESSAGE_ID, message.id)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            this,
            message.id.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val iconRes = notificationIconRes()
        val notification = NotificationCompat.Builder(this, MESSAGE_CHANNEL_ID)
            .setSmallIcon(iconRes)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(pending)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        runCatching {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(message.id.hashCode(), notification)
        }
    }

    /** Called when the user opens the thread a message notification pointed to. */
    fun dismissMessageNotification(messageId: String) {
        runCatching {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .cancel(messageId.hashCode())
        }
    }

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Lattice - offline messaging",
                NotificationManager.IMPORTANCE_LOW
            )
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
        val intent = Intent(this, MeshDiagnosticActivity::class.java)
        val pi = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Lattice - offline messaging")
            .setContentText("Offline mesh running")
            .setSmallIcon(mesh.app.R.drawable.lattice_mark)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}
