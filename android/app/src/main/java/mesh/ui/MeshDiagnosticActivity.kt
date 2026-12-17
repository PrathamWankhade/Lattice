package mesh.ui

import android.Manifest
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import mesh.app.BuildConfig
import mesh.transport.MeshForegroundService
import mesh.ui.lattice.LatticeApp
import mesh.ui.lattice.LatticeLauncherIcon
import mesh.ui.lattice.LatticeTheme
import mesh.ui.lattice.LatticeThemeMode
import mesh.ui.lattice.LatticeThemePrefs
import mesh.ui.lattice.applyLatticePalette

class MeshDiagnosticActivity : ComponentActivity() {

    private var meshService: MeshForegroundService? = null
    private var serviceBound = false
    private var serviceStarted = false

    /** One-shot `adb` test message: recipient hex (optional) + body. */
    private var pendingSend: Pair<String?, String>? = null

    private val boundState = mutableStateOf(false)
    private val refreshState = mutableStateOf(0)
    private val statusState = mutableStateOf("Starting...")
    private val themeModeState = mutableStateOf(LatticeThemeMode.SYSTEM)
    private val openPeerHexState = mutableStateOf<String?>(null)
    private val openGroupIdState = mutableStateOf<String?>(null)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            val binder = service as MeshForegroundService.LocalBinder
            meshService = binder.service
            serviceBound = true
            boundState.value = true
            statusState.value = "Connected"
            refreshState.value++
            trySendPendingMessage()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            serviceBound = false
            boundState.value = false
            statusState.value = "Service disconnected"
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        startMeshService()
    }

    private val qrScanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val scanData = result.data?.getStringExtra(QrScannerActivity.EXTRA_SCAN_RESULT)
            if (!scanData.isNullOrBlank()) {
                handleQrScanResult(scanData)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)

        themeModeState.value = LatticeThemePrefs.loadMode(this)
        // Snap the token holder before the first composition so the very first
        // frame already uses the resolved appearance (no dark flash in light mode).
        applyLatticePalette(LatticeThemePrefs.resolveDark(this, themeModeState.value))

        pendingSend = if (BuildConfig.DEBUG) {
            intent?.getStringExtra(EXTRA_SEND_BODY)?.let { body ->
                intent.getStringExtra(EXTRA_SEND_TO) to body
            }
        } else {
            null
        }
        openPeerHexState.value = intent?.getStringExtra(
            MeshForegroundService.EXTRA_OPEN_PEER_HEX
        )?.takeIf { it.isNotBlank() }
        openGroupIdState.value = intent?.getStringExtra(
            MeshForegroundService.EXTRA_OPEN_GROUP_ID
        )?.takeIf { it.isNotBlank() }

        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startMeshService()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }

        setContent {
            val mode = themeModeState.value
            val darkTheme = LatticeThemePrefs.resolveDark(this, mode)
            androidx.compose.runtime.LaunchedEffect(darkTheme) {
                LatticeLauncherIcon.sync(this@MeshDiagnosticActivity.applicationContext, darkTheme)
            }
            LatticeTheme(darkTheme = darkTheme) {
                LatticeApp(
                    bound = boundState.value,
                    service = meshService,
                    status = statusState.value,
                    refreshKey = refreshState.value,
                    onScanQr = { qrScanLauncher.launch(QrScannerActivity.newIntent(this)) },
                    onRefreshRequest = { refreshState.value++ },
                    demo = BuildConfig.DEBUG && intent.getBooleanExtra("lattice_demo", false),
                    demoEmpty = BuildConfig.DEBUG && intent.getBooleanExtra("lattice_demo_empty", false),
                    themeMode = mode,
                    onThemeModeChange = { next ->
                        LatticeThemePrefs.saveMode(this, next)
                        themeModeState.value = next
                    },
                    updateManifestUrl = BuildConfig.UPDATE_MANIFEST_URL,
                    openPeerHex = openPeerHexState.value,
                    onOpenPeerHandled = { openPeerHexState.value = null },
                    openGroupId = openGroupIdState.value,
                    onOpenGroupHandled = { openGroupIdState.value = null }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        LatticeLauncherIcon.sync(
            applicationContext,
            LatticeThemePrefs.resolveDark(this, themeModeState.value)
        )
    }

    override fun onDestroy() {
        if (serviceBound) {
            unbindService(serviceConnection)
            serviceBound = false
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingSend = if (BuildConfig.DEBUG) {
            intent.getStringExtra(EXTRA_SEND_BODY)?.let { body ->
                intent.getStringExtra(EXTRA_SEND_TO) to body
            }
        } else {
            null
        }
        intent.getStringExtra(MeshForegroundService.EXTRA_OPEN_PEER_HEX)
            ?.takeIf { it.isNotBlank() }
            ?.let { openPeerHexState.value = it }
        intent.getStringExtra(MeshForegroundService.EXTRA_OPEN_GROUP_ID)
            ?.takeIf { it.isNotBlank() }
            ?.let { openGroupIdState.value = it }
        trySendPendingMessage()
    }

    /**
     * Debug-only `adb` driver used by the on-device test runbook:
     *
     *   adb shell am start -n mesh.app/mesh.ui.MeshDiagnosticActivity \\
     *     --es send_body "hello from note8" [--es send_to <ed25519 hex>]
     *
     * With no `send_to` the first connected peer is used. Waits up to 30 s for
     * the link and the signed presence beacon that carries the X25519 key.
     */
    private fun trySendPendingMessage() {
        if (!BuildConfig.DEBUG) return
        val pending = pendingSend ?: return
        val service = meshService ?: return
        pendingSend = null
        lifecycleScope.launch {
            repeat(30) {
                val targetHex = pending.first
                val node = service.nodesState.value.firstOrNull { node ->
                    node.peerEd.size == 32 &&
                        (targetHex == null || bytesToHex(node.peerEd).equals(targetHex, true))
                }
                if (node != null && node.peerX.size == 32 && node.peerX.any { it != 0.toByte() }) {
                    val ok = service.sendDirectMessage(
                        node.peerEd,
                        node.peerX,
                        pending.second.toByteArray(Charsets.UTF_8)
                    )
                    Log.i(
                        SEND_TAG,
                        "ADB SEND ok=$ok to=${node.nickname} body=${pending.second}"
                    )
                    return@launch
                }
                delay(1_000L)
            }
            Log.w(SEND_TAG, "ADB SEND gave up: no eligible peer")
        }
    }

    private fun requiredPermissions(): List<String> {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions += Manifest.permission.BLUETOOTH_SCAN
            permissions += Manifest.permission.BLUETOOTH_CONNECT
            permissions += Manifest.permission.BLUETOOTH_ADVERTISE
        } else {
            permissions += Manifest.permission.ACCESS_FINE_LOCATION
        }
        permissions += Manifest.permission.CAMERA
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions += Manifest.permission.POST_NOTIFICATIONS
        }
        return permissions
    }

    private fun startMeshService() {
        if (serviceStarted) return
        serviceStarted = true

        val intent = Intent(this, MeshForegroundService::class.java)
        ContextCompat.startForegroundService(this, intent)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        statusState.value = "Starting BLE service..."
    }

    /**
     * QR format: `lattice:<ed25519-hex>:<safety-number-hex>`.
     * The safety number is symmetric, so both phones compute the same value.
     */
    private fun handleQrScanResult(scanData: String) {
        val payload = scanData.trim()
            .removePrefix(QR_PREFIX)
            .removePrefix(QR_PREFIX_LEGACY)
        val parts = payload.split(":")
        val theirEd = hexToBytes(parts.getOrNull(0) ?: "")
        if (theirEd.size != 32) {
            showMessage("Invalid QR code", "This does not look like a Lattice QR code.")
            return
        }

        val service = meshService
        if (service == null) {
            showMessage("Service not ready", "Wait for the mesh service to connect, then scan again.")
            return
        }

        val ourKey = service.ourPublicKey()
        if (theirEd.contentEquals(ourKey)) {
            showMessage("That is your own QR code", "Scan the other phone's QR code instead.")
            return
        }

        val scannedSafety = parts.getOrNull(1)
            ?.let { hexToBytes(it) }
            ?.takeIf { it.size >= 8 }
        val ourSafety = service.computeSafetyNumber(theirEd)
        val matches = scannedSafety == null || scannedSafety.contentEquals(ourSafety)
        val peer = service.getPeers().firstOrNull { it.peerEd.contentEquals(theirEd) }
        val liveNode = service.nodesState.value.firstOrNull {
            it.peerEd.size == 32 && it.peerEd.contentEquals(theirEd)
        }

        val message = buildString {
            append("Ed25519: ${bytesToHex(theirEd).take(16)}...\n")
            append("Safety number: ${formatSafetyNumber(ourSafety)}\n")
            if (!matches) {
                append("\nWARNING: the safety number in the QR code does not match.\n")
            }
            when {
                liveNode != null -> append("\nPeer: ${liveNode.nickname}")
                peer == null -> append(
                    "\nThis peer has not been seen over BLE yet. Bring the devices " +
                        "close together; the chat opens after its signed beacon arrives."
                )
                else -> append("\nPeer: ${peer.nickname}")
            }
        }

        AlertDialog.Builder(this)
            .setTitle(if (matches) "Verify and open chat?" else "Safety number mismatch")
            .setMessage(message)
            .setPositiveButton(if (matches) "Open chat" else "OK") { _, _ ->
                if (!matches) return@setPositiveButton
                if (peer != null && peer.peerX.size == 32 &&
                    peer.peerX.any { it != 0.toByte() }
                ) {
                    service.meshNode?.upsertPeer(
                        peer.peerEd,
                        peer.peerX,
                        peer.nickname,
                        1,
                        System.currentTimeMillis()
                    )
                    service.refreshNodes()
                }
                // Remember the scan even when the peer is not adjacent yet;
                // LatticeApp opens the thread when its signed beacon arrives.
                openPeerHexState.value = bytesToHex(theirEd)
                refreshState.value++
            }
            .setNeutralButton(if (matches && peer != null) "Mark verified" else null) { _, _ ->
                if (matches && peer != null) {
                    service.verifyPeer(peer)
                    refreshState.value++
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showMessage(title: String, message: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("OK", null)
            .show()
    }

    companion object {
        private const val SEND_TAG = "OneBitMeshBLE"
        private const val EXTRA_SEND_TO = "send_to"
        private const val EXTRA_SEND_BODY = "send_body"
    }
}
