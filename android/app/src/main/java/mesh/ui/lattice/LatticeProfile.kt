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
    val onboarded: Boolean = false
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
            onboarded = prefs.getBoolean(KEY_ONBOARDED, false)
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
        prefs.edit()
            .putString(KEY_NAME, cleanName)
            .putString(KEY_ABOUT, cleanAbout)
            .putString(KEY_PHOTO, photoPath)
            .putBoolean(KEY_ONBOARDED, true)
            .apply()
        return LatticeProfile(cleanName, cleanAbout, photoPath, onboarded = true)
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
        prefs.edit()
            .putString(KEY_NAME, cleanName)
            .putString(KEY_ABOUT, cleanAbout)
            .putString(KEY_PHOTO, photoPath)
            .apply()
        return LatticeProfile(cleanName, cleanAbout, photoPath, onboarded = true)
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
        private const val PROFILE_DIR = "profile"
    }
}

/**
 * Avatars received from peers through sealed profile envelopes. Stored under
 * app-private `filesDir/peer_avatars` keyed by the peer's Ed25519 hex, so a
 * contact's photo shows up in contact info and chat headers like any local one.
 */
class LatticePeerProfileStore(context: Context) {
    private val dir = File(context.applicationContext.filesDir, PEER_DIR).apply { mkdirs() }

    fun fileFor(senderHex: String): File? {
        val safe = senderHex.replace(Regex("[^A-Za-z0-9]"), "").lowercase()
        if (safe.isEmpty()) return null
        return File(dir, "$safe.jpg").takeIf { it.exists() }
    }

    fun saveAvatar(senderHex: String, base64: String): String? = runCatching {
        val safe = senderHex.replace(Regex("[^A-Za-z0-9]"), "").lowercase()
        if (safe.isEmpty() || base64.isBlank()) return null
        val bytes = android.util.Base64.decode(base64, android.util.Base64.NO_WRAP)
        val bitmap = LatticeImageUtils.decodeBytes(bytes, maxDim = 384) ?: return null
        val target = File(dir, "$safe.jpg")
        FileOutputStream(target).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)
        }
        target.absolutePath
    }.getOrNull()

    private companion object {
        const val PEER_DIR = "peer_avatars"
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
