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

internal class PrefsRestoreProgressStorage(context: Context) : RestoreProgressStorage {
    private val prefs = context.applicationContext
        .getSharedPreferences(RESTORE_PROGRESS_PREFS, Context.MODE_PRIVATE)

    override fun load(): JournalLoadResult<RestoreProgress> {
        return runCatching {
            val raw = prefs.getString(KEY_PROGRESS, null)
            // Key genuinely missing -> absent
            if (raw == null) return JournalLoadResult.Absent()
            // Key present but blank/whitespace -> corrupt (not a valid journal)
            if (raw.isBlank()) return JournalLoadResult.Corrupt("Restore progress journal is blank")
            val decoded = RestoreProgressCodec.decode(raw)
            if (decoded != null) JournalLoadResult.Valid(decoded)
            else JournalLoadResult.Corrupt("Malformed or unsupported restore progress journal")
        }.getOrElse { ex ->
            JournalLoadResult.Corrupt("Failed to read restore progress journal: ${ex.message}")
        }
    }

    override fun save(progress: RestoreProgress): Boolean =
        prefs.edit().putString(KEY_PROGRESS, RestoreProgressCodec.encode(progress)).commit()

    override fun clear(): Boolean =
        prefs.edit().remove(KEY_PROGRESS).commit()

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

internal class PrefsIdentityRestoreStorage(context: Context) : IdentityRestoreStorage {
    private val prefs = context.applicationContext
        .getSharedPreferences(IDENTITY_RESTORE_PREFS, Context.MODE_PRIVATE)

    override fun load(): JournalLoadResult<IdentityRestoreProgress> {
        return runCatching {
            val raw = prefs.getString(KEY_PROGRESS, null)
            // Key genuinely missing -> absent
            if (raw == null) return JournalLoadResult.Absent()
            // Key present but blank/whitespace -> corrupt (not a valid journal)
            if (raw.isBlank()) return JournalLoadResult.Corrupt("Identity restore journal is blank")
            val decoded = IdentityRestoreCodec.decode(raw)
            if (decoded != null) JournalLoadResult.Valid(decoded)
            else JournalLoadResult.Corrupt("Malformed or unsupported identity restore journal")
        }.getOrElse { ex ->
            JournalLoadResult.Corrupt("Failed to read identity restore journal: ${ex.message}")
        }
    }

    override fun save(progress: IdentityRestoreProgress): Boolean =
        prefs.edit().putString(KEY_PROGRESS, IdentityRestoreCodec.encode(progress)).commit()

    override fun clear(): Boolean =
        prefs.edit().remove(KEY_PROGRESS).commit()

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

/** Loads identity restore progress, returning null for absent journal, throwing for corrupt. */
internal fun loadIdentityRestoreOrNull(context: Context): IdentityRestoreProgress? =
    when (val result = IdentityRestoreTracker(PrefsIdentityRestoreStorage(context)).currentOrCorrupt()) {
        is JournalLoadResult.Absent -> null
        is JournalLoadResult.Valid -> result.value
        is JournalLoadResult.Corrupt -> throw IllegalStateException(result.reason)
    }

/** Loads restore progress, returning null for absent journal, throwing for corrupt. */
internal fun loadRestoreProgressOrNull(context: Context): RestoreProgress? =
    when (val result = RestoreProgressTracker(PrefsRestoreProgressStorage(context)).currentOrCorrupt()) {
        is JournalLoadResult.Absent -> null
        is JournalLoadResult.Valid -> result.value
        is JournalLoadResult.Corrupt -> throw IllegalStateException(result.reason)
    }