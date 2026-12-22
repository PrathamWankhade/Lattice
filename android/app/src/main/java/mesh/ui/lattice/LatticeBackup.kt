package mesh.ui.lattice

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import mesh.transport.MeshForegroundService
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/** Kind of file selected by the restore picker. */
enum class LatticeBackupFileKind {
    ENCRYPTED_V2,
    LEGACY_PLAINTEXT_V1,
    UNKNOWN
}

data class LatticeBackupExportSummary(
    val messageCount: Int,
    val mediaCount: Int,
    val groupCount: Int,
    val bytesWritten: Int
)

data class LatticeBackupRestoreSummary(
    val messageCount: Int,
    val skippedLegacyMessages: Int,
    val groups: Int,
    val mediaCount: Int,
    val legacy: Boolean
)

/** Fully validated encrypted restore material; caller must zero it. */
internal class ValidatedEncryptedBackup(
    val metadata: LatticeBackupMetadata,
    val snapshotBytes: ByteArray
) {
    fun zero() {
        snapshotBytes.fill(0)
        zeroBackupMetadataBytes(metadata)
    }
}

/**
 * Pure validation boundary for encrypted backups: decrypt, parse payload and
 * metadata, enforce the aggregate embedded-file budget, and verify identity.
 * No database, preference or file mutation happens here.
 */
internal fun validateEncryptedBackupForRestore(
    bytes: ByteArray,
    passphrase: String,
    ourHex: String
): ValidatedEncryptedBackup {
    if (bytes.size > LatticeBackupEnvelope.MAX_ENVELOPE_BYTES) {
        throw IllegalArgumentException(LatticeBackupErrors.FILE_TOO_LARGE)
    }
    if (bytes.size >= LatticeBackupEnvelope.HEADER_SIZE &&
        LatticeBackupEnvelope.isEncrypted(bytes)
    ) {
        when (LatticeBackupEnvelope.checkHeader(
            bytes.copyOf(LatticeBackupEnvelope.HEADER_SIZE)
        )) {
            is LatticeBackupEnvelope.HeaderCheck.Valid -> Unit
            LatticeBackupEnvelope.HeaderCheck.TooLarge ->
                throw IllegalArgumentException(LatticeBackupErrors.FILE_TOO_LARGE)
            LatticeBackupEnvelope.HeaderCheck.Invalid ->
                throw IllegalArgumentException(LatticeBackupErrors.DAMAGED)
        }
    }
    val plaintext = LatticeBackupEnvelope.decrypt(bytes, passphrase)
        ?: throw IllegalArgumentException(LatticeBackupErrors.DAMAGED)
    val payload = try {
        LatticeBackupPayload.decode(plaintext)
    } finally {
        plaintext.fill(0)
    } ?: throw IllegalArgumentException(LatticeBackupErrors.PAYLOAD_MALFORMED)
    try {
        val metadata = try {
            LatticeBackupJson.decodeMetadataForRestore(payload.metadataJson)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException(e.message ?: LatticeBackupErrors.METADATA_MALFORMED, e)
        } catch (e: Exception) {
            throw IllegalArgumentException(LatticeBackupErrors.METADATA_MALFORMED, e)
        }
        if (metadata.identityEdHex != ourHex) {
            zeroBackupMetadataBytes(metadata)
            throw IllegalArgumentException(
                "This backup belongs to a different identity. Restore that identity " +
                    "from its recovery code first, then restore this backup."
            )
        }
        return ValidatedEncryptedBackup(metadata, payload.snapshotBytes)
    } catch (t: Throwable) {
        payload.snapshotBytes.fill(0)
        throw t
    }
}

/** Pure validation boundary for legacy plaintext JSON backups. */
internal fun validateLegacyBackupForRestore(bytes: ByteArray): LegacyBackupData {
    if (bytes.size > LatticeBackupJson.MAX_LEGACY_JSON_BYTES) {
        throw IllegalArgumentException(LatticeBackupErrors.FILE_TOO_LARGE)
    }
    val json = decodeBackupUtf8Strict(bytes)
        ?: throw IllegalArgumentException(LatticeBackupErrors.METADATA_MALFORMED)
    return try {
        LatticeBackupJson.decodeLegacyForRestore(json)
    } catch (e: IllegalArgumentException) {
        throw IllegalArgumentException(e.message ?: LatticeBackupErrors.METADATA_MALFORMED, e)
    } catch (e: Exception) {
        throw IllegalArgumentException(LatticeBackupErrors.METADATA_MALFORMED, e)
    }
}

