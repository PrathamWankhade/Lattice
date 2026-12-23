package mesh.ui.lattice

import android.content.Context
import org.json.JSONObject

/**
 * SharedPreferences file for in-progress backup restore state. The name starts
 * with `lattice_` intentionally: an identity change must discard restore
 * progress that belonged to the replaced identity.
 */
internal const val RESTORE_PROGRESS_PREFS = "lattice_restore_progress"

/**
 * SharedPreferences file for an in-progress identity restore. It is
 * deliberately excluded from `IdentityChangeWipe` so the wipe itself cannot
 * erase the durable evidence that an identity operation still needs to be
 * finished or retried. It is cleared only after the identity operation and
 * migration marker have both been recorded.
 */
internal const val IDENTITY_RESTORE_PREFS = "lattice_identity_restore_journal"

/** Result of loading a recovery journal. */
internal sealed interface JournalLoadResult<out T> {
    /** No journal was found (first install or clean state). */
    data class Absent<T>(val dummy: Unit = Unit) : JournalLoadResult<T>

    /** A valid journal was decoded. */
    data class Valid<T>(val value: T) : JournalLoadResult<T>

    /** A journal file exists but could not be read or decoded. */
    data class Corrupt(val reason: String) : JournalLoadResult<Nothing>
}

/**
 * Minimal raw preference access used by the recovery-journal storages.
 * Keeping this boundary small lets JVM tests exercise missing, wrong-type
 * and read-exception behavior without Android framework classes.
 */
internal interface JournalPreferences {
    fun contains(key: String): Boolean
    fun read(key: String): Any?
    fun putString(key: String, value: String): Boolean
    fun remove(key: String): Boolean
}

private class SharedPrefsJournalPreferences(
    context: Context,
    prefsName: String
) : JournalPreferences {
    private val prefs = context.applicationContext
        .getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    override fun contains(key: String): Boolean = prefs.contains(key)

    // Read through `all` so a non-string preference is observed as the wrong
    // type instead of being silently coerced or misreported as absent.
    override fun read(key: String): Any? = prefs.all[key]

    override fun putString(key: String, value: String): Boolean =
        prefs.edit().putString(key, value).commit()

    override fun remove(key: String): Boolean =
        prefs.edit().remove(key).commit()
}

/** Durable stages of a backup restore after input validation has succeeded. */
internal enum class RestoreProgressStage(val wire: String) {
    /** Validated and authenticated; snapshot/message import has not committed yet. */
    SNAPSHOT_PENDING("snapshot_pending"),
    /** Message/snapshot import committed; metadata application is next. */
    SNAPSHOT_COMMITTED("snapshot_committed"),
    /** Metadata (files plus SharedPreferences) application is underway. */
    METADATA_APPLYING("metadata_applying");

    companion object {
        fun fromWire(value: String?): RestoreProgressStage? =
            entries.firstOrNull { it.wire == value }
    }
}

internal data class RestoreProgress(
    val stage: RestoreProgressStage,
    val legacy: Boolean,
    val updatedAtMs: Long
)

internal object RestoreProgressCodec {
    private const val VERSION = 1

    fun encode(progress: RestoreProgress): String = JSONObject().apply {
        put("version", VERSION)
        put("stage", progress.stage.wire)
        put("legacy", progress.legacy)
        put("updatedAtMs", progress.updatedAtMs)
    }.toString()

    fun decode(raw: String?): RestoreProgress? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val obj = JSONObject(raw)
            if (obj.optInt("version", -1) != VERSION) return null
            val stage = RestoreProgressStage.fromWire(obj.optString("stage", "")) ?: return null
            val legacy = obj.optBoolean("legacy", false)
            val updatedAtMs = obj.optLong("updatedAtMs", -1L)
            if (updatedAtMs < 0L) return null
            RestoreProgress(stage, legacy, updatedAtMs)
        }.getOrNull()
    }
}

internal interface RestoreProgressStorage {
    fun load(): JournalLoadResult<RestoreProgress>
    fun save(progress: RestoreProgress): Boolean
    fun clear(): Boolean
}

