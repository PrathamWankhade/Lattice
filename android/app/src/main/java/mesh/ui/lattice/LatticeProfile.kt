package mesh.ui.lattice

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.util.LruCache
import androidx.core.content.FileProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale

/**
 * Local device profile created during onboarding. The profile is deliberately
 * local: the display name, about line and photo are stored on this device and
 * can be edited from Settings. The stable user ID is derived from the device's
 * Ed25519 identity key.
 */
data class LatticeProfile(
    val displayName: String = "",
    val about: String = "",
    val photoPath: String? = null,
    val onboarded: Boolean = false,
    /** Last signed profile revision allocated on this device. */
    val profileRevision: Long = 0L
)

/** Stable, human-readable Lattice user ID derived from the public identity key. */
object LatticeUserId {
    fun of(ed: ByteArray?): String {
        if (ed == null || ed.size != 32) return ""
        val digest = MessageDigest.getInstance("SHA-256").apply {
            update("lattice-user-id:v1".toByteArray(Charsets.UTF_8))
            update(ed)
        }.digest()
        val hex = digest.take(6).joinToString("") { "%02x".format(it) }.uppercase(Locale.US)
        return "LT-" + hex.chunked(4).joinToString("-")
    }

    fun display(ed: ByteArray?): String = of(ed).ifEmpty { "Not generated yet" }
}

