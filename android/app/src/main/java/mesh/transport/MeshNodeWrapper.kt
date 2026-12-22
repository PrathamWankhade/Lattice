package mesh.transport

import android.content.Context
import android.util.Log
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.job

private const val TAG = "MeshNodeWrapper"

/** Result of parsing a presence beacon. */
data class PresenceBeaconInfo(
    val peerEd: ByteArray,
    val peerX: ByteArray,
    val nickname: String,
    val timestampMs: Long
)

/** A known peer from the local database. */
data class PeerInfo(
    val peerEd: ByteArray,
    val peerX: ByteArray,
    val nickname: String,
    val trustLevel: Int,
    val lastSeenAt: Long
)

/** A message delivered to this device (text message or receipt). */
data class DeliveredMessage(
    val packetId: ByteArray,
    val senderEd: ByteArray,
    val body: ByteArray,
    val isReceipt: Boolean
)

/** One persisted conversation message, used to rebuild threads on startup. */
data class StoredMessageInfo(
    val msgId: ByteArray,
    val senderEd: ByteArray,
    val peerEd: ByteArray,
    val body: String,
    val isOutgoing: Boolean,
    val confirmed: Boolean,
    val timestampMs: Long
)

/** Encoded SQLCipher snapshot plus its message count. */
data class SnapshotExportInfo(
    val bytes: ByteArray,
    val messageCount: Int
)

/**
 * A factory-fresh node advertising the keys it generated on first boot.
 *
 * The signature proves the advertiser holds the private key. It does not prove
 * *who* the advertiser is — the operator confirms that out of band by matching
 * the factory tag and node key shown on the device itself.
 */
data class ProvisionInviteInfo(
    val peerEd: ByteArray,
    val peerX: ByteArray,
    val factoryTag: ByteArray,
    val model: String
)

/** This device's membership in a mesh network. All timestamps are seconds. */
data class EnrollmentInfo(
    val networkId: ByteArray,
    val roleFlags: Int,
    val ttlSecs: Int,
    val storageBytes: Int,
    val grantedBy: ByteArray,
    val grantId: ByteArray,
    val issuedAt: Long,
    val expiresAt: Long,
    val enrolledAt: Long
)

/** A node this device successfully enrolled into the network. Timestamps are seconds. */
data class ProvisionedPeerInfo(
    val peerEd: ByteArray,
    val networkId: ByteArray,
    val roleFlags: Int,
    val ttlSecs: Int,
    val storageBytes: Int,
    val grantId: ByteArray,
    val grantedBy: ByteArray,
    val issuedAt: Long,
    val expiresAt: Long
)

/** One event from a provisioning handshake. */
sealed class ProvisionEvent {
    /** A node advertised itself and is waiting to be enrolled. */
    data class Invite(val invite: ProvisionInviteInfo) : ProvisionEvent()

    /** A node confirmed it installed the grant we issued. */
    data class Ack(
        val grantId: ByteArray,
        val nodeEd: ByteArray,
        val issuedAt: Long
    ) : ProvisionEvent()

    /** This device installed a grant and joined a network. */
    data class Enrolled(val enrollment: EnrollmentInfo) : ProvisionEvent()
}

/** One signed accountability record from the transmission log. */
data class TransmissionLogEntry(
    val logId: ByteArray,
    val packetId: ByteArray,
    val peerHint: ByteArray,
    val action: Int,
    val timestampMs: Long,
    val signature: ByteArray
) {
    val actionLabel: String
        get() = when (action) {
            0 -> "SENT"
            1 -> "RECEIVED"
            2 -> "DROPPED"
            3 -> "CUSTODY"
            else -> "UNKNOWN"
        }
}

/** A peer as seen by the routing/neighbour model. */
data class NeighborInfo(
    val peerId: ByteArray,
    val destHint: ByteArray,
    val nickname: String,
    val trustLevel: Long,
    val lastSeenAt: Long,
    val rssi: Int,
    val encounterCount: Int,
    val predictability: Float
)

/** Adaptive radio schedule computed by the Rust duty-cycle planner. */
data class DutyPlanInfo(
    val mode: Int,
    val scanWindowMs: Int,
    val scanIntervalMs: Int,
    val advertiseIntervalMs: Int,
    val connectWindowMs: Int,
    val reason: String
) {
    val label: String
        get() = when (mode) {
            0 -> "ECO"
            2 -> "EMERGENCY BOOST"
            else -> "BALANCED"
        }
}

/** Capabilities of one convergence layer. */
data class LinkCapabilityInfo(
    val kind: Int,
    val mtu: Int,
    val reliable: Boolean,
    val metered: Boolean,
    val framesPerMinute: Long,
    val available: Boolean
) {
    val label: String
        get() = when (kind) {
            0 -> "BLE"
            1 -> "WI-FI DIRECT"
            2 -> "HTTP GATEWAY"
            3 -> "LOOPBACK"
            else -> "UNKNOWN"
        }
}

/** Queue and link health snapshot for the radar screen. */
data class MeshHealthInfo(
    val queued: Int = 0,
    val queuedBytes: Long = 0,
    val seen: Int = 0,
    val neighbors: Int = 0,
    val custody: Int = 0,
    val links: Int = 0,
    val strategy: String = "epidemic"
)

/** Progress of a partially received multi-fragment message. */
data class FragmentProgressInfo(
    val total: Int,
    val received: List<Int>,
    val missing: List<Int>,
    /** The message this transfer belongs to; empty when unknown. */
    val msgId: ByteArray = ByteArray(0)
) {
    val fraction: Float
        get() = if (total <= 0) 0f else received.size.toFloat() / total.toFloat()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FragmentProgressInfo) return false
        return total == other.total &&
            received == other.received &&
            missing == other.missing &&
            msgId.contentEquals(other.msgId)
    }

    override fun hashCode(): Int {
        var result = total
        result = 31 * result + received.hashCode()
        result = 31 * result + missing.hashCode()
        result = 31 * result + msgId.contentHashCode()
        return result
    }
}

/**
 * One bundle this node is holding for store-and-forward.
 *
 * The custody screen lists these so a relay can formally accept custody of a
 * bundle, which signs a receipt and tells the mesh it will not be dropped
 * silently.
 */
data class QueuedBundleInfo(
    val packetId: ByteArray,
    val destHint: ByteArray,
    val ttl: Int,
    val maxHops: Int,
    val hopCount: Int,
    val priority: Int,
    val status: Int,
    val custody: Boolean,
    val sizeBytes: Int,
    /** Absolute expiry on the wall clock, in milliseconds. */
    val expiresAtMs: Long,
    /** Creation time on the wall clock, in milliseconds. */
    val createdAtMs: Long
) {
    /** Remaining lifetime in milliseconds; zero once the bundle has expired. */
    fun remainingMs(nowMs: Long): Long = (expiresAtMs - nowMs).coerceAtLeast(0L)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is QueuedBundleInfo) return false
        return packetId.contentEquals(other.packetId) &&
            destHint.contentEquals(other.destHint) &&
            ttl == other.ttl && maxHops == other.maxHops && hopCount == other.hopCount &&
            priority == other.priority && status == other.status && custody == other.custody &&
            sizeBytes == other.sizeBytes && expiresAtMs == other.expiresAtMs &&
            createdAtMs == other.createdAtMs
    }

    override fun hashCode(): Int {
        var result = packetId.contentHashCode()
        result = 31 * result + destHint.contentHashCode()
        result = 31 * result + ttl
        result = 31 * result + maxHops
        result = 31 * result + hopCount
        result = 31 * result + priority
        result = 31 * result + status
        result = 31 * result + custody.hashCode()
        result = 31 * result + sizeBytes
        result = 31 * result + expiresAtMs.hashCode()
        result = 31 * result + createdAtMs.hashCode()
        return result
    }
}

/**
 * JNA binding for the plain C ABI exported by `libonebit_ffi.so`.
 *
 * Every Rust export takes `u32` lengths and a `*mut u32` in/out length, so the
 * Kotlin side can use ordinary `Int`/`IntArray` values on all Android ABIs.
 */
interface MeshLib : Library {
    fun onebit_mesh_node_open_with_key(
        dbPath: ByteArray,
        dbPathLen: Int,
        key: ByteArray,
        keyLen: Int,
        nickname: ByteArray,
        nicknameLen: Int
    ): Pointer?

    fun onebit_mesh_node_open_with_seeds(
        dbPath: ByteArray,
        dbPathLen: Int,
        key: ByteArray,
        keyLen: Int,
        nickname: ByteArray,
        nicknameLen: Int,
        edSeed: ByteArray,
        xSeed: ByteArray
    ): Pointer?

