package mesh.ui.lattice

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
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
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** One update manifest entry, as published for in-app delivery. */
data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val sha256: String? = null,
    val notes: String? = null,
    val sizeBytes: Long = 0L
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
 * Lattice, verifies its SHA-256 when published, and hands it straight to the
 * system package installer. No browser, no GitHub redirect.
 *
 * Manifest shape:
 * ```json
 * {
 *   "versionCode": 2,
 *   "versionName": "1.1",
 *   "apkUrl": "https://example.org/lattice-1.1.apk",
 *   "sha256": "optional-hex-digest",
 *   "notes": "optional release notes"
 * }
 * ```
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
                if (autoUpdate) downloadAndInstall(info)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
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
                val target = apkTarget(info.versionCode)
                state = UpdateState.Downloading(info, 0f)
                withContext(Dispatchers.IO) {
                    download(manifestUrl = info.apkUrl, target = target) { fraction, bytes ->
                        state = UpdateState.Downloading(info, fraction, bytes)
                    }
                }
                state = UpdateState.Verifying(info)
                val digest = withContext(Dispatchers.IO) { sha256(target) }
                val expected = info.sha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                if (expected != null && expected != digest) {
                    target.delete()
                    state = UpdateState.Failed("Downloaded package failed verification", info)
                    return@launch
                }
                state = UpdateState.ReadyToInstall(info, target)
                install(info, target)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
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
            appContext.startActivity(intent)
        } catch (error: Exception) {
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
        val dir = appContext.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)
            ?: File(appContext.filesDir, "updates").apply { mkdirs() }
        if (!dir.exists()) dir.mkdirs()
        // Remove stale packages from earlier attempts.
        dir.listFiles()?.filter { it.name.startsWith("lattice-update-") }?.forEach { it.delete() }
        return File(dir, "lattice-update-$versionCode.apk")
    }

    private fun fetchManifest(url: String): UpdateInfo {
        val connection = open(url)
        val body = try {
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("Update server returned ${connection.responseCode}")
            }
            connection.inputStream.bufferedReader(Charsets.UTF_8).readText()
        } finally {
            connection.disconnect()
        }
        val json = JSONObject(body)
        val versionCode = json.optInt("versionCode", 0)
        val versionName = json.optString("versionName", "").ifBlank { versionCode.toString() }
        val apkUrl = json.optString("apkUrl", "").trim()
        if (versionCode <= 0) throw IllegalStateException("Update manifest is missing versionCode")
        if (apkUrl.isBlank()) throw IllegalStateException("Update manifest is missing apkUrl")
        val scheme = Uri.parse(apkUrl).scheme?.lowercase()
        if (scheme != "https" && scheme != "http") {
            throw IllegalStateException("Update package URL must use http(s)")
        }
        return UpdateInfo(
            versionCode = versionCode,
            versionName = versionName,
            apkUrl = apkUrl,
            sha256 = json.optString("sha256", "").takeIf { it.isNotBlank() },
            notes = json.optString("notes", "").takeIf { it.isNotBlank() },
            sizeBytes = json.optLong("sizeBytes", 0L)
        )
    }

    private fun download(
        manifestUrl: String,
        target: File,
        onProgress: (Float, Long) -> Unit
    ) {
        val partial = File(target.parentFile, target.name + ".part")
        val connection = open(manifestUrl)
        try {
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("Download failed (${connection.responseCode})")
            }
            val total = connection.contentLengthLong
            var written = 0L
            var lastReported = 0L
            connection.inputStream.use { input ->
                FileOutputStream(partial).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        written += read
                        if (written - lastReported >= 64 * 1024 || (total > 0 && written >= total)) {
                            lastReported = written
                            val fraction = if (total > 0) {
                                (written.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                            } else {
                                0f
                            }
                            onProgress(fraction, written)
                        }
                    }
                    output.fd.sync()
                }
            }
            if (!partial.renameTo(target)) {
                partial.copyTo(target, overwrite = true)
                partial.delete()
            }
            onProgress(1f, written)
        } finally {
            connection.disconnect()
        }
    }

    private fun open(url: String, redirects: Int = 0): HttpURLConnection {
        if (redirects > 5) throw IllegalStateException("Too many redirects")
        val parsed = URL(url)
        if (parsed.protocol != "https" && parsed.protocol != "http") {
            throw IllegalStateException("Unsupported update URL")
        }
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
            val next = if (location.startsWith("http://") || location.startsWith("https://")) {
                location
            } else {
                URL(parsed, location).toString()
            }
            return open(next, redirects + 1)
        }
        return connection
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
        private const val PREFS = "lattice_prefs"
        private const val KEY_AUTO = "auto_update"
        private const val KEY_CHECKED = "last_update_check"
    }
}