/** Persists the local profile and the first-run onboarding completion flag. */
class LatticeProfileStore(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): LatticeProfile {
        val path = prefs.getString(KEY_PHOTO, null)?.takeIf { it.isNotBlank() }
        val validPath = path?.takeIf { File(it).exists() }
        return LatticeProfile(
            displayName = prefs.getString(KEY_NAME, "").orEmpty(),
            about = prefs.getString(KEY_ABOUT, "").orEmpty(),
            photoPath = validPath,
            onboarded = prefs.getBoolean(KEY_ONBOARDED, false),
            profileRevision = prefs.getLong(KEY_PROFILE_REVISION, 0L).coerceAtLeast(0L)
        )
    }

    fun completeOnboarding(
        displayName: String,
        about: String,
        photoPath: String?
    ): LatticeProfile {
        val cleanName = displayName.trim().ifEmpty { "Lattice user" }
        val cleanAbout = about.trim().ifEmpty { DEFAULT_ABOUT }
        val existing = prefs.getString(KEY_PHOTO, null)
        if (!existing.isNullOrBlank() && existing != photoPath) {
            runCatching { File(existing).delete() }
        }
        val nextRevision = nextRevisionValue()
        prefs.edit()
            .putString(KEY_NAME, cleanName)
            .putString(KEY_ABOUT, cleanAbout)
            .putString(KEY_PHOTO, photoPath)
            .putBoolean(KEY_ONBOARDED, true)
            .putLong(KEY_PROFILE_REVISION, nextRevision)
            .commit()
        return LatticeProfile(
            cleanName,
            cleanAbout,
            photoPath,
            onboarded = true,
            profileRevision = nextRevision
        )
    }

    /**
     * Restore a profile captured in a backup without allocating an unrelated
     * revision unless the local content actually changed. Later edits still
     * advance monotonically from the restored revision.
     */
    fun restore(
        displayName: String,
        about: String,
        photoPath: String?,
        revision: Long,
        onboarded: Boolean
    ): LatticeProfile {
        val cleanName = displayName.trim().ifEmpty { "Lattice user" }
        val cleanAbout = about.trim().ifEmpty { DEFAULT_ABOUT }
        val existing = load()
        val existingHasContent = existing.displayName.isNotBlank() || existing.about.isNotBlank() ||
            existing.photoPath != null
        val contentChanged = existingHasContent &&
            (existing.displayName != cleanName || existing.about != cleanAbout ||
                existing.photoPath != photoPath)
        val safeRevision = revision.coerceAtLeast(0L)
        var nextRevision = maxOf(safeRevision, existing.profileRevision)
        if (contentChanged && nextRevision == existing.profileRevision) {
            if (nextRevision != Long.MAX_VALUE) nextRevision += 1L
        }
        val existingPhoto = prefs.getString(KEY_PHOTO, null)
        val committed = prefs.edit()
            .putString(KEY_NAME, cleanName)
            .putString(KEY_ABOUT, cleanAbout)
            .putString(KEY_PHOTO, photoPath)
            .putBoolean(KEY_ONBOARDED, onboarded)
            .putLong(KEY_PROFILE_REVISION, nextRevision)
            .commit()
        if (!committed) error("Could not save restored profile")
        if (!existingPhoto.isNullOrBlank() && existingPhoto != photoPath) {
            runCatching { File(existingPhoto).delete() }
        }
        return LatticeProfile(
            cleanName,
            cleanAbout,
            photoPath,
            onboarded = onboarded,
            profileRevision = nextRevision
        )
    }

    fun save(
        displayName: String,
        about: String,
        photoPath: String?
    ): LatticeProfile {
        val cleanName = displayName.trim().ifEmpty { "Lattice user" }
        val cleanAbout = about.trim().ifEmpty { DEFAULT_ABOUT }
        val existing = prefs.getString(KEY_PHOTO, null)
        if (!existing.isNullOrBlank() && existing != photoPath) {
            runCatching { File(existing).delete() }
        }
        val nextRevision = nextRevisionValue()
        prefs.edit()
            .putString(KEY_NAME, cleanName)
            .putString(KEY_ABOUT, cleanAbout)
            .putString(KEY_PHOTO, photoPath)
            .putLong(KEY_PROFILE_REVISION, nextRevision)
            .commit()
        return LatticeProfile(
            cleanName,
            cleanAbout,
            photoPath,
            onboarded = true,
            profileRevision = nextRevision
        )
    }

    /** Allocate a fresh revision when a caller broadcasts without a saved profile. */
    fun nextRevision(): Long {
        val next = nextRevisionValue()
        prefs.edit().putLong(KEY_PROFILE_REVISION, next).commit()
        return next
    }

    private fun nextRevisionValue(): Long {
        val current = prefs.getLong(KEY_PROFILE_REVISION, 0L).coerceAtLeast(0L)
        return if (current == Long.MAX_VALUE) Long.MAX_VALUE else current + 1L
    }

    /** Saves a square avatar JPEG under app-private storage and returns its path. */
    fun savePhoto(bitmap: Bitmap, previousPath: String? = null): String? {
        return runCatching {
            val dir = File(app.filesDir, PROFILE_DIR).apply { mkdirs() }
            val target = File(dir, "avatar-${System.currentTimeMillis()}.jpg")
            val square = LatticeImageUtils.centerCropSquare(bitmap, 512)
            FileOutputStream(target).use { out ->
                square.compress(Bitmap.CompressFormat.JPEG, 88, out)
            }
            if (!previousPath.isNullOrBlank() && previousPath != target.absolutePath) {
                runCatching { File(previousPath).delete() }
            }
            target.absolutePath
        }.getOrNull()
    }

    companion object {
        const val DEFAULT_ABOUT = "Available on the Lattice mesh"
        private const val PREFS = "lattice_profile"
        private const val KEY_ONBOARDED = "onboarded_v2"
        private const val KEY_NAME = "display_name"
        private const val KEY_ABOUT = "about"
        private const val KEY_PHOTO = "photo_path"
        private const val KEY_PROFILE_REVISION = "profile_revision"
        private const val PROFILE_DIR = "profile"
    }
}

/** Highest signed profile revision accepted from one peer. */
data class LatticePeerProfileRevision(
    val revision: Long,
    val signature: String,
    /** SHA-256 of the canonical signed profile bytes that were verified. */
    val contentDigest: String
)

/**
 * Avatars received from peers through sealed profile envelopes. Stored under
 * app-private `filesDir/peer_avatars` keyed by the peer's Ed25519 hex, so a
 * contact's photo shows up in contact info and chat headers like any local one.
 *
 * The store also persists the highest signed profile revision accepted from
 * each peer (revision plus signature), so profile rollbacks and unsigned
 * downgrades are rejected across restarts and history replays can be filtered.
 */
class LatticePeerProfileStore(context: Context) {
    private val app = context.applicationContext
    private val dir = File(app.filesDir, PEER_DIR).apply { mkdirs() }
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun fileFor(senderHex: String): File? {
        val safe = safeKey(senderHex) ?: return null
        return File(dir, "$safe.jpg").takeIf { it.exists() }
    }

