package mesh.ui.lattice

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mesh.app.BuildConfig
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** One update manifest entry, as published for in-app delivery. */
data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val notes: String? = null,
    val sizeBytes: Long
)

/** Everything the Settings > About surface can show about updates. */
sealed interface UpdateState {
    data object Idle : UpdateState
    data class Unavailable(val reason: String) : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val checkedAtMs: Long) : UpdateState
    data class Available(val info: UpdateInfo) : UpdateState
    data class Downloading(val info: UpdateInfo, val progress: Float, val bytes: Long = 0L) : UpdateState
    data class Verifying(val info: UpdateInfo) : UpdateState
    data class ReadyToInstall(val info: UpdateInfo, val file: File) : UpdateState
    data class PermissionRequired(val info: UpdateInfo, val file: File) : UpdateState
    data class Installing(val info: UpdateInfo, val file: File) : UpdateState
    data class Failed(val message: String, val info: UpdateInfo? = null) : UpdateState
}

/**
 * In-app updater: checks the configured JSON manifest, downloads the APK inside
 * Lattice, verifies its size, SHA-256 digest, package name, version code, and
 * signing certificate against the installed app, and only then hands it to the
 * system package installer. No browser, no GitHub redirect.
 *
 * Manifest shape (versionCode, versionName, apkUrl, sha256, and sizeBytes are
 * required; notes is optional):
 * ```json
 * {
 *   "versionCode": 7,
 *   "versionName": "2.3.0",
 *   "apkUrl": "https://example.org/lattice-2.3.0.apk",
 *   "sha256": "64 lowercase hex characters",
 *   "sizeBytes": 35797745,
 *   "notes": "optional release notes"
 * }
 * ```
 *
 * Manifest and package URLs must be HTTPS. Plain HTTP is accepted only for
 * loopback hosts used by local tests (`localhost`, `127.0.0.1`, `::1`, and the
 * Android emulator host alias `10.0.2.2`), and the same policy is applied to
 * every redirect.
 */