internal class PrefsRestoreProgressStorage internal constructor(
    private val prefs: JournalPreferences
) : RestoreProgressStorage {
    constructor(context: Context) : this(
        SharedPrefsJournalPreferences(context, RESTORE_PROGRESS_PREFS)
    )

    override fun load(): JournalLoadResult<RestoreProgress> = try {
        if (!prefs.contains(KEY_PROGRESS)) {
            // Key genuinely missing -> absent.
            JournalLoadResult.Absent()
        } else {
            when (val raw = prefs.read(KEY_PROGRESS)) {
                !is String -> JournalLoadResult.Corrupt(
                    "Restore progress journal has an unexpected type"
                )
                else -> if (raw.isBlank()) {
                    // Key present but blank/whitespace -> corrupt (not a valid journal).
                    JournalLoadResult.Corrupt("Restore progress journal is blank")
                } else {
                    RestoreProgressCodec.decode(raw)?.let { JournalLoadResult.Valid(it) }
                        ?: JournalLoadResult.Corrupt(
                            "Malformed or unsupported restore progress journal"
                        )
                }
            }
        }
    } catch (ex: Exception) {
        JournalLoadResult.Corrupt("Failed to read restore progress journal: ${ex.message}")
    }

    override fun save(progress: RestoreProgress): Boolean =
        prefs.putString(KEY_PROGRESS, RestoreProgressCodec.encode(progress))

    override fun clear(): Boolean = prefs.remove(KEY_PROGRESS)

    private companion object {
        const val KEY_PROGRESS = "restore_progress_v1"
    }
}

/**
 * Writes durable restore progress before each mutation boundary. Stages are
 * persisted synchronously; a failed write aborts the restore before the next
 * mutation instead of continuing with untracked state.
 */
internal class RestoreProgressTracker(
    private val storage: RestoreProgressStorage,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    /** Returns the current progress, or null only if no journal exists. Throws if corrupt. */
    fun current(): RestoreProgress? = when (val result = storage.load()) {
        is JournalLoadResult.Absent -> null
        is JournalLoadResult.Valid -> result.value
        is JournalLoadResult.Corrupt -> throw IllegalStateException(result.reason)
    }

    /** Returns the raw load result for UI decision-making. */
    fun currentOrCorrupt(): JournalLoadResult<RestoreProgress> = storage.load()

    fun begin(legacy: Boolean): RestoreProgress =
        persist(RestoreProgressStage.SNAPSHOT_PENDING, legacy)

    fun markSnapshotCommitted(legacy: Boolean): RestoreProgress =
        persist(RestoreProgressStage.SNAPSHOT_COMMITTED, legacy)

    fun markMetadataApplying(legacy: Boolean): RestoreProgress =
        persist(RestoreProgressStage.METADATA_APPLYING, legacy)

    fun complete() {
        if (!storage.clear()) {
            error(
                "Restore finished, but its progress marker could not be cleared. " +
                    "Retry the same backup to finish safely."
            )
        }
    }

    private fun persist(stage: RestoreProgressStage, legacy: Boolean): RestoreProgress {
        val progress = RestoreProgress(stage, legacy, clock())
        if (!storage.save(progress)) {
            error("Could not record restore progress")
        }
        return progress
    }
}

/**
 * Pure restore transaction around the two non-atomic halves of a restore:
 * message/snapshot import and metadata application. The tracker is started
 * only after full input validation, authentication and identity matching.
 */
internal class RestoreExecution(
    private val tracker: RestoreProgressTracker,
    private val legacy: Boolean,
    private val cleanupOrphanTemps: () -> Unit = {},
    private val importMessages: () -> Int,
    private val importFailureMessage: (Int) -> String,
    private val purgeLegacyPlaintext: () -> Unit = {},
    private val applyMetadata: () -> Unit
) {
    fun run(): Int {
        tracker.begin(legacy)
        cleanupOrphanTemps()
        val imported = importMessages()
        if (imported < 0) error(importFailureMessage(imported))
        tracker.markSnapshotCommitted(legacy)
        purgeLegacyPlaintext()
        tracker.markMetadataApplying(legacy)
        applyMetadata()
        tracker.complete()
        return imported
    }
}

/** Durable stages of an identity restore/wipe/rebuild operation. */
internal enum class IdentityRestoreStage(val wire: String) {
    /** Recovery code confirmed; local wipe has not started yet. */
    BEFORE_WIPE("before_wipe"),
    /** Local state is being wiped. */
    WIPING("wiping"),
    /** Wipe finished (or was partially attempted); the node is being rebuilt. */
    REBUILDING("rebuilding"),
    /** The restored identity node opened; marker/UI bookkeeping is still pending. */
    RESTORED("restored");

    val needsRecovery: Boolean
        get() = true

    companion object {
        fun fromWire(value: String?): IdentityRestoreStage? =
            entries.firstOrNull { it.wire == value }
    }
}

internal data class IdentityRestoreProgress(
    val stage: IdentityRestoreStage,
    val updatedAtMs: Long
)

internal object IdentityRestoreCodec {
    private const val VERSION = 1