internal fun zeroBackupMetadataBytes(metadata: LatticeBackupMetadata) {
    metadata.profile.photo?.fill(0)
    for (file in metadata.media) file.bytes.fill(0)
    for (file in metadata.peerAvatars) file.bytes.fill(0)
}

/**
 * User-selected Lattice data backup.
 *
 * New exports are authenticated and encrypted (`LBK2`, PBKDF2-HMAC-SHA256 +
 * AES-256-GCM) and carry the Rust SQLCipher snapshot plus profile, peer
 * profile revisions/avatars, groups and group messages, thread metadata
 * (pin/clear/delete-for-me), reactions and chat media. Identity private seeds
 * are never included: identity is recovered separately through the recovery
 * code so the user can verify the fingerprint before local state is wiped.
 *
 * Deliberately excluded (unsafe or ephemeral, per device): identity seeds,
 * relay bundles/custody queue, seen packet IDs/dedupe cache, transmission
 * logs/accountability state, active BLE sessions/tie-break state, provisioning
 * invites and pending grants, OS notification state, drafts and app settings.
 * Durable network enrollment and provisioned-peer records are part of the
 * SQLCipher snapshot.
 *
 * Legacy v2.4.0 plaintext JSON backups remain importable. Their direct
 * messages are fed through the Rust `LBL1` importer into SQLCipher in one
 * transaction; no plaintext `lattice_backup_messages` preference is ever
 * written, and any such preference left by an older development build is
 * purged.
 *
 * Size bounds: SQLCipher snapshot <= 64 MiB, metadata JSON <= 16 MiB, total
 * encrypted payload <= 80 MiB, at most 256 media files and 1024 peer avatars
 * (8 MiB each). Media, avatars and the profile photo are embedded base64 in
 * the metadata JSON, so their combined raw size is capped at 11 MiB per
 * backup. An export that exceeds any limit fails with an explicit error rather
 * than silently omitting files.
 */
object LatticeBackup {
    private const val TAG = "LatticeBackup"
    private const val PROFILE_DIR = "profile"
    private const val MEDIA_DIR = "lattice_media"
    private const val PEER_AVATAR_DIR = "peer_avatars"
    private const val LEGACY_PREFS = "lattice_backup_messages"
    private val RESTORE_FILE_DIRS = listOf(PROFILE_DIR, MEDIA_DIR, PEER_AVATAR_DIR)
    const val FILE_EXTENSION = "latticebackup"
    const val MIME_TYPE = "application/octet-stream"

