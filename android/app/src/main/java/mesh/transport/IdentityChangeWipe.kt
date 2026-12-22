package mesh.transport

import android.content.Context
import mesh.ui.lattice.IDENTITY_RESTORE_PREFS
import java.io.File

/**
 * Removes every piece of local state tied to the current identity: the
 * encrypted database and its SQLite sidecar files, all feature
 * SharedPreferences, app-private media/avatar/capture/update files, and the
 * wrapped Keystore key material.
 *
 * The first-run onboarding flag (`lattice_profile/onboarded_v2`) is preserved
 * so rotating or restoring an identity does not send the user back through
 * onboarding. All other profile fields (display name, about, photo path) are
 * cleared with the rest of the identity-scoped data.
 */
object IdentityChangeWipe {
    private const val DATABASE_NAME = "mesh_relay.db"
    private const val PROFILE_PREFS = "lattice_profile"
    private const val KEY_ONBOARDED = "onboarded_v2"

    private val KNOWN_PREFS = listOf(
        "mesh_keystore",
        PROFILE_PREFS,
        "lattice_peer_profiles",
        "lattice_chat_meta",
        "lattice_reactions",
        "lattice_groups",
        "lattice_prefs",
        "lattice_backup_messages"
    )

    /**
     * The identity-restore journal must survive the wipe it is describing so
     * startup can detect a crash during wipe/rebuild and offer recovery.
     */
    internal fun isPreservedPrefsName(name: String): Boolean =
        name == IDENTITY_RESTORE_PREFS

    /** Perform the wipe and return true when all existing files were removed. */
    fun wipe(context: Context): Boolean {
        val app = context.applicationContext
        var ok = true

        // 1. Encrypted database and any journal/WAL/SHM sidecars.
        val dbFile = app.getDatabasePath(DATABASE_NAME)
        runCatching { app.deleteDatabase(DATABASE_NAME) }
        for (suffix in listOf("", "-wal", "-shm", "-journal")) {
            val file = if (suffix.isEmpty()) dbFile else File(dbFile.path + suffix)
            if (!deleteFile(file)) ok = false
        }

        // 2. Feature SharedPreferences. Discover any additional app-created
        //    lattice_/mesh_ files (including atomic-write .bak sidecars) so a
        //    future store cannot silently survive an identity change.
        val prefs = linkedSetOf<String>()
        prefs += KNOWN_PREFS
        val sharedPrefsDir = File(app.applicationInfo.dataDir, "shared_prefs")
        runCatching {
            sharedPrefsDir.listFiles()?.forEach { file ->
                val base = when {
                    file.name.endsWith(".xml.bak") -> file.name.removeSuffix(".xml.bak")
                    file.name.endsWith(".xml") -> file.name.removeSuffix(".xml")
                    else -> return@forEach
                }
                if (isPreservedPrefsName(base)) return@forEach
                if (base.startsWith("lattice_") || base.startsWith("mesh_")) {
                    prefs += base
                }
            }
        }
        for (name in prefs) {
            val store = app.getSharedPreferences(name, Context.MODE_PRIVATE)
            val editor = store.edit().clear()
            if (name == PROFILE_PREFS) {
                editor.putBoolean(KEY_ONBOARDED, store.getBoolean(KEY_ONBOARDED, false))
            }
            if (!runCatching { editor.commit() }.getOrDefault(false)) {
                ok = false
                continue
            }
            val remaining = store.all.keys
            val allowed = if (name == PROFILE_PREFS) setOf(KEY_ONBOARDED) else emptySet()
            if (remaining.any { it !in allowed }) ok = false
            for (suffix in listOf(".xml.bak", ".xml.tmp")) {
                if (!deleteFile(File(sharedPrefsDir, "$name$suffix"))) ok = false
            }
        }

        // 3. App-private files: profile/peer avatars, chat media, camera
        //    captures, downloaded updates, caches and no-backup files.
        val privateDirs = listOf(
            app.filesDir,
            app.cacheDir,
            app.externalCacheDir,
            app.noBackupFilesDir
        )
        for (dir in privateDirs) {
            if (dir == null) continue
            runCatching { dir.listFiles()?.forEach { it.deleteRecursively() } }
                .onFailure { ok = false }
            if (dir.exists() && dir.listFiles()?.isNotEmpty() == true) ok = false
        }

        // 4. Wrapped DB key / identity seeds plus the Keystore wrapping key.
        val keysCleared = runCatching {
            KeystoreHelper.getInstance(app).clearAllWrappedKeys()
        }.getOrElse {
            ok = false
            false
        }
        if (!keysCleared) ok = false

        return ok
    }

    private fun deleteFile(file: File): Boolean {
        if (!file.exists()) return true
        return runCatching { file.delete() || !file.exists() }.getOrDefault(false)
    }
}
