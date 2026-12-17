package mesh.ui.lattice

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Immersive full-screen photo viewer.
 *
 * One finger pans, pinch zooms, double-tap toggles 1x/2.5x and a tap closes.
 * It loads the stored 1280 px original when available and falls back to the
 * inline transport thumbnail.
 */
@Composable
fun PhotoViewerDialog(
    photo: LatticePayload.Content.Photo,
    mediaStore: LatticeMediaStore,
    onDismiss: () -> Unit
) {
    val image by produceState<androidx.compose.ui.graphics.ImageBitmap?>(
        initialValue = null,
        photo.mediaId
    ) {
        value = withContext(Dispatchers.IO) {
            val file = mediaStore.fileFor(photo.mediaId)
                ?: mediaStore.ensureThumbnail(photo.mediaId, photo.thumbBase64)
            loadViewerBitmap(file)
        }
    }
    var scale by remember { mutableStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var closedByTap by remember { mutableStateOf(false) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .systemBarsPadding()
                .pointerInput(photo.mediaId) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var pan = Offset.Zero
                        var zoom = 1f
                        do {
                            val event = awaitPointerEvent()
                            zoom *= event.calculateZoom()
                            pan += event.calculatePan()
                        } while (event.changes.any { it.pressed })
                        scale = (scale * zoom).coerceIn(1f, 6f)
                        offset = if (scale == 1f) {
                            Offset.Zero
                        } else {
                            offset + pan
                        }
                        if (zoom > 0.98f && zoom < 1.02f &&
                            pan.getDistance() < 4.dp.toPx() &&
                            !closedByTap
                        ) {
                            closedByTap = true
                            onDismiss()
                        } else {
                            closedByTap = false
                        }
                        down.consume()
                    }
                }
                .pointerInput(photo.mediaId) {
                    detectTapGestures(
                        onDoubleTap = { position ->
                            if (scale > 1.1f) {
                                scale = 1f
                                offset = Offset.Zero
                            } else {
                                scale = 2.5f
                                offset = (position - Offset(540f, 960f)) * 0.35f
                            }
                        }
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            val bitmap = image
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = "Full-screen shared photo",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        }
                )
            } else {
                Text(
                    text = "Loading photo…",
                    style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
                    color = Color.White,
                    fontSize = 14.sp
                )
            }
        }
    }
}

private suspend fun loadViewerBitmap(file: File?): androidx.compose.ui.graphics.ImageBitmap? {
    if (file == null || !file.exists()) return null
    return withContext(Dispatchers.IO) {
        LatticeBitmapCache.getOrLoad("${file.absolutePath}:${file.lastModified()}:viewer") {
            LatticeImageUtils.decodeFile(file.absolutePath, maxDim = 2560)
        }
    }?.asImageBitmap()
}