    fun saveAvatar(senderHex: String, base64: String): String? = runCatching {
        val safe = safeKey(senderHex) ?: return null
        if (base64.isBlank()) return null
        val bytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
        val bitmap = LatticeImageUtils.decodeBytes(bytes, maxDim = 384) ?: return null
        dir.mkdirs()
        val target = File(dir, "$safe.jpg")
        FileOutputStream(target).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)
        }
        target.absolutePath
    }.getOrNull()

    /** Highest signed revision accepted from [senderHex], or null if only legacy profiles exist. */
    fun acceptedProfile(senderHex: String): LatticePeerProfileRevision? {
        val safe = safeKey(senderHex) ?: return null
        val raw = prefs.getString(KEY_ACCEPTED_PREFIX + safe, null) ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            val revision = obj.optLong("revision", 0L)
            val signature = obj.optString("signature")
            val contentDigest = obj.optString("contentDigest")
            if (revision > 0L && signature.isNotBlank() && contentDigest.isNotBlank()) {
                LatticePeerProfileRevision(revision, signature, contentDigest)
            } else {
                null
            }
        }.getOrNull()
    }

    /** Snapshot every accepted peer-profile revision for an encrypted backup. */
    fun snapshotAccepted(): Map<String, LatticePeerProfileRevision> {
        val out = LinkedHashMap<String, LatticePeerProfileRevision>()
        prefs.all.keys.filter { it.startsWith(KEY_ACCEPTED_PREFIX) }.forEach { prefKey ->
            val safe = prefKey.removePrefix(KEY_ACCEPTED_PREFIX)
            val revision = acceptedProfile(safe) ?: return@forEach
            out[safe] = revision
        }
        return out
    }

    /**
     * Merge restored peer-profile revisions without ever lowering the highest
     * accepted revision for a peer (rollback protection survives a restore).
     */
    fun mergeAccepted(
        entries: Map<String, LatticePeerProfileRevision>,
        synchronous: Boolean = false
    ): Boolean {
        val editor = prefs.edit()
        for ((senderHex, revision) in entries) {
            val safe = safeKey(senderHex) ?: return false
            if (revision.revision <= 0L || revision.signature.isBlank() ||
                revision.contentDigest.isBlank()
            ) return false
            val current = acceptedProfile(safe)
            if (current != null && current.revision >= revision.revision) continue
            val raw = JSONObject().apply {
                put("revision", revision.revision)
                put("signature", revision.signature)
                put("contentDigest", revision.contentDigest)
            }.toString()
            editor.putString(KEY_ACCEPTED_PREFIX + safe, raw)
        }
        return if (synchronous) {
            editor.commit()
        } else {
            editor.apply()
            true
        }
    }

    /** Persist a verified, fresher signed profile revision before it is shown. */
    fun recordAcceptedProfile(
        senderHex: String,
        revision: Long,
        signature: String,
        contentDigest: String
    ): Boolean {
        val safe = safeKey(senderHex) ?: return false
        if (revision <= 0L || signature.isBlank() || contentDigest.isBlank()) return false
        val raw = JSONObject().apply {
            put("revision", revision)
            put("signature", signature)
            put("contentDigest", contentDigest)
        }.toString()
        return runCatching {
            prefs.edit().putString(KEY_ACCEPTED_PREFIX + safe, raw).commit()
        }.getOrDefault(false)
    }

    private fun safeKey(senderHex: String): String? =
        senderHex.replace(Regex("[^A-Za-z0-9]"), "").lowercase().takeIf { it.isNotEmpty() }

    private companion object {
        const val PEER_DIR = "peer_avatars"
        const val PREFS = "lattice_peer_profiles"
        const val KEY_ACCEPTED_PREFIX = "accepted_v1_"
    }
}

/** Encodes a local avatar into the compact base64 JPEG carried by profile envelopes. */
object LatticeAvatarTransport {
    fun encode(path: String?, maxDim: Int = 256): String? = runCatching {
        if (path.isNullOrBlank()) return null
        val file = File(path)
        if (!file.exists()) return null
        val bitmap = LatticeImageUtils.decodeFile(path, maxDim) ?: return null
        val bytes = java.io.ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 70, out)
            out.toByteArray()
        }
        android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
    }.getOrNull()
}

