package mesh.ui.lattice

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Edit the local profile created during onboarding: photo, name, about line. */
@Composable
fun ProfileScreen(
    profile: LatticeProfile,
    userId: String,
    store: LatticeProfileStore,
    onSaved: (LatticeProfile) -> Unit,
    onBack: () -> Unit,
    onOpenIdentity: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val haptics = rememberLatticeHaptics()

    var name by remember(profile) { mutableStateOf(profile.displayName) }
    var about by remember(profile) { mutableStateOf(profile.about) }
    var photoPath by remember(profile) { mutableStateOf(profile.photoPath) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    fun pickBitmap(bitmap: Bitmap?) {
        if (bitmap == null) return
        scope.launch {
            busy = true
            val previous = photoPath
            val saved = withContext(Dispatchers.IO) { store.savePhoto(bitmap, previous) }
            busy = false
            if (saved != null) {
                photoPath = saved
                haptics.softTap()
            } else {
                message = "Couldn't save that photo."
            }
        }
    }

    val galleryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                busy = true
                val bitmap = withContext(Dispatchers.IO) {
                    LatticeImageUtils.decodeUri(context, uri, maxDim = 1024)
                }
                busy = false
                if (bitmap != null) pickBitmap(bitmap) else message = "Couldn't open that photo."
            }
        }
    }
    var cameraUri by remember { mutableStateOf<android.net.Uri?>(null) }
    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { saved ->
        val uri = cameraUri
        if (saved && uri != null) {
            scope.launch {
                busy = true
                val bitmap = withContext(Dispatchers.IO) {
                    LatticeImageUtils.decodeUri(context, uri, maxDim = 1024)
                }
                busy = false
                if (bitmap != null) pickBitmap(bitmap) else message = "Couldn't open that photo."
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(LatticeColors.Canvas)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(LatticeShapes.CardSmall)
                    .clickable { onBack() },
                contentAlignment = Alignment.Center
            ) {
                LatticeIcon(
                    glyph = LatticeGlyph.BACK,
                    contentDescription = "Back",
                    tint = LatticeColors.TextPrimary,
                    gradient = false
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "PROFILE / IDENTITY",
                    style = LatticeType.MonoLabel.copy(letterSpacing = 1.4.sp),
                    color = LatticeColors.TextSecondary
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Profile",
                    style = LatticeType.Display.copy(fontSize = 28.sp, lineHeight = 32.sp),
                    color = LatticeColors.TextPrimary
                )
            }
        }
        HairlineDivider()
        Spacer(modifier = Modifier.height(20.dp))

        Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(contentAlignment = Alignment.BottomEnd) {
                InitialsAvatar(
                    name = name.ifBlank { profile.displayName.ifBlank { "Lattice user" } },
                    tone = LatticeColors.Accent,
                    size = 104.dp,
                    photoPath = photoPath
                )
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(LatticeColors.BrandBrush)
                        .border(2.dp, LatticeColors.Canvas, CircleShape)
                        .clickable(enabled = !busy) { runCatching { galleryLauncher.launch("image/*") } },
                    contentAlignment = Alignment.Center
                ) {
                    LatticeIcon(
                        glyph = LatticeGlyph.CAMERA,
                        contentDescription = "Change profile photo",
                        tint = LatticeColors.OnGradient,
                        gradient = false,
                        modifier = Modifier.size(17.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ProfileActionChip("Gallery", LatticeGlyph.GALLERY, !busy) {
                    runCatching { galleryLauncher.launch("image/*") }
                }
                ProfileActionChip("Camera", LatticeGlyph.CAMERA, !busy) {
                    val uri = createCameraCaptureUri(context)
                    if (uri != null) {
                        cameraUri = uri
                        runCatching { cameraLauncher.launch(uri) }
                            .onFailure { message = "No camera app is available." }
                    } else {
                        message = "Camera storage is unavailable."
                    }
                }
                if (photoPath != null) {
                    ProfileActionChip("Remove", LatticeGlyph.CLOSE, !busy) {
                        val old = photoPath
                        photoPath = null
                        if (old != null) runCatching { java.io.File(old).delete() }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(22.dp))
        ProfileFieldLabel("YOUR NAME")
        Spacer(modifier = Modifier.height(6.dp))
        ProfileTextField(
            value = name,
            onValueChange = { name = it.take(48) },
            placeholder = "Your name",
            singleLine = true
        )
        Spacer(modifier = Modifier.height(14.dp))
        ProfileFieldLabel("ABOUT")
        Spacer(modifier = Modifier.height(6.dp))
        ProfileTextField(
            value = about,
            onValueChange = { about = it.take(90) },
            placeholder = LatticeProfileStore.DEFAULT_ABOUT,
            singleLine = true
        )

        Spacer(modifier = Modifier.height(18.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(LatticeShapes.Card)
                .background(LatticeColors.Panel)
                .border(1.dp, LatticeColors.Border, LatticeShapes.Card)
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "LATTICE USER ID",
                    style = LatticeType.MonoLabel.copy(fontSize = 9.sp, letterSpacing = 1.sp),
                    color = LatticeColors.TextTertiary,
                    modifier = Modifier.weight(1f)
                )
                Row(
                    modifier = Modifier
                        .clip(LatticeShapes.Chip)
                        .background(LatticeColors.AccentGhost)
                        .clickable {
                            if (userId.isNotBlank()) {
                                clipboard.setText(AnnotatedString(userId))
                                haptics.softTap()
                                message = "User ID copied"
                            }
                        }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LatticeIcon(
                        glyph = LatticeGlyph.COPY,
                        contentDescription = "Copy user ID",
                        tint = LatticeColors.Accent,
                        gradient = false,
                        modifier = Modifier.size(13.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "COPY",
                        style = LatticeType.MonoLabel.copy(fontSize = 8.5.sp),
                        color = LatticeColors.Accent
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = userId.ifBlank { "Generated once the identity service is ready" },
                style = LatticeType.MonoValue.copy(fontSize = 13.sp),
                color = LatticeColors.TextPrimary
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Derived from this device's Ed25519 identity key. Share it so contacts can recognise you.",
                style = LatticeType.Caption.copy(fontSize = 11.sp),
                color = LatticeColors.TextTertiary
            )
        }

        Spacer(modifier = Modifier.height(14.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .latticeSurface(shape = LatticeShapes.CardSmall, color = LatticeColors.SurfaceLow)
                .clickable { onOpenIdentity() }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LatticeIcon(
                glyph = LatticeGlyph.KEY,
                contentDescription = null,
                tint = LatticeColors.TextSecondary,
                gradient = false,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(text = "Identity & keys", style = LatticeType.ItemTitle.copy(fontSize = 14.sp))
                Text(
                    text = "Safety numbers, QR verification and key backup",
                    style = LatticeType.Caption.copy(fontSize = 11.sp),
                    color = LatticeColors.TextTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            LatticeIcon(
                glyph = LatticeGlyph.CHEVRON,
                contentDescription = null,
                tint = LatticeColors.TextTertiary,
                gradient = false,
                modifier = Modifier.size(18.dp)
            )
        }

        if (message != null) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = message.orEmpty(),
                style = LatticeType.Caption,
                color = LatticeColors.Accent
            )
        }

        Spacer(modifier = Modifier.height(18.dp))
        LatticePrimaryButton(
            label = if (busy) "Saving photo…" else "Save profile",
            glyph = LatticeGlyph.CHECK,
            enabled = !busy && name.trim().isNotEmpty(),
            onClick = {
                val saved = store.save(name, about, photoPath)
                haptics.softTap()
                onSaved(saved)
            },
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(modifier = Modifier.height(28.dp))
    }
}

@Composable
private fun ProfileActionChip(
    label: String,
    glyph: LatticeGlyph,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(LatticeShapes.Pill)
            .background(LatticeColors.Panel)
            .border(1.dp, LatticeColors.Border, LatticeShapes.Pill)
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        LatticeIcon(
            glyph = glyph,
            contentDescription = null,
            tint = if (enabled) LatticeColors.Accent else LatticeColors.TextTertiary,
            gradient = false,
            enabled = enabled,
            modifier = Modifier.size(14.dp)
        )
        Spacer(modifier = Modifier.width(5.dp))
        Text(
            text = label,
            style = LatticeType.Caption.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
            color = if (enabled) LatticeColors.TextSecondary else LatticeColors.TextTertiary
        )
    }
}

@Composable
private fun ProfileFieldLabel(text: String) {
    Text(
        text = text,
        style = LatticeType.MonoLabel.copy(fontSize = 9.sp, letterSpacing = 1.1.sp),
        color = LatticeColors.TextTertiary
    )
}

@Composable
private fun ProfileTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    singleLine: Boolean
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(LatticeShapes.CardSmall)
            .background(LatticeColors.Panel)
            .border(1.dp, LatticeColors.Border, LatticeShapes.CardSmall)
            .padding(horizontal = 14.dp, vertical = 13.dp)
    ) {
        if (value.isEmpty()) {
            // Dark-theme placeholders used the tertiary grey (#5D5D66), which
            // reads as black against the #0B0B0E field. Secondary grey keeps
            // the hint legible without competing with typed text.
            Text(
                text = placeholder,
                style = LatticeType.Body,
                color = LatticeColors.TextSecondary
            )
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = singleLine,
            textStyle = LatticeType.Body.copy(color = LatticeColors.TextPrimary),
            cursorBrush = SolidColor(LatticeColors.Accent),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            modifier = Modifier.fillMaxWidth()
        )
    }
}