    fun onebit_mesh_node_advertising_payload_len(): Int
    fun onebit_mesh_node_advertising_payload(node: Pointer, out: ByteArray)

    fun onebit_mesh_node_on_scan_result(
        node: Pointer,
        peerAddr: ByteArray,
        peerAddrLen: Int,
        rssi: Int,
        advData: ByteArray,
        advDataLen: Int
    ): Int

    fun onebit_mesh_node_on_peer_connected(
        node: Pointer,
        peerAddr: ByteArray,
        peerAddrLen: Int,
        usableMtu: Int,
        outBuf: ByteArray,
        outLen: IntArray
    ): Int

    fun onebit_mesh_node_on_peer_disconnected(
        node: Pointer,
        peerAddr: ByteArray,
        peerAddrLen: Int
    )

    fun onebit_mesh_node_tick_gc(node: Pointer): Int

    fun onebit_mesh_node_send_direct_message(
        node: Pointer,
        recipientEd: ByteArray,
        recipientEdLen: Int,
        recipientX: ByteArray,
        recipientXLen: Int,
        body: ByteArray,
        bodyLen: Int,
        nowMs: Long,
        maxPayload: Int,
        outBuf: ByteArray,
        outLen: IntArray
    ): Int

    fun onebit_mesh_node_on_bytes_received(
        node: Pointer,
        peerAddr: ByteArray,
        peerAddrLen: Int,
        data: ByteArray,
        dataLen: Int,
        outBuf: ByteArray,
        outLen: IntArray
    ): Int

    fun onebit_mesh_node_free(node: Pointer)

    fun onebit_mesh_node_compose_presence_beacon(
        node: Pointer,
        nickname: ByteArray,
        nicknameLen: Int,
        nowMs: Long,
        outBuf: ByteArray,
        outLen: IntArray
    ): Int

    fun onebit_mesh_node_parse_presence_beacon(
        node: Pointer,
        frameBytes: ByteArray,
        frameLen: Int,
        outPeerEd: ByteArray,
        outPeerX: ByteArray,
        outNickname: ByteArray,
        outNicknameLen: IntArray,
        outTimestamp: LongArray
    ): Int

    fun onebit_mesh_node_upsert_peer(
        node: Pointer,
        peerEd: ByteArray,
        peerX: ByteArray,
        nickname: ByteArray,
        nicknameLen: Int,
        trustLevel: Long,
        nowMs: Long
    ): Int

    fun onebit_mesh_node_get_all_peers(
        node: Pointer,
        outBuf: ByteArray,
        outLen: IntArray
    ): Int

    fun onebit_mesh_node_frames_for_peer(
        node: Pointer,
        peerHint: ByteArray,
        peerHintLen: Int,
        summaryBytes: ByteArray,
        summaryLen: Int,
        nowMs: Long,
        maxFrames: Int,
        outBuf: ByteArray,
        outLen: IntArray
    ): Int

    fun onebit_mesh_node_take_delivered(
        node: Pointer,
        outBuf: ByteArray,
        outLen: IntArray
    ): Int

    fun onebit_mesh_node_get_messages(
        node: Pointer,
        limit: Int,
        outBuf: ByteArray,
        outLen: IntArray
    ): Int

    fun onebit_mesh_node_export_snapshot(
        node: Pointer,
        outBuf: ByteArray,
        outLen: IntArray,
        outMessageCount: IntArray
    ): Int

    fun onebit_mesh_node_import_snapshot(
        node: Pointer,
        data: ByteArray,
        len: Int
    ): Int

    fun onebit_mesh_node_import_legacy_messages(
        node: Pointer,
        data: ByteArray,
        len: Int
    ): Int

    fun onebit_mesh_derive_public_keys(
        edSeed: ByteArray,
        xSeed: ByteArray,
        outEd: ByteArray,
        outX: ByteArray
    ): Int

    fun onebit_mesh_node_load_identity(
        node: Pointer,
        edSeedOut: ByteArray,
        xSeedOut: ByteArray
    ): Int

    fun onebit_mesh_node_clear_legacy_identity(node: Pointer): Int

    fun onebit_mesh_node_save_identity(node: Pointer): Int

    fun onebit_mesh_compute_safety_number(
        pubA: ByteArray,
        pubB: ByteArray,
        out: ByteArray
    )

    fun onebit_mesh_node_our_public_key(node: Pointer, out: ByteArray)

    fun onebit_mesh_node_sign_profile(
        node: Pointer,
        revision: Long,
        displayName: ByteArray,
        displayNameLen: Int,
        about: ByteArray,
        aboutLen: Int,
        photo: ByteArray,
        photoLen: Int,
        outSig: ByteArray
    ): Int

    fun onebit_mesh_verify_profile(
        peerEd: ByteArray,
        peerEdLen: Int,
        revision: Long,
        displayName: ByteArray,
        displayNameLen: Int,
        about: ByteArray,
        aboutLen: Int,
        photo: ByteArray,
        photoLen: Int,
        signature: ByteArray,
        signatureLen: Int
    ): Int

    // ── Provisioning ──

    fun onebit_mesh_node_compose_provision_invite(
        node: Pointer,
        model: ByteArray,
        modelLen: Int,
        nowMs: Long,
        outBuf: ByteArray,
        outLen: IntArray
    ): Int

    fun onebit_mesh_node_issue_provision_grant(
        node: Pointer,
        nodeEd: ByteArray,
        nodeX: ByteArray,
        roleFlags: Int,
        ttlSecs: Int,
        storageBytes: Int,
        validSecs: Int,
        nowMs: Long,
        maxPayload: Int,
        outBuf: ByteArray,
        outLen: IntArray
    ): Int

    fun onebit_mesh_node_get_enrollment(
        node: Pointer,
        outBuf: ByteArray,
        outLen: IntArray
    ): Int

    fun onebit_mesh_node_own_network_id(node: Pointer, out: ByteArray)

    fun onebit_mesh_node_factory_tag(node: Pointer, out: ByteArray)

    fun onebit_mesh_node_create_network(
        node: Pointer,
        roleFlags: Int,
        ttlSecs: Int,
        storageBytes: Int,
        nowMs: Long
    ): Int

    fun onebit_mesh_node_clear_enrollment(node: Pointer): Int

    fun onebit_mesh_node_get_provisioned_peers(
        node: Pointer,
        outBuf: ByteArray,
        outLen: IntArray
    ): Int

    fun onebit_mesh_node_take_provision_events(
        node: Pointer,
        outBuf: ByteArray,
        outLen: IntArray
    ): Int

    // ── Routing policy, custody and accountability ──

    fun onebit_mesh_node_set_strategy(node: Pointer, name: ByteArray, nameLen: Int): Int
    fun onebit_mesh_node_strategy_name(node: Pointer, outBuf: ByteArray, outLen: IntArray): Int
    fun onebit_mesh_node_take_custody(
        node: Pointer,
        packetId: ByteArray,
        packetIdLen: Int,
        nowMs: Long
    ): Int
    fun onebit_mesh_node_bundle_carriers(
        node: Pointer,
        packetId: ByteArray,
        packetIdLen: Int
    ): Int
    fun onebit_mesh_node_transmission_logs(
        node: Pointer,
        limit: Int,
        outBuf: ByteArray,
        outLen: IntArray
    ): Int
    fun onebit_mesh_node_neighbors(node: Pointer, outBuf: ByteArray, outLen: IntArray): Int

    // ── Radio power, convergence layers and health ──

    fun onebit_mesh_node_duty_plan(
        batteryPct: Int,
        charging: Int,
        peerDensity: Int,
        moving: Int,
        emergency: Int,
        outBuf: ByteArray,
        outLen: IntArray
    ): Int
    fun onebit_mesh_node_set_convergence(node: Pointer, kind: Int, available: Int): Int
    fun onebit_mesh_node_convergence_layers(
        node: Pointer,
        outBuf: ByteArray,
        outLen: IntArray
    ): Int
    fun onebit_mesh_node_health(node: Pointer, outBuf: ByteArray, outLen: IntArray): Int

    // ── Fragment recovery ──

    fun onebit_mesh_node_fragment_progress(
        node: Pointer,
        msgId: ByteArray,
        msgIdLen: Int,
        outBuf: ByteArray,
        outLen: IntArray
    ): Int
    fun onebit_mesh_node_fragment_request(
        node: Pointer,
        msgId: ByteArray,
        msgIdLen: Int,
        outBuf: ByteArray,
        outLen: IntArray
    ): Int
    fun onebit_mesh_node_fragment_chunks(
        node: Pointer,
        request: ByteArray,
        requestLen: Int,
        outBuf: ByteArray,
        outLen: IntArray
    ): Int
    fun onebit_mesh_node_fragment_pending(
        node: Pointer,
        outBuf: ByteArray,
        outLen: IntArray
    ): Int