/** Creates a private, one-shot FileProvider URI for a full-resolution camera capture. */
fun createCameraCaptureUri(context: Context): Uri? = runCatching {
    val app = context.applicationContext
    val dir = File(app.filesDir, "camera_capture").apply { mkdirs() }
    val target = File(dir, "capture-${System.currentTimeMillis()}.jpg")
    FileProvider.getUriForFile(app, "${app.packageName}.files", target)
}.getOrNull()

/** Shared bitmap helpers used by onboarding, profile, chat photos and avatars. */
object LatticeImageUtils {
    /**
     * Decodes a content URI into a bounded bitmap. Works on API 24+ without
     * storage permissions (the picker hands us a temporary grant) and applies
     * EXIF orientation so camera photos are not rotated when sent.
     */
    fun decodeUri(context: Context, uri: Uri, maxDim: Int = 1280): Bitmap? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDim) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = runCatching {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        }.getOrNull() ?: return null

        val orientation = runCatching {
            resolver.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                exif.getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
        val rotated = applyExifOrientation(decoded, orientation)
        return scaleDown(rotated, maxDim)
    }

    fun decodeFile(path: String?, maxDim: Int = 1280): Bitmap? {
        if (path.isNullOrBlank()) return null
        val file = File(path)
        if (!file.exists()) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDim) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bitmap = BitmapFactory.decodeFile(path, opts) ?: return null
            scaleDown(bitmap, maxDim, recycleInput = false)
        }.getOrNull()
    }

    fun decodeBytes(bytes: ByteArray, maxDim: Int = 720): Bitmap? {
        return runCatching {
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
            scaleDown(bitmap, maxDim, recycleInput = true)
        }.getOrNull()
    }

    fun scaleDown(bitmap: Bitmap, maxDim: Int, recycleInput: Boolean = true): Bitmap {
        val largest = maxOf(bitmap.width, bitmap.height)
        if (largest <= maxDim) return bitmap
        val ratio = maxDim.toFloat() / largest.toFloat()
        val scaled = Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * ratio).toInt().coerceAtLeast(1),
            (bitmap.height * ratio).toInt().coerceAtLeast(1),
            true
        )
        if (recycleInput && scaled !== bitmap) bitmap.recycle()
        return scaled
    }

    fun centerCropSquare(bitmap: Bitmap, size: Int): Bitmap {
        val side = minOf(bitmap.width, bitmap.height).coerceAtLeast(1)
        val x = (bitmap.width - side) / 2
        val y = (bitmap.height - side) / 2
        val square = if (bitmap.width == side && bitmap.height == side) bitmap
        else Bitmap.createBitmap(bitmap, x, y, side, side)
        if (square.width == size && square.height == size) return square
        val scaled = Bitmap.createScaledBitmap(square, size, size, true)
        if (square !== bitmap && square !== scaled) square.recycle()
        return scaled
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }
        return runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrDefault(bitmap)
    }
}

/** Small in-memory bitmap cache for avatars and chat images. */
object LatticeBitmapCache {
    private val cache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun getOrLoad(key: String, loader: () -> Bitmap?): Bitmap? {
        cache.get(key)?.let { return it }
        val loaded = loader() ?: return null
        cache.put(key, loaded)
        return loaded
    }
}

/** Loads an image file off the main thread and exposes it as a Compose bitmap. */
@Composable
fun rememberBitmapFile(path: String?, maxDim: Int = 1280): ImageBitmap? {
    val state by produceState<ImageBitmap?>(initialValue = null, path, maxDim) {
        if (path.isNullOrBlank()) {
            value = null
            return@produceState
        }
        val file = File(path)
        if (!file.exists()) {
            value = null
            return@produceState
        }
        val key = "$path:${file.lastModified()}:$maxDim"
        value = withContext(Dispatchers.IO) {
            LatticeBitmapCache.getOrLoad(key) {
                LatticeImageUtils.decodeFile(path, maxDim)
            }?.asImageBitmap()
        }
    }
    return state
}