class LatticeUpdater(
    context: Context,
    private val manifestUrl: String,
    private val currentVersionCode: Int = BuildConfig.VERSION_CODE,
    private val currentVersionName: String = BuildConfig.VERSION_NAME
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private var job: Job? = null

    var state: UpdateState by mutableStateOf(UpdateState.Idle)
        private set

    var autoUpdate: Boolean by mutableStateOf(prefs.getBoolean(KEY_AUTO, true))
        private set

    var lastCheckedAt: Long by mutableStateOf(prefs.getLong(KEY_CHECKED, 0L))
        private set

    val channelConfigured: Boolean get() = manifestUrl.isNotBlank()

    fun setAutoUpdateEnabled(enabled: Boolean) {
        autoUpdate = enabled
        prefs.edit().putBoolean(KEY_AUTO, enabled).apply()
    }

    /**
     * Check now. A silent background check leaves the visible row untouched
     * while it runs and on network failure, so an offline-first device never
     * greets the user with a connectivity error; a found update still becomes
     * available (and downloads automatically when enabled).
     */
    fun check(silent: Boolean = false) {
        if (manifestUrl.isBlank()) {
            if (!silent) state = UpdateState.Unavailable("No update channel configured for this build")
            return
        }
        job?.cancel()
        val previous = state
        job = scope.launch {
            try {
                if (!silent) state = UpdateState.Checking
                val info = withContext(Dispatchers.IO) { fetchManifest(manifestUrl) }
                val now = System.currentTimeMillis()
                lastCheckedAt = now
                prefs.edit().putLong(KEY_CHECKED, now).apply()
                if (info.versionCode <= currentVersionCode) {
                    state = UpdateState.UpToDate(now)
                    return@launch
                }
                state = UpdateState.Available(info)
                Log.i(TAG, "Update available: ${info.versionName} (${info.versionCode})")
                if (autoUpdate) downloadAndInstall(info)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                Log.w(TAG, "Update check failed: ${error.message}")
                if (silent) {
                    state = previous
                } else {
                    state = UpdateState.Failed(error.message ?: "Update check failed")
                }
            }
        }
    }

    /** Manual retry of a check after a failure or an unconfigured channel. */
    fun retryManualCheck() = check(silent = false)

    fun downloadAndInstall(info: UpdateInfo) {
        job?.cancel()
        job = scope.launch {
            try {
                validateInfo(info)
                val target = apkTarget(info.versionCode)
                state = UpdateState.Downloading(info, 0f)
                withContext(Dispatchers.IO) {
                    download(info, target) { fraction, bytes ->
                        state = UpdateState.Downloading(info, fraction, bytes)
                    }
                }
                state = UpdateState.Verifying(info)
                val rejection = withContext(Dispatchers.IO) { verifyPackage(info, target) }
                if (rejection != null) {
                    target.delete()
                    Log.w(TAG, "Rejected update package: $rejection")
                    state = UpdateState.Failed(rejection, info)
                    return@launch
                }
                Log.i(TAG, "Verified update package: ${info.versionName} (${info.versionCode})")
                state = UpdateState.ReadyToInstall(info, target)
                install(info, target)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                Log.w(TAG, "Update download failed: ${error.message}")
                state = UpdateState.Failed(error.message ?: "Download failed", info)
            }
        }
    }

    /** Resume a downloaded package, e.g. after granting install permission. */
    fun installCurrent() {
        val info = when (val s = state) {
            is UpdateState.ReadyToInstall -> s.info to s.file
            is UpdateState.PermissionRequired -> s.info to s.file
            is UpdateState.Installing -> s.info to s.file
            is UpdateState.Available -> {
                downloadAndInstall(s.info)
                return
            }
            else -> null
        } ?: return
        install(info.first, info.second)
    }

    /** Hand the verified APK to the system installer (stays inside the app flow). */
    fun install(info: UpdateInfo, file: File) {
        if (!file.exists()) {
            state = UpdateState.Failed("Update package is missing", info)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !appContext.packageManager.canRequestPackageInstalls()
        ) {
            state = UpdateState.PermissionRequired(info, file)
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${appContext.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                appContext.startActivity(intent)
            } catch (_: Exception) {
                // The Settings row stays actionable: tapping Install retries.
            }
            return
        }
        try {
            val uri = FileProvider.getUriForFile(
                appContext,
                "${appContext.packageName}.updates",
                file
            )
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            state = UpdateState.Installing(info, file)
            Log.i(TAG, "Opening system installer for ${info.versionName}")
            appContext.startActivity(intent)
        } catch (error: Exception) {
            Log.w(TAG, "Could not open installer: ${error.message}")
            state = UpdateState.Failed(
                "Could not open the installer${error.message?.let { ": $it" } ?: ""}",
                info
            )
        }
    }

    fun dispose() {
        job?.cancel()
        scope.cancel()
    }

    private fun apkTarget(versionCode: Int): File {
        // Keep update packages in app-private internal storage rather than
        // shared/external storage; the FileProvider exposes only the single
        // verified file to the installer via a temporary read grant.
        val dir = File(appContext.filesDir, "updates")
        if (!dir.exists()) dir.mkdirs()
        // Remove stale packages from earlier attempts.
        dir.listFiles()?.filter { it.name.startsWith("lattice-update-") }?.forEach { it.delete() }
        return File(dir, "lattice-update-$versionCode.apk")
    }

    private fun fetchManifest(url: String): UpdateInfo {
        val parsed = validateUrl(url)
        val connection = open(parsed.toString())
        val body = try {
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("Update server returned ${connection.responseCode}")
            }
            val declared = connection.contentLengthLong
            if (declared > MAX_MANIFEST_BYTES) {
                throw IllegalStateException("Update manifest is too large")
            }
            val bytes = connection.inputStream.use { input ->
                readBounded(input, MAX_MANIFEST_BYTES, "Update manifest")
            }
            String(bytes, Charsets.UTF_8)
        } finally {
            connection.disconnect()
        }
        val json = JSONObject(body)
        val versionCode = json.optInt("versionCode", 0)
        if (versionCode <= 0) throw IllegalStateException("Update manifest is missing versionCode")
        val versionName = json.optString("versionName", "").trim()
        if (versionName.isBlank()) throw IllegalStateException("Update manifest is missing versionName")
        if (versionName.length > 128) throw IllegalStateException("Update manifest versionName is too long")
        val apkUrl = json.optString("apkUrl", "").trim()
        if (apkUrl.isBlank()) throw IllegalStateException("Update manifest is missing apkUrl")
        // Validate now so a bad manifest fails at check time, and again when the
        // URL is opened (redirects are validated in open()).
        validateUrl(apkUrl)
        val sha256 = json.optString("sha256", "").trim().lowercase()
        if (!SHA256_HEX.matches(sha256)) {
            throw IllegalStateException("Update manifest is missing a valid SHA-256 digest")
        }
        val sizeBytes = json.optLong("sizeBytes", 0L)
        if (sizeBytes <= 0L || sizeBytes > MAX_APK_BYTES) {
            throw IllegalStateException("Update manifest has an invalid package size")
        }
        val rawNotes = json.optString("notes", "").trim()
        if (rawNotes.length > MAX_NOTES_CHARS) {
            throw IllegalStateException("Update manifest notes are too long")
        }
        return UpdateInfo(
            versionCode = versionCode,
            versionName = versionName,
            apkUrl = apkUrl,
            sha256 = sha256,
            notes = rawNotes.takeIf { it.isNotEmpty() },
            sizeBytes = sizeBytes
        )
    }

    private fun validateInfo(info: UpdateInfo) {
        if (info.versionCode <= currentVersionCode) {
            throw IllegalStateException("Update package is not newer than the installed build")
        }
        validateUrl(info.apkUrl)
        if (!SHA256_HEX.matches(info.sha256.lowercase())) {
            throw IllegalStateException("Update manifest is missing a valid SHA-256 digest")
        }
        if (info.sizeBytes <= 0L || info.sizeBytes > MAX_APK_BYTES) {
            throw IllegalStateException("Update manifest has an invalid package size")
        }
    }

    private fun download(
        info: UpdateInfo,
        target: File,
        onProgress: (Float, Long) -> Unit
    ) {
        val partial = File(target.parentFile, target.name + ".part")
        if (partial.exists()) partial.delete()
        val connection = open(info.apkUrl)
        try {
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("Download failed (${connection.responseCode})")
            }
            val declared = connection.contentLengthLong
            if (declared >= 0L && declared != info.sizeBytes) {
                throw IllegalStateException("Download size does not match the update manifest")
            }
            var written = 0L
            var lastReported = 0L
            connection.inputStream.use { input ->
                FileOutputStream(partial).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        written += read
                        if (written > info.sizeBytes) {
                            throw IllegalStateException("Download exceeds the expected package size")
                        }
                        output.write(buffer, 0, read)
                        if (written - lastReported >= 64 * 1024 || written == info.sizeBytes) {
                            lastReported = written
                            val fraction = (written.toFloat() / info.sizeBytes.toFloat()).coerceIn(0f, 1f)
                            onProgress(fraction, written)
                        }
                    }
                    output.fd.sync()
                }
            }
            if (written != info.sizeBytes) {
                throw IllegalStateException("Download ended early ($written of ${info.sizeBytes} bytes)")
            }
            if (!partial.renameTo(target)) {
                partial.copyTo(target, overwrite = true)
                partial.delete()
            }
            onProgress(1f, written)
        } catch (error: Exception) {
            partial.delete()
            target.delete()
            throw error
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Returns null only when the downloaded file is exactly the package named
     * by the manifest and is signed by the same certificate(s) as this app.
     */
    private fun verifyPackage(info: UpdateInfo, file: File): String? {
        if (!file.isFile || file.length() != info.sizeBytes) {
            return "Update package size does not match the manifest"
        }
        val digest = sha256(file)
        if (!digest.equals(info.sha256, ignoreCase = true)) {
            return "Downloaded package failed SHA-256 verification"
        }
        val pm = appContext.packageManager
        val flags = signingFlags()
        val archive = archivePackageInfo(pm, file, flags)
            ?: return "Downloaded file is not a valid Android package"
        if (archive.packageName != appContext.packageName) {
            return "Update package is for a different app"
        }
        val archiveCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archive.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            archive.versionCode.toLong()
        }
        if (archiveCode != info.versionCode.toLong()) {
            return "Update package version does not match the manifest"
        }
        if (archiveCode <= currentVersionCode.toLong()) {
            return "Update package is not newer than the installed build"
        }
        val archiveSigners = signerDigests(archive)
        val installed = installedPackageInfo(pm, flags)
            ?: return "Could not read the installed app signature"
        val installedSigners = signerDigests(installed)
        if (archiveSigners.isEmpty() || installedSigners.isEmpty()) {
            return "Could not verify the update signing certificate"
        }
        if (archiveSigners != installedSigners) {
            return "Update package is signed by a different key"
        }
        return null
    }

    private fun signingFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }

    @Suppress("DEPRECATION")
    private fun archivePackageInfo(pm: PackageManager, file: File, flags: Int): PackageInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(file.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getPackageArchiveInfo(file.absolutePath, flags)
        }

    @Suppress("DEPRECATION")
    private fun installedPackageInfo(pm: PackageManager, flags: Int): PackageInfo? =
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(appContext.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                pm.getPackageInfo(appContext.packageName, flags)
            }
        } catch (_: Exception) {
            null
        }

    private fun signerDigests(packageInfo: PackageInfo): Set<String> {
        val certificates: List<ByteArray> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signing = packageInfo.signingInfo ?: return emptySet()
            val current = signing.apkContentsSigners
            if (current != null && current.isNotEmpty()) {
                current.map { it.toByteArray() }
            } else {
                signing.signingCertificateHistory?.map { it.toByteArray() } ?: emptyList()
            }
        } else {
            @Suppress("DEPRECATION")
            packageInfo.signatures?.map { it.toByteArray() } ?: emptyList()
        }
        return certificates.map { cert ->
            MessageDigest.getInstance("SHA-256").digest(cert)
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private fun readBounded(input: InputStream, limit: Long, what: String): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) throw IllegalStateException("$what exceeds the size limit")
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun open(url: String, redirects: Int = 0): HttpURLConnection {
        if (redirects > 5) throw IllegalStateException("Too many redirects")
        val parsed = validateUrl(url)
        val connection = parsed.openConnection() as HttpURLConnection
        connection.connectTimeout = 12_000
        connection.readTimeout = 25_000
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("Accept", "application/json, application/vnd.android.package-archive, */*")
        connection.setRequestProperty("User-Agent", "Lattice/${BuildConfig.VERSION_NAME}")
        connection.connect()
        val code = connection.responseCode
        if (code in 300..399) {
            val location = connection.getHeaderField("Location")
            connection.disconnect()
            if (location.isNullOrBlank()) throw IllegalStateException("Redirect without a location")
            val next = URL(parsed, location).toString()
            return open(next, redirects + 1)
        }
        return connection
    }

    private fun validateUrl(url: String): URL {
        val parsed = try {
            URL(url)
        } catch (_: Exception) {
            throw IllegalStateException("Invalid update URL")
        }
        val protocol = parsed.protocol.lowercase()
        val host = parsed.host?.lowercase()?.removeSurrounding("[", "]")
        if (host.isNullOrBlank()) throw IllegalStateException("Update URL is missing a host")
        if (!parsed.userInfo.isNullOrEmpty()) {
            throw IllegalStateException("Update URL must not contain credentials")
        }
        when (protocol) {
            "https" -> Unit
            "http" -> if (host !in LOCAL_HTTP_HOSTS) {
                throw IllegalStateException("Update URL must use HTTPS")
            }
            else -> throw IllegalStateException("Unsupported update URL scheme")
        }
        return parsed
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "LatticeUpdater"
        private const val PREFS = "lattice_prefs"
        private const val KEY_AUTO = "auto_update"
        private const val KEY_CHECKED = "last_update_check"
        private const val MAX_MANIFEST_BYTES = 64L * 1024L
        private const val MAX_APK_BYTES = 200L * 1024L * 1024L
        private const val MAX_NOTES_CHARS = 2_000
        private val SHA256_HEX = Regex("^[0-9a-f]{64}$")
        private val LOCAL_HTTP_HOSTS = setOf("localhost", "127.0.0.1", "::1", "10.0.2.2")
    }
}