    fun encode(progress: IdentityRestoreProgress): String = JSONObject().apply {
        put("version", VERSION)
        put("stage", progress.stage.wire)
        put("updatedAtMs", progress.updatedAtMs)
    }.toString()

    fun decode(raw: String?): IdentityRestoreProgress? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val obj = JSONObject(raw)
            if (obj.optInt("version", -1) != VERSION) return null
            val stage = IdentityRestoreStage.fromWire(obj.optString("stage", "")) ?: return null
            val updatedAtMs = obj.optLong("updatedAtMs", -1L)
            if (updatedAtMs < 0L) return null
            IdentityRestoreProgress(stage, updatedAtMs)
        }.getOrNull()
    }
}

internal interface IdentityRestoreStorage {
    fun load(): JournalLoadResult<IdentityRestoreProgress>
    fun save(progress: IdentityRestoreProgress): Boolean
    fun clear(): Boolean
}

internal class PrefsIdentityRestoreStorage internal constructor(
    private val prefs: JournalPreferences
) : IdentityRestoreStorage {
    constructor(context: Context) : this(
        SharedPrefsJournalPreferences(context, IDENTITY_RESTORE_PREFS)
    )

    override fun load(): JournalLoadResult<IdentityRestoreProgress> = try {
        if (!prefs.contains(KEY_PROGRESS)) {
            // Key genuinely missing -> absent.
            JournalLoadResult.Absent()
        } else {
            when (val raw = prefs.read(KEY_PROGRESS)) {
                !is String -> JournalLoadResult.Corrupt(
                    "Identity restore journal has an unexpected type"
                )
                else -> if (raw.isBlank()) {
                    // Key present but blank/whitespace -> corrupt (not a valid journal).
                    JournalLoadResult.Corrupt("Identity restore journal is blank")
                } else {
                    IdentityRestoreCodec.decode(raw)?.let { JournalLoadResult.Valid(it) }
                        ?: JournalLoadResult.Corrupt(
                            "Malformed or unsupported identity restore journal"
                        )
                }
            }
        }
    } catch (ex: Exception) {
        JournalLoadResult.Corrupt("Failed to read identity restore journal: ${ex.message}")
    }

    override fun save(progress: IdentityRestoreProgress): Boolean =
        prefs.putString(KEY_PROGRESS, IdentityRestoreCodec.encode(progress))

    override fun clear(): Boolean = prefs.remove(KEY_PROGRESS)

    private companion object {
        const val KEY_PROGRESS = "identity_restore_v1"
    }
}

internal class IdentityRestoreTracker(
    private val storage: IdentityRestoreStorage,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    /** Returns the current progress, or null only if no journal exists. Throws if corrupt. */
    fun current(): IdentityRestoreProgress? = when (val result = storage.load()) {
        is JournalLoadResult.Absent -> null
        is JournalLoadResult.Valid -> result.value
        is JournalLoadResult.Corrupt -> throw IllegalStateException(result.reason)
    }

    /** Returns the raw load result for UI decision-making. */
    fun currentOrCorrupt(): JournalLoadResult<IdentityRestoreProgress> = storage.load()

    fun markBeforeWipe(): IdentityRestoreProgress = persist(IdentityRestoreStage.BEFORE_WIPE)

    fun markWiping(): IdentityRestoreProgress = persist(IdentityRestoreStage.WIPING)

    fun markRebuilding(): IdentityRestoreProgress = persist(IdentityRestoreStage.REBUILDING)

    fun markRestored(): IdentityRestoreProgress = persist(IdentityRestoreStage.RESTORED)

    fun clear(): Boolean = storage.clear()

    private fun persist(stage: IdentityRestoreStage): IdentityRestoreProgress {
        val progress = IdentityRestoreProgress(stage, clock())
        if (!storage.save(progress)) {
            error("Could not record identity restore state")
        }
        return progress
    }
}

/**
 * Finish identity-restore bookkeeping in crash-safe order: persist the
 * migration marker first (for the clean-break migration), then clear the
 * identity journal. If marker persistence fails, the journal remains at
 * RESTORED so startup can offer an actionable continue/retry screen.
 */
internal fun completeIdentityRestoreTracking(
    tracker: IdentityRestoreTracker,
    profileOnboarded: Boolean,
    markMigrationIdentityRestored: () -> Boolean
): Boolean {
    if (!profileOnboarded && !markMigrationIdentityRestored()) return false
    return tracker.clear()
}

internal fun clearIdentityRestoreJournal(context: Context): Boolean =
    IdentityRestoreTracker(PrefsIdentityRestoreStorage(context)).clear()