    /** Best-effort provider-reported size, used only for early size rejection. */
    private fun declaredFileSize(app: Context, uri: Uri): Long? {
        var queried: Long? = null
        runCatching {
            app.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (index >= 0 && !cursor.isNull(index)) {
                        val size = cursor.getLong(index)
                        if (size > 0L) queried = size
                    }
                }
            }
        }
        if (queried != null) return queried
        return runCatching {
            app.contentResolver.openAssetFileDescriptor(uri, "r")?.use { descriptor ->
                val length = descriptor.length
                if (length > 0L) length else null
            }
        }.getOrNull()
    }

    /** Read-only inspection of a selected file so the UI can pick the flow. */
    fun inspect(context: Context, uri: Uri): Result<LatticeBackupFileKind> = runCatching {
        val app = context.applicationContext
        val declared = declaredFileSize(app, uri)
        val input = app.contentResolver.openInputStream(uri)
            ?: error("Could not open the selected file")
        input.use { stream ->
            LatticeBackupInputReader.inspectKind(stream, declared)
        }
    }

    /** Remove orphan restore temp files left by an interrupted process. */
    fun cleanupRestoreTemps(context: Context): Int {
        val app = context.applicationContext
        return LatticeBackupFiles.cleanupRestoreTemps(app.filesDir, RESTORE_FILE_DIRS)
    }

    /**
     * Export a new encrypted backup. The caller runs this off the main thread
     * and supplies a passphrase at least 8 characters long. The passphrase is
     * used only for key derivation and is never stored or logged.
     */
    fun export(
        context: Context,
        uri: Uri,
        passphrase: String,
        service: MeshForegroundService?,
        profile: LatticeProfile,
        groupStore: LatticeGroupStore,
        metaStore: LatticeChatMetaStore,
        reactionStore: LatticeReactionStore,
        peerProfileStore: LatticePeerProfileStore
    ): Result<LatticeBackupExportSummary> = runCatching {
        require(passphrase.length >= 8) { "Passphrase must be at least 8 characters" }
        require(utf8ByteLengthZeroing(passphrase) <= LatticeBackupEnvelope.MAX_PASSPHRASE_BYTES) {
            "Passphrase is too long"
        }
        val app = context.applicationContext
        val svc = service ?: error("Local service is not ready")
        val ourEd = svc.ourPublicKey()
        if (ourEd.size != 32 || ourEd.all { it == 0.toByte() }) {
            error("Identity is not ready")
        }
        val snapshot = svc.exportBackupSnapshot() ?: error("Message store is not ready")
        if (snapshot.bytes.isEmpty()) {
            error("Message store snapshot is empty")
        }
        if (snapshot.bytes.size > LatticeBackupPayload.MAX_SNAPSHOT_BYTES) {
            snapshot.bytes.fill(0)
            error("Message database snapshot is too large for one backup (over 64 MB)")
        }
        var metadata: LatticeBackupMetadata? = null
        try {
            val identityHex = bytesToHex(ourEd)
            val embeddedBudget = EmbeddedFileBudget(
                LatticeBackupJson.MAX_TOTAL_EMBEDDED_FILE_BYTES.toLong()
            )
            val photoBytes = profile.photoPath?.let { path ->
                val file = File(path)
                if (!file.isFile) return@let null
                embeddedBudget.reserve(file.length(), "profile photo")
                readFileBounded(file, LatticeBackupJson.MAX_FILE_BYTES)
            }
            val peerRevisions = peerProfileStore.snapshotAccepted().map { (senderHex, revision) ->
                BackupPeerRevisionData(
                    senderHex = senderHex,
                    revision = revision.revision,
                    signature = revision.signature,
                    contentDigest = revision.contentDigest
                )
            }
            val groups = groupStore.loadGroups().map { group ->
                BackupGroupData(group.id, group.name, group.memberKeys, group.createdAtMs)
            }
            val groupMessages = groupStore.loadMessages().map { message ->
                BackupGroupMessageData(
                    id = message.id,
                    groupId = message.groupId,
                    body = message.body,
                    isOutgoing = message.isOutgoing,
                    confirmed = message.confirmed,
                    timestampMs = message.timestampMs,
                    senderKey = message.senderKey,
                    senderName = message.senderName
                )
            }
            val threadMeta = metaStore.snapshot().mapValues { (_, meta) ->
                BackupThreadMetaData(meta.pinned, meta.clearedAtMs, meta.deletedAtMs)
            }
            val localDeleted = metaStore.localDeletedSnapshot().mapValues { it.value.toList() }
            val reactions = reactionStore.load()
            val media = collectDirectoryFiles(
                File(app.filesDir, MEDIA_DIR),
                LatticeBackupJson.MAX_MEDIA_FILES,
                LatticeBackupJson::isSafeMediaName,
                embeddedBudget,
                "media"
            )
            val peerAvatars = collectDirectoryFiles(
                File(app.filesDir, PEER_AVATAR_DIR),
                LatticeBackupJson.MAX_AVATAR_FILES,
                LatticeBackupJson::isSafeAvatarName,
                embeddedBudget,
                "peer avatar"
            )

            val backupMetadata = LatticeBackupMetadata(
                identityEdHex = identityHex,
                createdAtMs = System.currentTimeMillis(),
                profile = BackupProfileData(
                    displayName = profile.displayName,
                    about = profile.about,
                    photo = photoBytes,
                    revision = profile.profileRevision
                ),
                peerProfiles = peerRevisions,
                groups = groups,
                groupMessages = groupMessages,
                threadMeta = threadMeta,
                localDeleted = localDeleted,
                reactions = reactions,
                media = media,
                peerAvatars = peerAvatars
            )
            metadata = backupMetadata
            val metadataJson = LatticeBackupJson.encodeMetadata(backupMetadata)
            val payload = try {
                LatticeBackupPayload.encode(metadataJson, snapshot.bytes)
            } finally {
                snapshot.bytes.fill(0)
            }
            val envelope = try {
                LatticeBackupEnvelope.encrypt(payload, passphrase)
            } finally {
                payload.fill(0)
            }
            app.contentResolver.openOutputStream(uri, "wt")?.use { output ->
                output.write(envelope)
                output.flush()
            } ?: error("Could not open the selected backup file")

            LatticeBackupExportSummary(
                messageCount = snapshot.messageCount,
                mediaCount = media.size + peerAvatars.size,
                groupCount = groups.size,
                bytesWritten = envelope.size
            )
        } finally {
            snapshot.bytes.fill(0)
            metadata?.let(::zeroBackupMetadataBytes)
        }
    }

    /**
     * Restore either an encrypted v2 backup or a legacy v2.4.0 plaintext JSON
     * backup. Input size/framing, authentication, metadata limits and identity
     * are fully validated before any database, preference or file mutation.
     * Snapshot import is one SQLite transaction; metadata stores are replaced
     * idempotently, and durable progress marks any interruption for safe retry.
     */
    fun restore(
        context: Context,
        uri: Uri,
        passphrase: String,
        service: MeshForegroundService?,
        profileStore: LatticeProfileStore,
        groupStore: LatticeGroupStore,
        metaStore: LatticeChatMetaStore,
        reactionStore: LatticeReactionStore,
        peerProfileStore: LatticePeerProfileStore
    ): Result<LatticeBackupRestoreSummary> = runCatching {
        val app = context.applicationContext
        val svc = service ?: error("Local service is not ready")
        val ourEd = svc.ourPublicKey()
        if (ourEd.size != 32 || ourEd.all { it == 0.toByte() }) {
            error("Identity is not ready")
        }
        val ourHex = bytesToHex(ourEd)
        val declared = declaredFileSize(app, uri)
        val read = app.contentResolver.openInputStream(uri)?.use { input ->
            LatticeBackupInputReader.readBackupFile(input, declared)
        } ?: error("Could not open the selected file")
        when (read) {
            is BackupFileRead.EncryptedEnvelope -> {
                val bytes = read.bytes
                try {
                    restoreEncrypted(
                        app = app,
                        svc = svc,
                        ourHex = ourHex,
                        bytes = bytes,
                        passphrase = passphrase,
                        profileStore = profileStore,
                        groupStore = groupStore,
                        metaStore = metaStore,
                        reactionStore = reactionStore,
                        peerProfileStore = peerProfileStore
                    )
                } finally {
                    bytes.fill(0)
                }
            }
            is BackupFileRead.LegacyJson -> {
                val bytes = read.bytes
                try {
                    restoreLegacy(
                        app = app,
                        svc = svc,
                        bytes = bytes,
                        profileStore = profileStore,
                        groupStore = groupStore,
                        metaStore = metaStore,
                        reactionStore = reactionStore,
                        peerProfileStore = peerProfileStore
                    )
                } finally {
                    bytes.fill(0)
                }
            }
        }
    }

    private fun restoreEncrypted(
        app: Context,
        svc: MeshForegroundService,
        ourHex: String,
        bytes: ByteArray,
        passphrase: String,
        profileStore: LatticeProfileStore,
        groupStore: LatticeGroupStore,
        metaStore: LatticeChatMetaStore,
        reactionStore: LatticeReactionStore,
        peerProfileStore: LatticePeerProfileStore
    ): LatticeBackupRestoreSummary {
        return restoreEncryptedBackupFlow(
            bytes = bytes,
            passphrase = passphrase,
            ourHex = ourHex,
            tracker = RestoreProgressTracker(PrefsRestoreProgressStorage(app)),
            cleanupOrphanTemps = {
                LatticeBackupFiles.cleanupRestoreTemps(app.filesDir, RESTORE_FILE_DIRS)
            },
            importMessages = { snapshot -> svc.importBackupSnapshot(snapshot) },
            importFailureMessage = { imported ->
                if (imported == -3) {
                    "This backup belongs to a different identity. Restore that identity " +
                        "from its recovery code first, then restore this backup."
                } else {
                    val reason = if (imported == -1) {
                        "the message backup is invalid or too large"
                    } else {
                        "the database rejected the backup and rolled back"
                    }
                    "Message restore failed: $reason"
                }
            },
            purgeLegacyPlaintext = { purgeLegacyPlaintextStore(app) },
            applyMetadata = { metadata ->
                applyMetadataWithContext(
                    app, metadata, legacy = false, profileStore, groupStore, metaStore,
                    reactionStore, peerProfileStore
                )
            }
        )
    }

    private fun restoreLegacy(
        app: Context,
        svc: MeshForegroundService,
        bytes: ByteArray,
        profileStore: LatticeProfileStore,
        groupStore: LatticeGroupStore,
        metaStore: LatticeChatMetaStore,
        reactionStore: LatticeReactionStore,
        peerProfileStore: LatticePeerProfileStore
    ): LatticeBackupRestoreSummary {
        return restoreLegacyBackupFlow(
            bytes = bytes,
            tracker = RestoreProgressTracker(PrefsRestoreProgressStorage(app)),
            cleanupOrphanTemps = {
                LatticeBackupFiles.cleanupRestoreTemps(app.filesDir, RESTORE_FILE_DIRS)
            },
            importMessages = { encoded -> svc.importLegacyBackupMessages(encoded) },
            importFailureMessage = { imported ->
                if (imported == -3) {
                    "This legacy backup belongs to a different identity. Restore that " +
                        "identity from its recovery code first."
                } else {
                    val reason = if (imported == -1) {
                        "the legacy message list is invalid or too large"
                    } else {
                        "the database rejected the backup and rolled back"
                    }
                    "Legacy message import failed: $reason"
                }
            },
            purgeLegacyPlaintext = { purgeLegacyPlaintextStore(app) },
            applyMetadata = { metadata ->
                applyMetadataWithContext(
                    app, metadata, legacy = true, profileStore, groupStore, metaStore,
                    reactionStore, peerProfileStore
                )
            }
        )
    }

    private fun applyMetadataWithContext(
        app: Context,
        metadata: LatticeBackupMetadata,
        legacy: Boolean,
        profileStore: LatticeProfileStore,
        groupStore: LatticeGroupStore,
        metaStore: LatticeChatMetaStore,
        reactionStore: LatticeReactionStore,
        peerProfileStore: LatticePeerProfileStore
    ) {
        try {
            applyMetadata(
                app, metadata, profileStore, groupStore, metaStore, reactionStore,
                peerProfileStore
            )
        } catch (t: Throwable) {
            val imported = if (legacy) "Legacy messages were imported" else "Messages were imported"
            val reason = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            throw IllegalStateException(
                "$imported, but restoring profile, groups, media or metadata failed: $reason. " +
                    "The restore is incomplete. Retry the same backup; message import is " +
                    "idempotent and will not create duplicates.",
                t
            )
        }
    }

    /**
     * Remove any plaintext message overlay left by earlier builds. The new
     * restore path writes direct messages only to SQLCipher via native import.
     */
    fun purgeLegacyPlaintextStore(context: Context) {
        val app = context.applicationContext
        runCatching {
            app.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        }
        runCatching {
            val dir = File(app.applicationInfo.dataDir, "shared_prefs")
            for (suffix in listOf(".xml", ".xml.bak", ".xml.tmp")) {
                File(dir, LEGACY_PREFS + suffix).delete()
            }
        }
    }

    private fun applyMetadata(
        app: Context,
        metadata: LatticeBackupMetadata,
        profileStore: LatticeProfileStore,
        groupStore: LatticeGroupStore,
        metaStore: LatticeChatMetaStore,
        reactionStore: LatticeReactionStore,
        peerProfileStore: LatticePeerProfileStore
    ) {
        // Files first, then preferences, so preferences never point at missing
        // media. Each file is written through a temporary sibling renamed into
        // place; a retry of the same backup is safe and idempotent.
        val profilePhotoPath = metadata.profile.photo?.let { bytes ->
            // Content-addressed name: replacing a restored avatar always yields
            // a cache-key change in rememberBitmapFile, even within one
            // millisecond, without accumulating old files (profile restore
            // deletes the previous path when it differs).
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val name = "avatar-restored-" +
                digest.take(8).joinToString("") { "%02x".format(it.toInt() and 0xFF) } + ".jpg"
            LatticeBackupFiles.writeFileAtomically(
                File(app.filesDir, PROFILE_DIR), name, bytes
            ).absolutePath
        }
        val mediaDir = File(app.filesDir, MEDIA_DIR)
        for (file in metadata.media) {
            LatticeBackupFiles.writeFileAtomically(mediaDir, file.name, file.bytes)
        }
        // Avatars follow the same never-roll-back rule as signed peer profile
        // revisions: a backup that is older than what this device has already
        // accepted must not downgrade the stored avatar bytes either.
        val peerRevisions = metadata.peerProfiles.associateBy { it.senderHex.lowercase() }
        val avatarDir = File(app.filesDir, PEER_AVATAR_DIR)
        for (file in metadata.peerAvatars) {
            val senderHex = file.name.removeSuffix(".jpg")
            val localRevision = peerProfileStore.acceptedProfile(senderHex)
            val backupRevision = peerRevisions[senderHex]
            val localAvatarExists = peerProfileStore.fileFor(senderHex) != null
            if (shouldRestorePeerAvatar(backupRevision, localRevision, localAvatarExists)) {
                LatticeBackupFiles.writeFileAtomically(avatarDir, file.name, file.bytes)
            }
        }

        profileStore.restore(
            displayName = metadata.profile.displayName,
            about = metadata.profile.about,
            photoPath = profilePhotoPath,
            revision = metadata.profile.revision,
            onboarded = true
        )
        if (!groupStore.saveGroups(
                metadata.groups.map {
                    LatticeGroup(it.id, it.name, it.memberKeys, it.createdAtMs)
                },
                synchronous = true
            )
        ) {
            error("Could not save restored groups")
        }
        if (!groupStore.saveMessages(
                metadata.groupMessages.map {
                    LatticeGroupMessage(
                        id = it.id,
                        groupId = it.groupId,
                        body = it.body,
                        isOutgoing = it.isOutgoing,
                        confirmed = it.confirmed,
                        timestampMs = it.timestampMs,
                        senderKey = it.senderKey,
                        senderName = it.senderName
                    )
                },
                synchronous = true
            )
        ) {
            error("Could not save restored group messages")
        }
        if (!metaStore.replaceAll(
                metadata.threadMeta.mapValues { (_, value) ->
                    LatticeThreadMeta(value.pinned, value.clearedAtMs, value.deletedAtMs)
                },
                metadata.localDeleted.mapValues { (_, ids) -> ids.toSet() },
                synchronous = true
            )
        ) {
            error("Could not save restored conversation metadata")
        }
        if (!reactionStore.restore(metadata.reactions, synchronous = true)) {
            error("Could not save restored reactions")
        }
        if (metadata.peerProfiles.isNotEmpty()) {
            val accepted = metadata.peerProfiles.associate {
                it.senderHex to LatticePeerProfileRevision(
                    it.revision, it.signature, it.contentDigest
                )
            }
            if (!peerProfileStore.mergeAccepted(accepted, synchronous = true)) {
                error("Could not save restored peer profiles")
            }
        }
    }

    /** Tracks the aggregate raw size of embedded backup files. */
    private class EmbeddedFileBudget(private var remaining: Long) {
        fun reserve(size: Long, label: String) {
            if (size <= 0L) error("A backup $label is empty")
            if (size > LatticeBackupJson.MAX_FILE_BYTES.toLong()) {
                error("A backup $label is too large (maximum 8 MB per file)")
            }
            if (size > remaining) {
                error(
                    "Profile photo, media and peer avatars exceed the 11 MB " +
                        "combined limit for one backup"
                )
            }
            remaining -= size
        }
    }

    private fun collectDirectoryFiles(
        dir: File,
        maxFiles: Int,
        nameOk: (String) -> Boolean,
        budget: EmbeddedFileBudget,
        label: String
    ): List<BackupFileData> {
        if (!dir.isDirectory) return emptyList()
        val files = dir.listFiles()?.filter {
            it.isFile && nameOk(it.name)
        }?.sortedBy { it.name }.orEmpty()
        if (files.size > maxFiles) {
            error("Too many $label files to back up (limit $maxFiles per backup)")
        }
        for (file in files) {
            budget.reserve(file.length(), label)
        }
        return files.map { file ->
            BackupFileData(file.name, readFileBounded(file, LatticeBackupJson.MAX_FILE_BYTES))
        }
    }

    private fun readFileBounded(file: File, maxBytes: Int): ByteArray {
        val declared = file.length().takeIf { it > 0L }
        if (declared != null && declared > maxBytes.toLong()) {
            error("A backup file is too large")
        }
        return try {
            FileInputStream(file).use { input ->
                LatticeBackupInputReader.readPlainBounded(input, maxBytes, declared)
            }
        } catch (e: BackupReadException) {
            error(e.message ?: "A backup file is too large")
        }
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
