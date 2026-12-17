package mesh.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Size
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import mesh.ui.lattice.LatticeColors
import mesh.ui.lattice.LatticeGlyph
import mesh.ui.lattice.LatticeIcon
import mesh.ui.lattice.LatticeMotion
import mesh.ui.lattice.LatticeTheme
import mesh.ui.lattice.LatticeType
import mesh.ui.lattice.rememberLatticeAnimationsEnabled
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * QR Code Scanner using CameraX + ML Kit Barcode Scanning, presented with the
 * Obsidian Grid scanner surface: a dimmed camera canvas, gradient corner
 * brackets, an animated scan sweep and a single quiet instruction card.
 *
 * Scans a Lattice contact QR and returns the decoded text via an activity
 * result; the transport/verification behavior is unchanged.
 */
class QrScannerActivity : ComponentActivity() {

    private lateinit var barcodeScanner: BarcodeScanner
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var previewView: PreviewView
    private var camera: Camera? = null
    private var completed = false

    private val hasPermission = mutableStateOf(false)
    private val flashOn = mutableStateOf(false)
    private val detected = mutableStateOf(false)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            hasPermission.value = true
            startCamera()
        } else {
            Toast.makeText(this, "Camera permission is required for QR scanning", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    companion object {
        const val REQUEST_CODE_PERMISSIONS = 10
        val REQUIRED_PERMISSIONS = arrayOf(Manifest.permission.CAMERA)
        const val EXTRA_SCAN_RESULT = "scan_result"

        fun newIntent(context: Context): Intent =
            Intent(context, QrScannerActivity::class.java)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }

        barcodeScanner = BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .build()
        )
        cameraExecutor = Executors.newSingleThreadExecutor()

        setContent {
            LatticeTheme(darkTheme = true) {
                QrScannerSurface(
                    previewView = previewView,
                    hasPermission = hasPermission.value,
                    flashOn = flashOn.value,
                    detected = detected.value,
                    onClose = { finish() },
                    onToggleFlash = {
                        val next = !flashOn.value
                        flashOn.value = next
                        try {
                            camera?.cameraControl?.enableTorch(next)
                        } catch (_: Exception) {
                        }
                    },
                    onRequestPermission = {
                        permissionLauncher.launch(Manifest.permission.CAMERA)
                    }
                )
            }
        }

        if (allPermissionsGranted()) {
            hasPermission.value = true
            startCamera()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onDestroy() {
        try {
            camera?.cameraControl?.enableTorch(false)
            cameraExecutor.shutdown()
            barcodeScanner.close()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun allPermissionsGranted(): Boolean =
        REQUIRED_PERMISSIONS.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            try {
                val cameraProvider = cameraProviderFuture.get()
                val preview = Preview.Builder()
                    .build()
                    .also { it.setSurfaceProvider(previewView.surfaceProvider) }

                val imageAnalyzer = ImageAnalysis.Builder()
                    .setTargetResolution(Size(1280, 720))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                imageAnalyzer.setAnalyzer(cameraExecutor) { image ->
                    processImage(image)
                }

                val selector = if (cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                    CameraSelector.DEFAULT_BACK_CAMERA
                } else {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                }
                cameraProvider.unbindAll()
                camera = cameraProvider.bindToLifecycle(this, selector, preview, imageAnalyzer)
                camera?.cameraControl?.enableTorch(flashOn.value)
            } catch (exc: Exception) {
                Toast.makeText(this, "Failed to bind camera: ${exc.message}", Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun processImage(image: ImageProxy) {
        val mediaImage = image.image
        if (mediaImage == null) {
            image.close()
            return
        }
        val inputImage = InputImage.fromMediaImage(mediaImage, image.imageInfo.rotationDegrees)
        barcodeScanner.process(inputImage)
            .addOnSuccessListener { barcodes ->
                if (completed) return@addOnSuccessListener
                val rawValue = barcodes.firstNotNullOfOrNull { it.rawValue }
                if (!rawValue.isNullOrEmpty()) {
                    completed = true
                    detected.value = true
                    previewView.postDelayed({ deliverResult(rawValue) }, 180L)
                }
            }
            .addOnFailureListener {
                // Keep scanning.
            }
            .addOnCompleteListener {
                // The ImageProxy must stay open until ML Kit is done with it.
                image.close()
            }
    }

    private fun deliverResult(rawValue: String) {
        if (isFinishing || isDestroyed) return
        val intent = Intent().putExtra(EXTRA_SCAN_RESULT, rawValue)
        setResult(RESULT_OK, intent)
        finish()
    }
}

@Composable
private fun QrScannerSurface(
    previewView: PreviewView,
    hasPermission: Boolean,
    flashOn: Boolean,
    detected: Boolean,
    onClose: () -> Unit,
    onToggleFlash: () -> Unit,
    onRequestPermission: () -> Unit
) {
    val animationsEnabled = rememberLatticeAnimationsEnabled()
    val trainDuration = LatticeMotion.RADAR_DROP_MS * 5

    val transition = rememberInfiniteTransition(label = "scanSweep")
    val sweep by transition.animateFloat(
        initialValue = 0.08f,
        targetValue = 0.92f,
        animationSpec = infiniteRepeatable(
            animation = tween(trainDuration, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "sweepPosition"
    )
    val pulse by transition.animateFloat(
        initialValue = 0.55f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1_200, easing = LatticeMotion.FluidEase),
            repeatMode = RepeatMode.Reverse
        ),
        label = "bracketPulse"
    )

    val bracketTint = if (detected) LatticeColors.Presence else LatticeColors.GradientOrange
    val bracketColors by animateColorAsState(
        targetValue = bracketTint,
        animationSpec = tween(LatticeMotion.STATUS_MUTATION_MS, easing = LatticeMotion.FluidEase),
        label = "bracketTint"
    )
    val gradient = listOf(
        bracketColors.copy(alpha = if (detected) 1f else 0.95f),
        LatticeColors.GradientWarm,
        LatticeColors.GradientEnd
    )

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        if (hasPermission) {
            AndroidView(
                factory = { previewView },
                modifier = Modifier.fillMaxSize()
            )
        }

        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val density = LocalDensity.current
            val screenWidth = maxWidth
            val screenHeight = maxHeight
            val apertureSize = minOf(screenWidth * 0.74f, 300.dp)
            val apertureTop = screenHeight * 0.24f
            val corner = 26.dp
            val arm = 30.dp
            val stroke = 3.5.dp

            // Dimmed surroundings around the aperture, drawn as four panes so
            // the camera stays fully visible inside the window.
            Canvas(modifier = Modifier.fillMaxSize()) {
                val left = (size.width - apertureSize.toPx()) / 2f
                val top = apertureTop.toPx()
                val right = left + apertureSize.toPx()
                val bottom = top + apertureSize.toPx()
                val scrim = Color.Black.copy(alpha = 0.58f)
                drawRect(scrim, Offset.Zero, androidx.compose.ui.geometry.Size(size.width, top))
                drawRect(scrim, Offset(0f, bottom), androidx.compose.ui.geometry.Size(size.width, size.height - bottom))
                drawRect(scrim, Offset(0f, top), androidx.compose.ui.geometry.Size(left, bottom - top))
                drawRect(scrim, Offset(right, top), androidx.compose.ui.geometry.Size(size.width - right, bottom - top))

                val cornerPx = corner.toPx()
                // Soft inner hairline of the aperture.
                drawRoundRect(
                    color = Color.White.copy(alpha = 0.16f),
                    topLeft = Offset(left, top),
                    size = androidx.compose.ui.geometry.Size(apertureSize.toPx(), apertureSize.toPx()),
                    cornerRadius = CornerRadius(cornerPx, cornerPx),
                    style = Stroke(width = 1.dp.toPx())
                )

                // Gradient corner brackets with breathing alpha.
                val armPx = arm.toPx()
                val alpha = if (detected) 1f else if (animationsEnabled) pulse else 0.9f
                val brush = Brush.linearGradient(
                    colors = gradient.map { it.copy(alpha = it.alpha * alpha) },
                    start = Offset(left, top),
                    end = Offset(right, bottom)
                )
                val w = stroke.toPx()
                fun bracket(x: Float, y: Float, dirX: Float, dirY: Float) {
                    // Horizontal arm
                    drawLine(
                        brush = brush,
                        start = Offset(x, y),
                        end = Offset(x + dirX * armPx, y),
                        strokeWidth = w,
                        cap = StrokeCap.Round
                    )
                    // Vertical arm
                    drawLine(
                        brush = brush,
                        start = Offset(x, y),
                        end = Offset(x, y + dirY * armPx),
                        strokeWidth = w,
                        cap = StrokeCap.Round
                    )
                }
                val inset = w / 2f
                bracket(left - inset, top - inset, 1f, 1f)
                bracket(right + inset, top - inset, -1f, 1f)
                bracket(left - inset, bottom + inset, 1f, -1f)
                bracket(right + inset, bottom + inset, -1f, -1f)

                // Animated scan sweep, unless the system asks for less motion.
                if (!detected) {
                    val y = if (animationsEnabled) {
                        top + (apertureSize.toPx() * sweep)
                    } else {
                        top + apertureSize.toPx() * 0.5f
                    }
                    drawLine(
                        brush = Brush.horizontalGradient(
                            colors = listOf(
                                Color.Transparent,
                                LatticeColors.GradientWarm.copy(alpha = 0.9f),
                                LatticeColors.GradientEnd.copy(alpha = 0.9f),
                                Color.Transparent
                            ),
                            startX = left,
                            endX = right
                        ),
                        start = Offset(left, y),
                        end = Offset(right, y),
                        strokeWidth = 2.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }

                if (detected) {
                    drawCircle(
                        color = LatticeColors.Presence.copy(alpha = 0.18f),
                        radius = with(density) { 34.dp.toPx() },
                        center = Offset((left + right) / 2f, (top + bottom) / 2f)
                    )
                }
            }

            // Top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ScannerCircleButton(onClick = onClose, contentDescription = "Close scanner") {
                    LatticeIcon(
                        glyph = LatticeGlyph.BACK,
                        contentDescription = null,
                        tint = Color.White,
                        gradient = false,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "IN-PERSON VERIFICATION",
                        style = LatticeType.MonoLabel.copy(letterSpacing = 1.4.sp),
                        color = Color.White.copy(alpha = 0.72f)
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "Scan QR",
                        style = LatticeType.Header.copy(fontSize = 22.sp),
                        color = Color.White
                    )
                }
                ScannerCircleButton(
                    onClick = onToggleFlash,
                    contentDescription = if (flashOn) "Turn flashlight off" else "Turn flashlight on"
                ) {
                    LatticeIcon(
                        glyph = if (flashOn) LatticeGlyph.FLASH_OFF else LatticeGlyph.FLASH_ON,
                        contentDescription = null,
                        tint = if (flashOn) LatticeColors.GradientWarm else Color.White,
                        active = false,
                        gradient = false,
                        modifier = Modifier.size(21.dp)
                    )
                }
            }

            // Underside instruction card, anchored near the bottom.
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 24.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color(0xD90B0B0E))
                    .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(20.dp))
                    .padding(horizontal = 18.dp, vertical = 16.dp)
            ) {
                if (!hasPermission) {
                    Text(
                        text = "Camera permission needed",
                        style = LatticeType.ItemTitle,
                        color = Color.White
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Lattice only uses the camera while this scanner is open, to read a contact QR.",
                        style = LatticeType.BodySecondary,
                        color = Color.White.copy(alpha = 0.7f)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(LatticeColors.BrandBrush)
                            .clickable { onRequestPermission() }
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                    ) {
                        Text(
                            text = "Allow camera",
                            style = LatticeType.Caption.copy(fontWeight = FontWeight.SemiBold),
                            color = LatticeColors.OnGradient
                        )
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        LatticeIcon(
                            glyph = if (detected) LatticeGlyph.CHECK else LatticeGlyph.QR,
                            contentDescription = null,
                            active = true,
                            gradient = true,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = if (detected) "Code detected" else "Point at a Lattice contact QR",
                            style = LatticeType.ItemTitle.copy(fontSize = 15.sp),
                            color = Color.White
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = if (detected) {
                            "Returning to Lattice to confirm the safety number."
                        } else {
                            "The safety number is compared before anyone is marked verified. Nothing is uploaded."
                        },
                        style = LatticeType.BodySecondary.copy(fontSize = 13.sp),
                        color = Color.White.copy(alpha = 0.68f),
                        textAlign = TextAlign.Start
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "KEYS STAY ON THIS DEVICE",
                        style = LatticeType.MonoLabel.copy(letterSpacing = 1.2.sp),
                        color = LatticeColors.GradientWarm
                    )
                }
            }
        }
    }
}

@Composable
private fun ScannerCircleButton(
    onClick: () -> Unit,
    contentDescription: String,
    content: @Composable () -> Unit
) {
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.42f))
            .border(1.dp, Color.White.copy(alpha = 0.14f), CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(modifier = Modifier.semanticsDescription(contentDescription)) {
            content()
        }
    }
}

private fun Modifier.semanticsDescription(text: String): Modifier =
    semantics { contentDescription = text }