/** Result of loading a recovery journal that may be absent, valid, or corrupt. */
internal sealed interface JournalLoadOutcome<out T> {
    /** No journal was found (first install or clean state). */
    data class Absent<T>(val dummy: Unit = Unit) : JournalLoadOutcome<T>

    /** A valid journal was loaded. */
    data class Valid<T>(val value: T) : JournalLoadOutcome<T>

    /** A journal exists but is corrupt/unreadable. Contains the reason. */
    data class Corrupt(val reason: String) : JournalLoadOutcome<Nothing>
}

/** Startup decision derived from a loaded identity restore journal. */
internal enum class RecoveryStartupDecision {
    /** No journal exists; normal startup may continue. */
    PROCEED,

    /** A valid interrupted operation exists; defer startup for recovery UI. */
    AWAIT_RECOVERY,

    /** Journal exists but is unreadable; block startup without generating or wiping. */
    BLOCK_CORRUPT
}

/** Pure startup gate used by the foreground service before identity initialization. */
internal fun identityRestoreStartupDecision(
    result: JournalLoadResult<IdentityRestoreProgress>
): RecoveryStartupDecision = when (result) {
    is JournalLoadResult.Absent -> RecoveryStartupDecision.PROCEED
    is JournalLoadResult.Valid -> RecoveryStartupDecision.AWAIT_RECOVERY
    is JournalLoadResult.Corrupt -> RecoveryStartupDecision.BLOCK_CORRUPT
}

/**
 * Pure startup gate for the metadata restore-progress journal. A valid
 * interrupted restore is allowed to proceed: the foreground node must stay
 * available so the UI's retry flow can open the backup and finish applying
 * metadata. Only a corrupt journal blocks startup.
 */
internal fun restoreProgressStartupDecision(
    outcome: JournalLoadOutcome<RestoreProgress>
): RecoveryStartupDecision = when (outcome) {
    is JournalLoadOutcome.Absent -> RecoveryStartupDecision.PROCEED
    is JournalLoadOutcome.Valid -> RecoveryStartupDecision.PROCEED
    is JournalLoadOutcome.Corrupt -> RecoveryStartupDecision.BLOCK_CORRUPT
}

/** Loads identity restore progress from storage, returning all three states without throwing. */
internal fun loadIdentityRestore(
    storage: IdentityRestoreStorage
): JournalLoadOutcome<IdentityRestoreProgress> =
    when (val result = IdentityRestoreTracker(storage).currentOrCorrupt()) {
        is JournalLoadResult.Absent -> JournalLoadOutcome.Absent()
        is JournalLoadResult.Valid -> JournalLoadOutcome.Valid(result.value)
        is JournalLoadResult.Corrupt -> JournalLoadOutcome.Corrupt(result.reason)
    }

/** Loads restore progress from storage, returning all three states without throwing. */
internal fun loadRestoreProgress(
    storage: RestoreProgressStorage
): JournalLoadOutcome<RestoreProgress> =
    when (val result = RestoreProgressTracker(storage).currentOrCorrupt()) {
        is JournalLoadResult.Absent -> JournalLoadOutcome.Absent()
        is JournalLoadResult.Valid -> JournalLoadOutcome.Valid(result.value)
        is JournalLoadResult.Corrupt -> JournalLoadOutcome.Corrupt(result.reason)
    }

/** Loads identity restore progress, returning outcome for all three states. */
internal fun loadIdentityRestore(context: Context): JournalLoadOutcome<IdentityRestoreProgress> =
    loadIdentityRestore(PrefsIdentityRestoreStorage(context))

/** Loads restore progress, returning outcome for all three states. */
internal fun loadRestoreProgress(context: Context): JournalLoadOutcome<RestoreProgress> =
    loadRestoreProgress(PrefsRestoreProgressStorage(context))

/**
 * Combined startup decision for [mesh.transport.MeshForegroundService].
 *
 * Precedence is deliberate:
 * 1. A corrupt identity journal blocks before identity or node initialization.
 * 2. A valid identity journal preserves the existing interrupted-identity
 *    recovery flow, even when the metadata journal is also corrupt; both
 *    states are left untouched and the node is not started here.
 * 3. With no identity journal, a corrupt metadata journal blocks before the
 *    database key, node, BLE setup, or background loops.
 * 4. Absent/valid metadata journals proceed so incomplete-restore retry can
 *    use the local node.
 */
internal enum class MeshServiceStartupDecision {
    PROCEED,
    AWAIT_IDENTITY_RECOVERY,
    BLOCK_CORRUPT_IDENTITY,
    BLOCK_CORRUPT_METADATA
}