    // ── Custody queue ──

    fun onebit_mesh_node_queued_bundles(
        node: Pointer,
        limit: Int,
        outBuf: ByteArray,
        outLen: IntArray
    ): Int
}

class MeshNodeWrapper private constructor(
    private val scope: CoroutineScope,
    private val job: Job,
    private val listener: Listener
) {

    interface Listener {
        fun onSendFrames(peerAddr: String, frames: List<List<ByteArray>>)
        fun onMessageReceived(msgId: ByteArray, senderId: ByteArray, body: String)
        fun onDeliveryConfirmed(msgId: ByteArray)
        fun onFfiError(throwable: Throwable)
    }

    companion object {
        /** Output buffer for ABI calls that also mutate native state. */
        private const val MUTATING_BUFFER_BYTES = 256 * 1024
        /** Mirrors `mesh_store::backup::MAX_SNAPSHOT_BYTES`. */
        const val MAX_SNAPSHOT_BYTES = 64 * 1024 * 1024

        @Volatile
        private var instance: MeshNodeWrapper? = null

        private val lib: MeshLib by lazy {
            // JNA's dispatcher lives in the JNA AAR. Loading it explicitly is
            // harmless when the AAR already loaded it.
            try {
                System.loadLibrary("jnidispatch")
            } catch (_: Throwable) {
                // Already loaded by JNA, or the platform loader handles it.
            }
            Native.load("onebit_ffi", MeshLib::class.java)
        }

        fun init(
            context: Context,
            listener: Listener,
            scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
            restoredSeeds: Pair<ByteArray, ByteArray>? = null,
            dbKey: ByteArray
        ): MeshNodeWrapper {
            return synchronized(this) {
                instance ?: run {
                    val dbFile = context.getDatabasePath("mesh_relay.db")
                    dbFile.parentFile?.mkdirs()
                    val dbPath = dbFile.absolutePath
                    val nickname = context.packageName

                    val dbBytes = dbPath.toByteArray(Charsets.UTF_8)
                    val nickBytes = nickname.toByteArray(Charsets.UTF_8)
                    val keyBytes = dbKey
                    val ptr = if (restoredSeeds == null) {
                        lib.onebit_mesh_node_open_with_key(
                            dbBytes, dbBytes.size, keyBytes, keyBytes.size,
                            nickBytes, nickBytes.size
                        )
                    } else {
                        require(
                            restoredSeeds.first.size == 32 && restoredSeeds.second.size == 32
                        ) { "identity seeds must be 32 bytes" }
                        lib.onebit_mesh_node_open_with_seeds(
                            dbBytes, dbBytes.size, keyBytes, keyBytes.size,
                            nickBytes, nickBytes.size,
                            restoredSeeds.first, restoredSeeds.second
                        )
                    } ?: throw IllegalStateException(
                        "Failed to create MeshNode (db=$dbPath)"
                    )

                    val wrapper = MeshNodeWrapper(scope, scope.coroutineContext.job, listener)
                    wrapper.nodePtr = ptr
                    instance = wrapper
                    wrapper
                }
            }
        }

        fun getInstance(): MeshNodeWrapper = instance
            ?: throw IllegalStateException("MeshNodeWrapper not initialized")

        fun isInitialized(): Boolean = instance != null

        /**
         * Derive the public Ed25519/X25519 keys for a seed pair using the same
         * native identity constructor the node uses. Public keys only; callers
         * remain responsible for zeroing the seeds. Returns null for bad
         * arguments or an unavailable native library.
         */
        fun derivePublicKeys(edSeed: ByteArray, xSeed: ByteArray): Pair<ByteArray, ByteArray>? {
            if (edSeed.size != 32 || xSeed.size != 32) return null
            return runCatching {
                val outEd = ByteArray(32)
                val outX = ByteArray(32)
                if (lib.onebit_mesh_derive_public_keys(edSeed, xSeed, outEd, outX) == 0) {
                    outEd to outX
                } else {
                    null
                }
            }.getOrNull()
        }
    }

    private var nodePtr: Pointer? = null

    private fun node(): Pointer =
        nodePtr ?: throw IllegalStateException("MeshNodeWrapper has been shut down")

    // ── Presence beacons ──

    /** Compose a signed Presence beacon frame. Returns the outbound frames. */
    fun composePresenceBeacon(nickname: String, nowMs: Long): List<List<ByteArray>> {
        val nick = nickname.toByteArray(Charsets.UTF_8)
        val len = IntArray(1)
        var status = lib.onebit_mesh_node_compose_presence_beacon(
            node(), nick, nick.size, nowMs, ByteArray(0), len
        )
        if (status != 0) return emptyList()
        val total = len[0]
        if (total <= 0) return emptyList()

        val buf = ByteArray(total)
        status = lib.onebit_mesh_node_compose_presence_beacon(
            node(), nick, nick.size, nowMs, buf, len
        )
        if (status != 0) return emptyList()
        return parseSerializedFrames(buf)
    }

    /** Parse a received Presence beacon frame, or null if it is not one. */
    fun parsePresenceBeacon(frameBytes: ByteArray): PresenceBeaconInfo? {
        val outEd = ByteArray(32)
        val outX = ByteArray(32)
        val outNick = ByteArray(256)
        val outNickLen = IntArray(1)
        val outTs = LongArray(1)

        val result = lib.onebit_mesh_node_parse_presence_beacon(
            node(), frameBytes, frameBytes.size, outEd, outX, outNick, outNickLen, outTs
        )
        if (result < 0) return null

        val nickLen = outNickLen[0].coerceIn(0, outNick.size)
        return PresenceBeaconInfo(
            peerEd = outEd,
            peerX = outX,
            nickname = String(outNick, 0, nickLen, Charsets.UTF_8),
            timestampMs = outTs[0]
        )
    }

    /** Store a discovered peer in the local database. */
    fun upsertPeer(
        peerEd: ByteArray,
        peerX: ByteArray,
        nickname: String,
        trustLevel: Int,
        nowMs: Long
    ): Boolean {
        if (peerEd.size != 32 || peerX.size != 32) return false
        val nick = nickname.toByteArray(Charsets.UTF_8)
        return lib.onebit_mesh_node_upsert_peer(
            node(), peerEd, peerX, nick, nick.size, trustLevel.toLong(), nowMs
        ) == 0
    }

    /** Get all known peers from the local database. */
    fun getAllPeers(): List<PeerInfo> {
        val len = IntArray(1)
        var status = lib.onebit_mesh_node_get_all_peers(node(), ByteArray(0), len)
        if (status != 0) return emptyList()
        val total = len[0]
        if (total <= 0) return emptyList()

        val buf = ByteArray(total)
        status = lib.onebit_mesh_node_get_all_peers(node(), buf, len)
        if (status != 0) return emptyList()
        return parseSerializedPeers(buf)
    }

    /**
     * Ask Rust which bundles to send to a peer based on their Bloom summary.
     * Returns frames to queue for that peer.
     */
    fun framesForPeer(peerHint: ByteArray, summary: ByteArray, maxFrames: Int = 64): List<ByteArray> {
        if (peerHint.size != 8 || summary.isEmpty()) return emptyList()
        // `frames_for_peer` spends link budget, so it must be called exactly
        // once: the old size-query call would consume the budget and the
        // second call returned an empty frame list.
        val buf = ByteArray(MUTATING_BUFFER_BYTES)
        val len = IntArray(1)
        len[0] = buf.size
        val status = lib.onebit_mesh_node_frames_for_peer(
            node(), peerHint, 8, summary, summary.size,
            System.currentTimeMillis(), maxFrames, buf, len
        )
        if (status != 0) return emptyList()
        val total = len[0]
        if (total <= 0 || total > buf.size) return emptyList()
        return parseSerializedFrames(buf.copyOf(total)).flatten()
    }

    /** Drain messages delivered to us by Rust. */
    fun takeDelivered(): List<DeliveredMessage> {
        // Draining is destructive; querying the size first would throw the
        // messages away, so hand Rust a buffer and call exactly once.
        val buf = ByteArray(MUTATING_BUFFER_BYTES)
        val len = IntArray(1)
        len[0] = buf.size
        val status = lib.onebit_mesh_node_take_delivered(node(), buf, len)
        if (status != 0) return emptyList()
        val total = len[0]
        if (total <= 0 || total > buf.size) return emptyList()
        return parseDelivered(buf.copyOf(total))
    }

    /** Persisted conversation messages, oldest first. */
    fun getMessages(limit: Int = 500): List<StoredMessageInfo> {
        val len = IntArray(1)
        var status = lib.onebit_mesh_node_get_messages(node(), limit, ByteArray(0), len)
        if (status != 0) return emptyList()
        val total = len[0]
        if (total <= 0) return emptyList()

        val buf = ByteArray(total)
        status = lib.onebit_mesh_node_get_messages(node(), limit, buf, len)
        if (status != 0) return emptyList()
        return parseStoredMessages(buf)
    }

    /**
     * Export the full encrypted-store snapshot using the two-call ABI. The
     * export is bounded by [MAX_SNAPSHOT_BYTES]; retries if the store changes
     * between the size query and the copy so the returned buffer is exact.
     */
    fun exportSnapshot(): SnapshotExportInfo? {
        if (nodePtr == null) return null
        return runCatching {
            repeat(3) {
                val len = IntArray(1)
                val count = IntArray(1)
                val status = lib.onebit_mesh_node_export_snapshot(
                    node(), ByteArray(0), len, count
                )
                if (status != 0) return null
                val total = len[0]
                if (total <= 0 || total > MAX_SNAPSHOT_BYTES) return null
                val buf = ByteArray(total)
                val len2 = intArrayOf(total)
                val count2 = IntArray(1)
                val status2 = lib.onebit_mesh_node_export_snapshot(
                    node(), buf, len2, count2
                )
                if (status2 != 0) return null
                val actual = len2[0]
                if (actual in 1..total) {
                    val bytes = if (actual == total) buf else buf.copyOf(actual)
                    return SnapshotExportInfo(bytes, count2[0].coerceAtLeast(0))
                }
            }
            null
        }.getOrNull()
    }

    /**
     * Import a snapshot into SQLCipher in one native transaction. Returns the
     * number of messages processed (>= 0), -1 for invalid/oversized input, -2
     * for malformed data or a failed transaction, or -3 for identity mismatch.
     */
    fun importSnapshot(bytes: ByteArray): Int {
        if (bytes.isEmpty() || bytes.size > MAX_SNAPSHOT_BYTES) return -1
        return runCatching {
            lib.onebit_mesh_node_import_snapshot(node(), bytes, bytes.size)
        }.getOrDefault(-2)
    }

    /**
     * Import encoded legacy v2.4.0 messages into SQLCipher. Return codes match
     * [importSnapshot]; -3 means the backup belongs to another identity.
     */
    fun importLegacyMessages(bytes: ByteArray): Int {
        if (bytes.isEmpty() || bytes.size > MAX_SNAPSHOT_BYTES) return -1
        return runCatching {
            lib.onebit_mesh_node_import_legacy_messages(node(), bytes, bytes.size)
        }.getOrDefault(-2)
    }

    /** Export the node's current identity seeds once so Android can wrap them
     * in Keystore or encode a recovery code. Returns null only on ABI error. */
    fun loadIdentitySeeds(): Pair<ByteArray, ByteArray>? {
        val ed = ByteArray(32)
        val x = ByteArray(32)
        return if (lib.onebit_mesh_node_load_identity(node(), ed, x) == 0) ed to x else null
    }

    /** Clear legacy identity seeds from the database after migrating them to Keystore. */
    fun clearLegacyIdentity(): Boolean = lib.onebit_mesh_node_clear_legacy_identity(node()) == 0

    /** Persist the local identity public keys to the database. Identity private
     * seeds are never stored; they live in Android Keystore. */
    fun saveIdentity(): Boolean = lib.onebit_mesh_node_save_identity(node()) == 0

    /** Symmetric 60-bit safety number between two Ed25519 public keys. */
    fun computeSafetyNumber(pubA: ByteArray, pubB: ByteArray): ByteArray {
        val out = ByteArray(8)
        lib.onebit_mesh_compute_safety_number(pubA, pubB, out)
        return out
    }

    /** Our own Ed25519 public key (32 bytes). */
    fun ourPublicKey(): ByteArray {
        val out = ByteArray(32)
        lib.onebit_mesh_node_our_public_key(node(), out)
        return out
    }

    // ── Signed profile revisions ──

    /**
     * Sign the canonical profile revision bytes with this node's Ed25519
     * identity. Returns the raw 64-byte signature, or null on failure.
     */
    fun signProfile(
        revision: Long,
        displayName: String,
        about: String,
        photoBytes: ByteArray
    ): ByteArray? {
        if (revision <= 0L) return null
        val name = displayName.toByteArray(Charsets.UTF_8)
        val aboutBytes = about.toByteArray(Charsets.UTF_8)
        val out = ByteArray(64)
        val status = runCatching {
            lib.onebit_mesh_node_sign_profile(
                node(), revision,
                name, name.size,
                aboutBytes, aboutBytes.size,
                photoBytes, photoBytes.size,
                out
            )
        }.getOrNull() ?: return null
        return if (status == 0) out else null
    }

    /**
     * Verify a peer's detached profile signature over the canonical revision
     * bytes (domain `mesh/profile/v1`). Returns false on any malformed input.
     */
    fun verifyProfile(
        peerEd: ByteArray,
        revision: Long,
        displayName: String,
        about: String,
        photoBytes: ByteArray,
        signature: ByteArray
    ): Boolean {
        if (peerEd.size != 32 || revision <= 0L || signature.size != 64) return false
        val name = displayName.toByteArray(Charsets.UTF_8)
        val aboutBytes = about.toByteArray(Charsets.UTF_8)
        return runCatching {
            lib.onebit_mesh_verify_profile(
                peerEd, peerEd.size,
                revision,
                name, name.size,
                aboutBytes, aboutBytes.size,
                photoBytes, photoBytes.size,
                signature, signature.size
            ) == 0
        }.getOrDefault(false)
    }

    // ── Provisioning ──

    /**
     * Compose this device's provisioning invite.
     *
     * Only meaningful while the device has never been enrolled: the invite
     * advertises the keys generated on first boot.
     */
    fun composeProvisionInvite(model: String, nowMs: Long): List<List<ByteArray>> {
        val bytes = model.toByteArray(Charsets.UTF_8)
        val len = IntArray(1)
        var status = lib.onebit_mesh_node_compose_provision_invite(
            node(), bytes, bytes.size, nowMs, ByteArray(0), len
        )
        if (status != 0) return emptyList()
        val total = len[0]
        if (total <= 0) return emptyList()

        val buf = ByteArray(total)
        status = lib.onebit_mesh_node_compose_provision_invite(
            node(), bytes, bytes.size, nowMs, buf, len
        )
        if (status != 0) return emptyList()
        return parseSerializedFrames(buf)
    }

    /**
     * Issue a sealed grant for a node.
     *
     * The grant is encrypted to the node's X25519 key, so only the node can
     * open it, and it names the network, role and resource budget the node
     * is allowed to use.
     */
    fun issueProvisionGrant(
        nodeEd: ByteArray,
        nodeX: ByteArray,
        roleFlags: Int,
        ttlSecs: Int,
        storageBytes: Int,
        validSecs: Int,
        nowMs: Long,
        maxPayload: Int = 0
    ): List<List<ByteArray>> {
        if (nodeEd.size != 32 || nodeX.size != 32) return emptyList()
        val len = IntArray(1)
        var status = lib.onebit_mesh_node_issue_provision_grant(
            node(), nodeEd, nodeX, roleFlags, ttlSecs, storageBytes, validSecs,
            nowMs, maxPayload, ByteArray(0), len
        )
        if (status != 0) return emptyList()
        val total = len[0]
        if (total <= 0) return emptyList()

        val buf = ByteArray(total)
        status = lib.onebit_mesh_node_issue_provision_grant(
            node(), nodeEd, nodeX, roleFlags, ttlSecs, storageBytes, validSecs,
            nowMs, maxPayload, buf, len
        )
        if (status != 0) return emptyList()
        return parseSerializedFrames(buf)
    }

    /** This device's own network enrollment, or null when never enrolled. */
    fun getEnrollment(): EnrollmentInfo? {
        val len = IntArray(1)
        var status = lib.onebit_mesh_node_get_enrollment(node(), ByteArray(0), len)
        if (status != 0) return null
        val total = len[0]
        if (total <= 0) return null

        val buf = ByteArray(total)
        status = lib.onebit_mesh_node_get_enrollment(node(), buf, len)
        if (status != 0) return null
        if (buf.isEmpty() || buf[0] != 1.toByte()) return null
        return parseEnrollment(buf.copyOfRange(1, buf.size))
    }

    /** Forget this device's network enrollment. */
    fun clearEnrollment(): Boolean =
        lib.onebit_mesh_node_clear_enrollment(node()) == 0

    /**
     * This device's authority network id.
     *
     * A network is named after the key of the phone that administers it, so two
     * phones running Lattice never silently join the same network.
     */
    fun ownNetworkId(): ByteArray {
        val out = ByteArray(16)
        lib.onebit_mesh_node_own_network_id(node(), out)
        return out
    }

    /** Create this device's own network and become its root member. */
    fun createNetwork(
        roleFlags: Int,
        ttlSecs: Int,
        storageBytes: Int,
        nowMs: Long
    ): Boolean =
        lib.onebit_mesh_node_create_network(node(), roleFlags, ttlSecs, storageBytes, nowMs) == 0

    /**
     * This device's stable factory tag: eight bytes derived from its Ed25519 key.
     *
     * The provisioning screen prints it so a person holding the fresh node can
     * compare it with the invite an enrolling phone sees.
     */
    fun factoryTag(): ByteArray {
        val out = ByteArray(8)
        lib.onebit_mesh_node_factory_tag(node(), out)
        return out
    }

    /** Every node this device has enrolled, newest grant first. */
    fun getProvisionedPeers(): List<ProvisionedPeerInfo> {
        val len = IntArray(1)
        var status = lib.onebit_mesh_node_get_provisioned_peers(node(), ByteArray(0), len)
        if (status != 0) return emptyList()
        val total = len[0]
        if (total <= 0) return emptyList()

        val buf = ByteArray(total)
        status = lib.onebit_mesh_node_get_provisioned_peers(node(), buf, len)
        if (status != 0) return emptyList()
        return parseProvisionedPeers(buf)
    }

    /** Drain provisioning events (invites, acknowledgements, enrolments). */
    fun takeProvisionEvents(): List<ProvisionEvent> {
        val buf = ByteArray(MUTATING_BUFFER_BYTES)
        val len = IntArray(1)
        len[0] = buf.size
        val status = lib.onebit_mesh_node_take_provision_events(node(), buf, len)
        if (status != 0) return emptyList()
        val total = len[0]
        if (total <= 0 || total > buf.size) return emptyList()
        return parseProvisionEvents(buf.copyOf(total))
    }

    // ── Routing policy, custody and accountability ──

    /** Select the forwarding strategy (`epidemic`, `spray`, `prophet`). */
    fun setStrategy(name: String): Boolean {
        val bytes = name.toByteArray(Charsets.UTF_8)
        return lib.onebit_mesh_node_set_strategy(node(), bytes, bytes.size) == 0
    }

    /** Name of the active forwarding strategy. */
    fun strategyName(): String {
        val len = IntArray(1)
        if (lib.onebit_mesh_node_strategy_name(node(), ByteArray(0), len) != 0) return ""
        val total = len[0]
        if (total <= 0) return ""
        val buf = ByteArray(total)
        if (lib.onebit_mesh_node_strategy_name(node(), buf, len) != 0) return ""
        return String(buf, 0, total, Charsets.UTF_8)
    }

    /** Accept custody of a queued bundle and emit a signed receipt. */
    fun takeCustody(packetId: ByteArray, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (packetId.size != 16) return false
        return lib.onebit_mesh_node_take_custody(node(), packetId, 16, nowMs) == 1
    }

    /**
     * Distinct peers this device has exchanged a bundle with, from the signed
     * accountability log. Powers the "carried by N peers" state.
     */
    fun bundleCarriers(packetId: ByteArray): Int {
        if (packetId.size != 16) return 0
        return lib.onebit_mesh_node_bundle_carriers(node(), packetId, 16).coerceAtLeast(0)
    }

    /** Newest signed accountability records. */
    fun transmissionLogs(limit: Int = 64): List<TransmissionLogEntry> {
        val len = IntArray(1)
        if (lib.onebit_mesh_node_transmission_logs(node(), limit, ByteArray(0), len) != 0) {
            return emptyList()
        }
        val total = len[0]
        if (total <= 0) return emptyList()
        val buf = ByteArray(total)
        if (lib.onebit_mesh_node_transmission_logs(node(), limit, buf, len) != 0) {
            return emptyList()
        }
        return parseTransmissionLogs(buf)
    }

    /** Neighbour table with PRoPHET predictability. */
    fun neighbors(): List<NeighborInfo> {
        val len = IntArray(1)
        if (lib.onebit_mesh_node_neighbors(node(), ByteArray(0), len) != 0) return emptyList()
        val total = len[0]
        if (total <= 0) return emptyList()
        val buf = ByteArray(total)
        if (lib.onebit_mesh_node_neighbors(node(), buf, len) != 0) return emptyList()
        return parseNeighbors(buf)
    }

    // ── Radio power, convergence layers and health ──

    /** Compute the adaptive radio schedule for the current conditions. */
    fun dutyPlan(
        batteryPct: Int,
        charging: Boolean,
        peerDensity: Int,
        moving: Boolean,
        emergency: Boolean
    ): DutyPlanInfo? {
        val len = IntArray(1)
        if (lib.onebit_mesh_node_duty_plan(
                batteryPct, if (charging) 1 else 0, peerDensity,
                if (moving) 1 else 0, if (emergency) 1 else 0, ByteArray(0), len
            ) != 0
        ) return null
        val total = len[0]
        if (total <= 0) return null
        val buf = ByteArray(total)
        if (lib.onebit_mesh_node_duty_plan(
                batteryPct, if (charging) 1 else 0, peerDensity,
                if (moving) 1 else 0, if (emergency) 1 else 0, buf, len
            ) != 0
        ) return null
        return parseDutyPlan(buf)
    }

    /** Enable or disable a convergence layer. */
    fun setConvergence(kind: Int, available: Boolean): Boolean =
        lib.onebit_mesh_node_set_convergence(node(), kind, if (available) 1 else 0) == 0

    /** Available convergence layers. */
    fun convergenceLayers(): List<LinkCapabilityInfo> {
        val len = IntArray(1)
        if (lib.onebit_mesh_node_convergence_layers(node(), ByteArray(0), len) != 0) {
            return emptyList()
        }
        val total = len[0]
        if (total <= 0) return emptyList()
        val buf = ByteArray(total)
        if (lib.onebit_mesh_node_convergence_layers(node(), buf, len) != 0) return emptyList()
        return parseLinkCapabilities(buf)
    }

    /** Queue and link health snapshot. */
    fun health(): MeshHealthInfo? {
        val len = IntArray(1)
        if (lib.onebit_mesh_node_health(node(), ByteArray(0), len) != 0) return null
        val total = len[0]
        if (total <= 0) return null
        val buf = ByteArray(total)
        if (lib.onebit_mesh_node_health(node(), buf, len) != 0) return null
        return parseHealth(buf)
    }

    // ── Fragment recovery ──

    /** Progress of a partially received message, or null when unknown/complete. */
    fun fragmentProgress(msgId: ByteArray): FragmentProgressInfo? {
        if (msgId.size != 16) return null
        val len = IntArray(1)
        if (lib.onebit_mesh_node_fragment_progress(node(), msgId, 16, ByteArray(0), len) != 0) {
            return null
        }
        val total = len[0]
        if (total <= 0) return null
        val buf = ByteArray(total)
        if (lib.onebit_mesh_node_fragment_progress(node(), msgId, 16, buf, len) != 0) {
            return null
        }
        return parseFragmentProgress(buf)
    }

    /** Selective-repeat request for missing chunks, or null when complete. */
    fun fragmentRequest(msgId: ByteArray): ByteArray? {
        if (msgId.size != 16) return null
        val len = IntArray(1)
        if (lib.onebit_mesh_node_fragment_request(node(), msgId, 16, ByteArray(0), len) != 0) {
            return null
        }
        val total = len[0]
        if (total <= 0) return null
        val buf = ByteArray(total)
        if (lib.onebit_mesh_node_fragment_request(node(), msgId, 16, buf, len) != 0) return null
        return buf
    }

    /** Encoded chunks a peer asked for, as outbound frames. */
    fun fragmentChunks(request: ByteArray): List<ByteArray> {
        if (request.isEmpty()) return emptyList()
        val len = IntArray(1)
        if (lib.onebit_mesh_node_fragment_chunks(
                node(), request, request.size, ByteArray(0), len
            ) != 0
        ) return emptyList()
        val total = len[0]
        if (total <= 0) return emptyList()
        val buf = ByteArray(total)
        if (lib.onebit_mesh_node_fragment_chunks(
                node(), request, request.size, buf, len
            ) != 0
        ) return emptyList()
        return parseSerializedFrames(buf).flatten()
    }

    /**
     * Every message that is still being reassembled.
     *
     * The UI needs this to show "N of M chunks received" for transfers it did
     * not start, so it cannot ask the native side about one id at a time.
     */
    fun pendingFragments(): List<FragmentProgressInfo> {
        val len = IntArray(1)
        if (lib.onebit_mesh_node_fragment_pending(node(), ByteArray(0), len) != 0) {
            return emptyList()
        }
        val total = len[0]
        if (total <= 0) return emptyList()
        val buf = ByteArray(total)
        if (lib.onebit_mesh_node_fragment_pending(node(), buf, len) != 0) return emptyList()
        return parsePendingFragments(buf)
    }

    // ── Custody queue ──

    /** Bundles this node holds for store-and-forward, newest first. */
    fun queuedBundles(limit: Int = 32): List<QueuedBundleInfo> {
        val len = IntArray(1)
        if (lib.onebit_mesh_node_queued_bundles(node(), limit, ByteArray(0), len) != 0) {
            return emptyList()
        }
        val total = len[0]
        if (total <= 0) return emptyList()
        val buf = ByteArray(total)
        if (lib.onebit_mesh_node_queued_bundles(node(), limit, buf, len) != 0) return emptyList()
        return parseQueuedBundles(buf)
    }

    // ── BLE transport ──

    /**
     * 12-byte rotating scan-response token. It is derived from the identity
     * hint, a per-process nonce and the current advertising epoch, and exposes
     * no stable routing hint or public key over the air.
     */
    fun advertisingPayload(): ByteArray {
        val len = lib.onebit_mesh_node_advertising_payload_len()
        if (len <= 0) return ByteArray(0)
        val out = ByteArray(len)
        lib.onebit_mesh_node_advertising_payload(node(), out)
        return out
    }

    /** Called on every BLE scan result. Returns DiscoveryAction ordinal. */
    fun onScanResult(peerAddr: String, rssi: Int, advData: ByteArray): Int {
        val addr = peerAddr.toByteArray(Charsets.UTF_8)
        return lib.onebit_mesh_node_on_scan_result(
            node(), addr, addr.size, rssi, advData, advData.size
        )
    }

    /** Called after GATT connect + MTU negotiation. */
    fun onPeerConnected(peerAddr: String, usableMtu: Int): List<List<ByteArray>> {
        val addr = peerAddr.toByteArray(Charsets.UTF_8)
        val len = IntArray(1)
        var status = lib.onebit_mesh_node_on_peer_connected(
            node(), addr, addr.size, usableMtu, ByteArray(0), len
        )
        if (status != 0) return emptyList()
        val total = len[0]
        if (total <= 0) return emptyList()

        val buf = ByteArray(total)
        status = lib.onebit_mesh_node_on_peer_connected(
            node(), addr, addr.size, usableMtu, buf, len
        )
        if (status != 0) return emptyList()
        return parseSerializedFrames(buf)
    }

    fun onPeerDisconnected(peerAddr: String) {
        val addr = peerAddr.toByteArray(Charsets.UTF_8)
        lib.onebit_mesh_node_on_peer_disconnected(node(), addr, addr.size)
    }

    fun tickGc(): Int = lib.onebit_mesh_node_tick_gc(node())

    /**
     * Originate a sealed direct message. Returns outbound frames.
     *
     * [maxPayload] is the largest frame payload the current BLE link can take
     * in a single write (frame header excluded); larger messages come back as
     * IS_FRAGMENT frames. Pass 0 to keep a single unfragmented frame.
     */
    fun sendDirectMessage(
        recipientEd: ByteArray,
        recipientX: ByteArray,
        body: ByteArray,
        nowMs: Long,
        maxPayload: Int = 0
    ): List<List<ByteArray>> {
        // Composing stores the bundle and assigns its packet id, so this must
        // be a single call. The old two-call sequence stored the bundle on the
        // size query and returned no frames on the read, which is why a sent
        // message never reached the radio.
        val buf = ByteArray(MUTATING_BUFFER_BYTES)
        val len = IntArray(1)
        len[0] = buf.size
        val status = lib.onebit_mesh_node_send_direct_message(
            node(), recipientEd, recipientEd.size, recipientX, recipientX.size,
            body, body.size, nowMs, maxPayload, buf, len
        )
        if (status != 0) return emptyList()
        val total = len[0]
        if (total <= 0 || total > buf.size) return emptyList()
        return parseSerializedFrames(buf.copyOf(total))
    }

    /** Feed incoming GATT bytes into Rust. Returns any outbound frames. */
    fun onBytesReceived(peerAddr: String, data: ByteArray): List<List<ByteArray>> {
        // Ingest is stateful (dedup, delivery, receipts, Bloom replies). A
        // size query would ingest the frame and a second call would then see a
        // duplicate and return no frames, dropping every sync response.
        val addr = peerAddr.toByteArray(Charsets.UTF_8)
        val buf = ByteArray(MUTATING_BUFFER_BYTES)
        val len = IntArray(1)
        len[0] = buf.size
        val status = lib.onebit_mesh_node_on_bytes_received(
            node(), addr, addr.size, data, data.size, buf, len
        )
        if (status != 0) return emptyList()
        val total = len[0]
        if (total <= 0 || total > buf.size) return emptyList()
        return parseSerializedFrames(buf.copyOf(total))
    }

    fun shutdown() {
        nodePtr?.let { ptr ->
            lib.onebit_mesh_node_free(ptr)
        }
        nodePtr = null
        job.cancel()
        synchronized(Companion) {
            if (instance === this) instance = null
        }
    }

    // ── Serialized buffer parsers ──

    /** [u32 count] [u32 len]... [frame bytes]... */
    private fun parseSerializedFrames(buf: ByteArray): List<List<ByteArray>> {
        if (buf.size < 4) return emptyList()
        var offset = 0
        val frameCount = readU32(buf, offset)
        offset += 4
        if (frameCount <= 0 || frameCount > 1024) return emptyList()

        val frameLens = IntArray(frameCount)
        for (i in 0 until frameCount) {
            if (offset + 4 > buf.size) return emptyList()
            frameLens[i] = readU32(buf, offset)
            offset += 4
        }

        val frames = ArrayList<List<ByteArray>>(frameCount)
        for (len in frameLens) {
            if (len < 0 || offset + len > buf.size) return emptyList()
            frames.add(listOf(buf.copyOfRange(offset, offset + len)))
            offset += len
        }
        return frames
    }

    /** `[u32 count]` then `[u32 body_len] [kind(1)] [body] [ed(32)] [packet_id(16)]... */
    private fun parseDelivered(buf: ByteArray): List<DeliveredMessage> {
        if (buf.size < 4) return emptyList()
        var offset = 0
        val count = readU32(buf, offset)
        offset += 4
        if (count <= 0 || count > 1024) return emptyList()

        val messages = ArrayList<DeliveredMessage>(count)
        for (i in 0 until count) {
            if (offset + 5 > buf.size) break
            val bodyLen = readU32(buf, offset)
            offset += 4
            val kind = buf[offset].toInt() and 0xFF
            offset += 1
            if (bodyLen < 0 || offset + bodyLen + 48 > buf.size) break
            val body = buf.copyOfRange(offset, offset + bodyLen)
            offset += bodyLen
            val senderEd = buf.copyOfRange(offset, offset + 32)
            offset += 32
            val packetId = buf.copyOfRange(offset, offset + 16)
            offset += 16
            messages.add(DeliveredMessage(packetId, senderEd, body, isReceipt = kind == 1))
        }
        return messages
    }

    /**
     * `[u32 count]` then per message
     * `msg_id(16) sender_id(32) peer_id(32) is_outgoing(1) confirmed(1)
     *  body_len(u32 LE) body created_at_ms(u64 LE)`.
     */
    private fun parseStoredMessages(buf: ByteArray): List<StoredMessageInfo> {
        if (buf.size < 4) return emptyList()
        var offset = 0
        val count = readU32(buf, offset)
        offset += 4
        if (count <= 0 || count > 100_000) return emptyList()

        val messages = ArrayList<StoredMessageInfo>(count)
        repeat(count) {
            if (offset + 16 + 32 + 32 + 2 + 4 > buf.size) return messages
            val msgId = buf.copyOfRange(offset, offset + 16); offset += 16
            val senderId = buf.copyOfRange(offset, offset + 32); offset += 32
            val peerId = buf.copyOfRange(offset, offset + 32); offset += 32
            val isOutgoing = (buf[offset].toInt() and 0xFF) != 0; offset += 1
            val confirmed = (buf[offset].toInt() and 0xFF) != 0; offset += 1
            val bodyLen = readU32(buf, offset); offset += 4
            if (bodyLen < 0 || offset + bodyLen + 8 > buf.size) return messages
            val body = String(buf, offset, bodyLen, Charsets.UTF_8); offset += bodyLen
            val timestampMs = readI64(buf, offset); offset += 8
            messages.add(
                StoredMessageInfo(
                    msgId = msgId,
                    senderEd = senderId,
                    peerEd = peerId,
                    body = body,
                    isOutgoing = isOutgoing,
                    confirmed = confirmed,
                    timestampMs = timestampMs
                )
            )
        }
        return messages
    }

    /** [u32 count] [ed(32)] [x(32)] [u32 nickLen] [nick] [i64 trust] [i64 lastSeen]... */
    private fun parseSerializedPeers(buf: ByteArray): List<PeerInfo> {
        if (buf.size < 4) return emptyList()
        var offset = 0
        val peerCount = readU32(buf, offset)
        offset += 4
        if (peerCount <= 0 || peerCount > 10_000) return emptyList()

        val peers = ArrayList<PeerInfo>(peerCount)
        for (i in 0 until peerCount) {
            if (offset + 32 + 32 + 4 > buf.size) break
            val peerEd = buf.copyOfRange(offset, offset + 32)
            offset += 32
            val peerX = buf.copyOfRange(offset, offset + 32)
            offset += 32

            val nickLen = readU32(buf, offset)
            offset += 4
            if (nickLen < 0 || offset + nickLen + 16 > buf.size) break
            val nickname = String(buf, offset, nickLen, Charsets.UTF_8)
            offset += nickLen

            val trustLevel = readU32(buf, offset)
            offset += 4
            offset += 4 // upper half of the i64 trust level

            val lastSeenAt = readI64(buf, offset)
            offset += 8

            peers.add(PeerInfo(peerEd, peerX, nickname, trustLevel, lastSeenAt))
        }
        return peers
    }

    /** `[u32 count]` then per entry `log_id(16) packet_id(16) peer_hint(8) action(1) ts(8) sig_len(4) sig`. */
    private fun parseTransmissionLogs(buf: ByteArray): List<TransmissionLogEntry> {
        if (buf.size < 4) return emptyList()
        val count = readU32(buf, 0)
        if (count <= 0 || count > 100_000) return emptyList()
        val out = ArrayList<TransmissionLogEntry>(count)
        var offset = 4
        repeat(count) {
            if (offset + 16 + 16 + 8 + 1 + 8 + 4 > buf.size) return out
            val logId = buf.copyOfRange(offset, offset + 16); offset += 16
            val packetId = buf.copyOfRange(offset, offset + 16); offset += 16
            val peerHint = buf.copyOfRange(offset, offset + 8); offset += 8
            val action = buf[offset].toInt() and 0xFF; offset += 1
            val timestamp = readI64(buf, offset); offset += 8
            val sigLen = readU32(buf, offset); offset += 4
            if (sigLen < 0 || offset + sigLen > buf.size) return out
            val signature = buf.copyOfRange(offset, offset + sigLen); offset += sigLen
            out.add(TransmissionLogEntry(logId, packetId, peerHint, action, timestamp, signature))
        }
        return out
    }

    /** `[u32 count]` then per peer `peer_id(32) hint(8) nick_len(4) nick trust(8) seen(8) rssi(4) n(4) predictability(4)`. */
    private fun parseNeighbors(buf: ByteArray): List<NeighborInfo> {
        if (buf.size < 4) return emptyList()
        val count = readU32(buf, 0)
        if (count <= 0 || count > 10_000) return emptyList()
        val out = ArrayList<NeighborInfo>(count)
        var offset = 4
        repeat(count) {
            if (offset + 32 + 8 + 4 > buf.size) return out
            val peerId = buf.copyOfRange(offset, offset + 32); offset += 32
            val hint = buf.copyOfRange(offset, offset + 8); offset += 8
            val nickLen = readU32(buf, offset); offset += 4
            if (nickLen < 0 || offset + nickLen + 8 + 8 + 4 + 4 + 4 > buf.size) return out
            val nickname = String(buf, offset, nickLen, Charsets.UTF_8); offset += nickLen
            val trust = readI64(buf, offset); offset += 8
            val lastSeen = readI64(buf, offset); offset += 8
            val rssi = readI32(buf, offset); offset += 4
            val encounters = readU32(buf, offset); offset += 4
            val predictability = Float.fromBits(readU32(buf, offset)); offset += 4
            out.add(
                NeighborInfo(
                    peerId, hint, nickname, trust, lastSeen, rssi,
                    encounters, predictability
                )
            )
        }
        return out
    }

    /** `mode(1) scan_window(4) scan_interval(4) advertise(4) connect(4) reason_len(1) reason`. */
    private fun parseDutyPlan(buf: ByteArray): DutyPlanInfo? {
        if (buf.size < 18) return null
        val mode = buf[0].toInt() and 0xFF
        val reasonLen = (buf[17].toInt() and 0xFF).coerceAtMost(buf.size - 18)
        return DutyPlanInfo(
            mode = mode,
            scanWindowMs = readU32Be(buf, 1),
            scanIntervalMs = readU32Be(buf, 5),
            advertiseIntervalMs = readU32Be(buf, 9),
            connectWindowMs = readU32Be(buf, 13),
            reason = String(buf, 18, reasonLen, Charsets.UTF_8)
        )
    }

    /** `[u32 count]` then per layer `kind(1) mtu(2) reliable(1) metered(1) fpm(4) available(1)`. */
    private fun parseLinkCapabilities(buf: ByteArray): List<LinkCapabilityInfo> {
        if (buf.size < 4) return emptyList()
        val count = readU32(buf, 0)
        if (count <= 0 || count > 64) return emptyList()
        val out = ArrayList<LinkCapabilityInfo>(count)
        var offset = 4
        repeat(count) {
            if (offset + 10 > buf.size) return out
            val kind = buf[offset].toInt() and 0xFF; offset += 1
            val mtu = readU16Be(buf, offset); offset += 2
            val reliable = buf[offset].toInt() != 0; offset += 1
            val metered = buf[offset].toInt() != 0; offset += 1
            val fpm = readU32Be(buf, offset).toLong() and 0xFFFFFFFFL; offset += 4
            val available = buf[offset].toInt() != 0; offset += 1
            out.add(LinkCapabilityInfo(kind, mtu, reliable, metered, fpm, available))
        }
        return out
    }

    /** `queued(4) bytes(8) seen(4) neighbors(4) custody(4) links(4) strategy_len(1) strategy`. */
    private fun parseHealth(buf: ByteArray): MeshHealthInfo? {
        if (buf.size < 29) return null
        val queued = readU32(buf, 0)
        val bytes = readI64(buf, 4)
        val seen = readU32(buf, 12)
        val neighbors = readU32(buf, 16)
        val custody = readU32(buf, 20)
        val links = readU32(buf, 24)
        val strategyLen = (buf[28].toInt() and 0xFF).coerceAtMost(buf.size - 29)
        val strategy = String(buf, 29, strategyLen, Charsets.UTF_8)
        return MeshHealthInfo(queued, bytes, seen, neighbors, custody, links, strategy)
    }

    /** `total(2) received_count(2) received... missing_count(2) missing...` (big-endian). */
    private fun parseFragmentProgress(buf: ByteArray): FragmentProgressInfo? {
        if (buf.size < 6) return null
        var offset = 0
        val total = readU16Be(buf, offset); offset += 2
        val receivedCount = readU16Be(buf, offset); offset += 2
        if (offset + receivedCount * 2 + 2 > buf.size) return null
        val received = ArrayList<Int>(receivedCount)
        repeat(receivedCount) {
            received.add(readU16Be(buf, offset)); offset += 2
        }
        val missingCount = readU16Be(buf, offset); offset += 2
        if (offset + missingCount * 2 > buf.size) return null
        val missing = ArrayList<Int>(missingCount)
        repeat(missingCount) {
            missing.add(readU16Be(buf, offset)); offset += 2
        }
        return FragmentProgressInfo(total, received, missing)
    }

    /**
     * `count(u32 LE)` then per message:
     * `msg_id(16) total(2) received_count(2) received... missing_count(2) missing...`
     * with every chunk index in big-endian order.
     */
    private fun parsePendingFragments(buf: ByteArray): List<FragmentProgressInfo> {
        if (buf.size < 4) return emptyList()
        val count = readU32(buf, 0)
        var offset = 4
        val out = ArrayList<FragmentProgressInfo>(count)
        repeat(count) {
            if (offset + 20 > buf.size) return out
            val msgId = buf.copyOfRange(offset, offset + 16); offset += 16
            val total = readU16Be(buf, offset); offset += 2
            val receivedCount = readU16Be(buf, offset); offset += 2
            if (offset + receivedCount * 2 + 2 > buf.size) return out
            val received = ArrayList<Int>(receivedCount)
            repeat(receivedCount) {
                received.add(readU16Be(buf, offset)); offset += 2
            }
            val missingCount = readU16Be(buf, offset); offset += 2
            if (offset + missingCount * 2 > buf.size) return out
            val missing = ArrayList<Int>(missingCount)
            repeat(missingCount) {
                missing.add(readU16Be(buf, offset)); offset += 2
            }
            out.add(FragmentProgressInfo(total, received, missing, msgId))
        }
        return out
    }

    /**
     * `count(u32 LE)` then per bundle:
     * `packet_id(16) dest_hint(8) ttl(1) max_hops(1) hop_count(1) priority(1)
     *  status(1) custody(1) size(u32 LE) expires_at(u64 LE) created_at(u64 LE)`
     */
    private fun parseQueuedBundles(buf: ByteArray): List<QueuedBundleInfo> {
        if (buf.size < 4) return emptyList()
        val count = readU32(buf, 0)
        var offset = 4
        val out = ArrayList<QueuedBundleInfo>(count)
        repeat(count) {
            if (offset + 50 > buf.size) return out
            val packetId = buf.copyOfRange(offset, offset + 16); offset += 16
            val destHint = buf.copyOfRange(offset, offset + 8); offset += 8
            val ttl = buf[offset].toInt() and 0xFF; offset += 1
            val maxHops = buf[offset].toInt() and 0xFF; offset += 1
            val hopCount = buf[offset].toInt() and 0xFF; offset += 1
            val priority = buf[offset].toInt() and 0xFF; offset += 1
            val status = buf[offset].toInt() and 0xFF; offset += 1
            val custody = (buf[offset].toInt() and 0xFF) != 0; offset += 1
            val sizeBytes = readU32(buf, offset); offset += 4
            val expiresAtMs = readI64(buf, offset); offset += 8
            val createdAtMs = readI64(buf, offset); offset += 8
            out.add(
                QueuedBundleInfo(
                    packetId = packetId,
                    destHint = destHint,
                    ttl = ttl,
                    maxHops = maxHops,
                    hopCount = hopCount,
                    priority = priority,
                    status = status,
                    custody = custody,
                    sizeBytes = sizeBytes,
                    expiresAtMs = expiresAtMs,
                    createdAtMs = createdAtMs
                )
            )
        }
        return out
    }

    private fun readU32(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or
            ((buf[offset + 2].toInt() and 0xFF) shl 16) or
            ((buf[offset + 3].toInt() and 0xFF) shl 24)

    /** Big-endian u32, as used by the provisioning wire format. */
    private fun readU32Be(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)

    /** Little-endian signed 32-bit value. */
    private fun readI32(buf: ByteArray, offset: Int): Int = readU32(buf, offset)

    /** Big-endian u16. */
    private fun readU16Be(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

    /** Big-endian u64, as used by the provisioning wire format. */
    private fun readU64Be(buf: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or (buf[offset + i].toLong() and 0xFFL)
        }
        return value
    }

    private fun readI64(buf: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = value or ((buf[offset + i].toLong() and 0xFFL) shl (8 * i))
        }
        return value
    }

    /**
     * Enrollment payload (100 bytes, big-endian):
     * `network_id(16) role(4) ttl(4) storage(4) granted_by(32) grant_id(16)
     *  issued_at(8) expires_at(8) enrolled_at(8)`
     */
    private fun parseEnrollment(body: ByteArray): EnrollmentInfo? {
        if (body.size < 100) return null
        var offset = 0
        val networkId = body.copyOfRange(offset, offset + 16); offset += 16
        val roleFlags = readU32Be(body, offset); offset += 4
        val ttlSecs = readU32Be(body, offset); offset += 4
        val storageBytes = readU32Be(body, offset); offset += 4
        val grantedBy = body.copyOfRange(offset, offset + 32); offset += 32
        val grantId = body.copyOfRange(offset, offset + 16); offset += 16
        val issuedAt = readU64Be(body, offset); offset += 8
        val expiresAt = readU64Be(body, offset); offset += 8
        val enrolledAt = readU64Be(body, offset)
        return EnrollmentInfo(
            networkId = networkId,
            roleFlags = roleFlags,
            ttlSecs = ttlSecs,
            storageBytes = storageBytes,
            grantedBy = grantedBy,
            grantId = grantId,
            issuedAt = issuedAt,
            expiresAt = expiresAt,
            enrolledAt = enrolledAt
        )
    }

    /**
     * `[u32 count]` then per peer:
     * `peer_id(32) network_id(16) role(4) ttl(4) storage(4) grant_id(16)
     *  granted_by(32) issued_at(8) expires_at(8)`
     */
    private fun parseProvisionedPeers(buf: ByteArray): List<ProvisionedPeerInfo> {
        if (buf.size < 4) return emptyList()
        val count = readU32(buf, 0)
        if (count <= 0 || count > 10_000) return emptyList()

        val peers = ArrayList<ProvisionedPeerInfo>(count)
        var offset = 4
        for (i in 0 until count) {
            if (offset + 124 > buf.size) break
            val peerEd = buf.copyOfRange(offset, offset + 32); offset += 32
            val networkId = buf.copyOfRange(offset, offset + 16); offset += 16
            val roleFlags = readU32Be(buf, offset); offset += 4
            val ttlSecs = readU32Be(buf, offset); offset += 4
            val storageBytes = readU32Be(buf, offset); offset += 4
            val grantId = buf.copyOfRange(offset, offset + 16); offset += 16
            val grantedBy = buf.copyOfRange(offset, offset + 32); offset += 32
            val issuedAt = readU64Be(buf, offset); offset += 8
            val expiresAt = readU64Be(buf, offset); offset += 8
            peers.add(
                ProvisionedPeerInfo(
                    peerEd = peerEd,
                    networkId = networkId,
                    roleFlags = roleFlags,
                    ttlSecs = ttlSecs,
                    storageBytes = storageBytes,
                    grantId = grantId,
                    grantedBy = grantedBy,
                    issuedAt = issuedAt,
                    expiresAt = expiresAt
                )
            )
        }
        return peers
    }

    /**
     * `[u32 count]` then per event `[u8 kind][u32 len][body]`:
     *   kind 1 invite   — `ed(32) x(32) factory_tag(8) model_len(1) model`
     *   kind 2 ack      — `grant_id(16) node_ed(32) issued_at(8)`
     *   kind 3 enrolled — the enrollment payload
     */
    private fun parseProvisionEvents(buf: ByteArray): List<ProvisionEvent> {
        if (buf.size < 4) return emptyList()
        val count = readU32(buf, 0)
        if (count <= 0 || count > 1024) return emptyList()

        val events = ArrayList<ProvisionEvent>(count)
        var offset = 4
        for (i in 0 until count) {
            if (offset + 5 > buf.size) break
            val kind = buf[offset].toInt() and 0xFF
            val len = readU32(buf, offset + 1)
            offset += 5
            if (len < 0 || offset + len > buf.size) break
            val body = buf.copyOfRange(offset, offset + len)
            offset += len

            when (kind) {
                1 -> {
                    if (body.size < 73) continue
                    val peerEd = body.copyOfRange(0, 32)
                    val peerX = body.copyOfRange(32, 64)
                    val factoryTag = body.copyOfRange(64, 72)
                    val modelLen = (body[72].toInt() and 0xFF).coerceAtMost(body.size - 73)
                    val model = String(body, 73, modelLen, Charsets.UTF_8)
                    events.add(ProvisionEvent.Invite(ProvisionInviteInfo(peerEd, peerX, factoryTag, model)))
                }
                2 -> {
                    if (body.size < 56) continue
                    val grantId = body.copyOfRange(0, 16)
                    val nodeEd = body.copyOfRange(16, 48)
                    val issuedAt = readU64Be(body, 48)
                    events.add(ProvisionEvent.Ack(grantId, nodeEd, issuedAt))
                }
                3 -> {
                    val enrollment = parseEnrollment(body) ?: continue
                    events.add(ProvisionEvent.Enrolled(enrollment))
                }
            }
        }
        return events
    }
}
