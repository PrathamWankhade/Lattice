package mesh.ui.lattice

/**
 * Pure orchestration for an encrypted v2 restore after the caller has read the
 * bounded input and resolved the current identity. Validation/authentication
 * and the aggregate embedded-file budget run before the durable progress
 * journal or any database/file/preference mutation is touched.
 */
internal fun restoreEncryptedBackupFlow(
    bytes: ByteArray,
    passphrase: String,
    ourHex: String,
    tracker: RestoreProgressTracker,
    cleanupOrphanTemps: () -> Unit,
    importMessages: (ByteArray) -> Int,
    importFailureMessage: (Int) -> String,
    purgeLegacyPlaintext: () -> Unit,
    applyMetadata: (LatticeBackupMetadata) -> Unit
): LatticeBackupRestoreSummary {
    val validated = validateEncryptedBackupForRestore(bytes, passphrase, ourHex)
    val metadata = validated.metadata
    try {
        val execution = RestoreExecution(
            tracker = tracker,
            legacy = false,
            cleanupOrphanTemps = cleanupOrphanTemps,
            importMessages = { importMessages(validated.snapshotBytes) },
            importFailureMessage = importFailureMessage,
            purgeLegacyPlaintext = purgeLegacyPlaintext,
            applyMetadata = { applyMetadata(metadata) }
        )
        val imported = execution.run()
        return LatticeBackupRestoreSummary(
            messageCount = imported,
            skippedLegacyMessages = 0,
            groups = metadata.groups.size,
            mediaCount = metadata.media.size + metadata.peerAvatars.size,
            legacy = false
        )
    } finally {
        validated.zero()
    }
}

/**
 * Pure orchestration for a legacy v2.4.0 plaintext JSON restore. The same
 * aggregate embedded-file budget is enforced before encoding/importing or
 * applying metadata, and the journal begins only after successful validation.
 */
internal fun restoreLegacyBackupFlow(
    bytes: ByteArray,
    tracker: RestoreProgressTracker,
    cleanupOrphanTemps: () -> Unit,
    importMessages: (ByteArray) -> Int,
    importFailureMessage: (Int) -> String,
    purgeLegacyPlaintext: () -> Unit,
    applyMetadata: (LatticeBackupMetadata) -> Unit
): LatticeBackupRestoreSummary {
    val legacy = validateLegacyBackupForRestore(bytes)
    val metadata = legacy.metadata
    val encoded = LegacyBackupCodec.encode(legacy.messages)
    try {
        val execution = RestoreExecution(
            tracker = tracker,
            legacy = true,
            cleanupOrphanTemps = cleanupOrphanTemps,
            importMessages = { importMessages(encoded) },
            importFailureMessage = importFailureMessage,
            purgeLegacyPlaintext = purgeLegacyPlaintext,
            applyMetadata = { applyMetadata(metadata) }
        )
        val imported = execution.run()
        return LatticeBackupRestoreSummary(
            messageCount = imported,
            skippedLegacyMessages = legacy.skippedMessages,
            groups = metadata.groups.size,
            mediaCount = metadata.media.size,
            legacy = true
        )
    } finally {
        encoded.fill(0)
        zeroBackupMetadataBytes(metadata)
    }
}