internal fun meshServiceStartupDecision(
    identity: JournalLoadResult<IdentityRestoreProgress>,
    restoreProgress: JournalLoadOutcome<RestoreProgress>
): MeshServiceStartupDecision = when (identity) {
    is JournalLoadResult.Corrupt -> MeshServiceStartupDecision.BLOCK_CORRUPT_IDENTITY
    is JournalLoadResult.Valid -> MeshServiceStartupDecision.AWAIT_IDENTITY_RECOVERY
    is JournalLoadResult.Absent -> if (restoreProgress is JournalLoadOutcome.Corrupt) {
        MeshServiceStartupDecision.BLOCK_CORRUPT_METADATA
    } else {
        MeshServiceStartupDecision.PROCEED
    }
}

internal enum class MeshServiceStartupOutcome {
    STARTED,
    AWAITING_IDENTITY_RECOVERY,
    BLOCKED_CORRUPT_IDENTITY,
    BLOCKED_CORRUPT_METADATA,
    FAILED_OPEN_NODE
}

/**
 * Injectable dependencies for the foreground-service startup gate. Keeping
 * journal loading and every post-gate side effect behind callbacks lets JVM
 * tests prove blocked startups never reach key generation, node open, BLE
 * setup/scanning/advertising, or background loops. Production wires each
 * callback to the real Android service.
 */
internal class MeshServiceStartupDeps(
    val loadIdentityJournal: () -> JournalLoadResult<IdentityRestoreProgress>,
    val loadRestoreProgressJournal: () -> JournalLoadOutcome<RestoreProgress>,
    val initializeDatabaseKey: () -> ByteArray,
    val openNode: (ByteArray) -> Unit,
    val onIdentityRecoveryRequired: (IdentityRestoreProgress) -> Unit = {},
    val onCorruptIdentityJournal: (String) -> Unit = {},
    val onCorruptRestoreProgressJournal: (String) -> Unit = {},
    val onOpenNodeFailed: (Throwable) -> Unit = {},
    val stopService: () -> Unit = {},
    val setupGattServer: () -> Unit = {},
    val startAdvertising: () -> Unit = {},
    val startScanning: () -> Unit = {},
    val startBackgroundLoops: () -> Unit = {},
    val restoreMessages: () -> Unit = {},
    val refreshNodes: () -> Unit = {}
)

/**
 * Loads both durable journals, applies [meshServiceStartupDecision], and runs
 * post-gate startup stages only for [MeshServiceStartupDecision.PROCEED].
 * Journal loading is read-only; no branch writes, clears, or reinterprets a
 * corrupt journal.
 */
internal fun runMeshServiceStartup(deps: MeshServiceStartupDeps): MeshServiceStartupOutcome {
    val identity = deps.loadIdentityJournal()
    val restoreProgress = deps.loadRestoreProgressJournal()
    return when (meshServiceStartupDecision(identity, restoreProgress)) {
        MeshServiceStartupDecision.AWAIT_IDENTITY_RECOVERY -> {
            deps.onIdentityRecoveryRequired((identity as JournalLoadResult.Valid).value)
            MeshServiceStartupOutcome.AWAITING_IDENTITY_RECOVERY
        }
        MeshServiceStartupDecision.BLOCK_CORRUPT_IDENTITY -> {
            deps.onCorruptIdentityJournal((identity as JournalLoadResult.Corrupt).reason)
            deps.stopService()
            MeshServiceStartupOutcome.BLOCKED_CORRUPT_IDENTITY
        }
        MeshServiceStartupDecision.BLOCK_CORRUPT_METADATA -> {
            deps.onCorruptRestoreProgressJournal(
                (restoreProgress as JournalLoadOutcome.Corrupt).reason
            )
            deps.stopService()
            MeshServiceStartupOutcome.BLOCKED_CORRUPT_METADATA
        }
        MeshServiceStartupDecision.PROCEED -> {
            val dbKey = deps.initializeDatabaseKey()
            try {
                deps.openNode(dbKey)
            } catch (t: Throwable) {
                deps.onOpenNodeFailed(t)
                deps.stopService()
                return MeshServiceStartupOutcome.FAILED_OPEN_NODE
            } finally {
                dbKey.fill(0)
            }
            deps.setupGattServer()
            deps.startAdvertising()
            deps.startScanning()
            deps.startBackgroundLoops()
            deps.restoreMessages()
            deps.refreshNodes()
            MeshServiceStartupOutcome.STARTED
        }
    }
}