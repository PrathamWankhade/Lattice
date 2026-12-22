package mesh.ui.lattice

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * First-run flow. Two short pages explain what Lattice is and how delivery
 * works, then the user creates the local identity (name, optional photo and
 * about line). The profile is stored locally and the flow never appears again
 * once completed.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun OnboardingScreen(
    store: LatticeProfileStore,
    userId: String = "",
    onComplete: (LatticeProfile) -> Unit,
    onOpenMigration: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = rememberLatticeHaptics()
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { 3 })
    var name by remember { mutableStateOf("") }
    var about by remember { mutableStateOf("") }
    var photoPath by remember { mutableStateOf<String?>(null) }
    var photoBusy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun picked(bitmap: Bitmap?) {
        if (bitmap == null) return
        scope.launch {
            photoBusy = true
            error = null
            val previous = photoPath
            val saved = withContext(Dispatchers.IO) { store.savePhoto(bitmap, previous) }
            photoBusy = false
            if (saved != null) {
                photoPath = saved
                haptics.softTap()
            } else {
                error = "Couldn't save that photo. Try another one."
            }
        }
    }

    val galleryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                photoBusy = true
                error = null
                val bitmap = withContext(Dispatchers.IO) {
                    LatticeImageUtils.decodeUri(context, uri, maxDim = 1024)
                }
                photoBusy = false
                if (bitmap != null) picked(bitmap) else error = "Couldn't open that photo."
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
                photoBusy = true
                error = null
                val bitmap = withContext(Dispatchers.IO) {
                    LatticeImageUtils.decodeUri(context, uri, maxDim = 1024)
                }
                photoBusy = false
                if (bitmap != null) picked(bitmap) else error = "Couldn't open that photo."
            }
        }
    }

    val page = pagerState.currentPage
    BackHandler(enabled = page > 0) {
        scope.launch { pagerState.animateScrollToPage(page - 1) }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(LatticeColors.Canvas)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (page > 0) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(LatticeShapes.CardSmall)
                        .clickable(enabled = !photoBusy) {
                            haptics.softTap()
                            scope.launch { pagerState.animateScrollToPage(page - 1) }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    LatticeIcon(
                        glyph = LatticeGlyph.BACK,
                        contentDescription = "Previous step",
                        tint = LatticeColors.TextPrimary,
                        gradient = false,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Spacer(modifier = Modifier.width(4.dp))
            }
            LatticeBrand()
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = "STEP ${page + 1} / 3",
                style = LatticeType.MonoLabel.copy(fontSize = 9.sp, letterSpacing = 1.1.sp),
                color = LatticeColors.TextTertiary
            )
        }

        // Step dots
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            repeat(3) { index ->
                val active = index == page
                val width by animateDpAsState(
                    targetValue = if (active) 26.dp else 8.dp,
                    animationSpec = tween(240, easing = LatticeMotion.FluidEase),
                    label = "onboardingDot"
                )
                Box(
                    modifier = Modifier
                        .height(4.dp)
                        .width(width)
                        .clip(CircleShape)
                        .background(
                            if (active) LatticeColors.BrandBrush else SolidColor(LatticeColors.SurfaceHigh)
                        )
                )
            }
        }

        HorizontalPager(
            state = pagerState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            userScrollEnabled = page < 2
        ) { index ->
            when (index) {
                0 -> OnboardingIntroPage(
                    onOpenMigration = {
                        haptics.softTap()
                        onOpenMigration()
                    }
                )
                1 -> OnboardingHowPage()
                else -> OnboardingIdentityPage(
                    name = name,
                    onNameChange = { name = it; error = null },
                    about = about,
                    onAboutChange = { about = it },
                    photoPath = photoPath,
                    photoBusy = photoBusy,
                    userId = userId,
                    error = error,
                    onPickGallery = {
                        haptics.softTap()
                        runCatching { galleryLauncher.launch("image/*") }
                            .onFailure { error = "No photo picker is available." }
                    },
                    onPickCamera = {
                        haptics.softTap()
                        val uri = createCameraCaptureUri(context)
                        if (uri != null) {
                            cameraUri = uri
                            runCatching { cameraLauncher.launch(uri) }
                                .onFailure { error = "No camera app is available." }
                        } else {
                            error = "Camera storage is unavailable."
                        }
                    },
                    onRemovePhoto = {
                        val old = photoPath
                        photoPath = null
                        if (old != null) runCatching { java.io.File(old).delete() }
                    }
                )
            }
        }

        // Bottom action
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (page < 2) {
                LatticePrimaryButton(
                    label = if (page == 0) "How it works" else "Create your identity",
                    glyph = if (page == 0) LatticeGlyph.CHEVRON else LatticeGlyph.PERSON,
                    onClick = {
                        haptics.softTap()
                        scope.launch {
                            pagerState.animateScrollToPage(page + 1)
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                val canCreate = name.trim().isNotEmpty() && !photoBusy
                LatticePrimaryButton(
                    label = when {
                        photoBusy -> "Saving photo…"
                        else -> "Create identity"
                    },
                    glyph = LatticeGlyph.CHECK,
                    enabled = canCreate,
                    onClick = {
                        if (!canCreate) return@LatticePrimaryButton
                        haptics.softTap()
                        val profile = store.completeOnboarding(
                            displayName = name,
                            about = about,
                            photoPath = photoPath
                        )
                        onComplete(profile)
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun OnboardingIntroPage(onOpenMigration: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(164.dp)
                .clip(RoundedCornerShape(44.dp))
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            LatticeColors.Accent.copy(alpha = 0.22f),
                            LatticeColors.AccentGhost,
                            Color.Transparent
                        )
                    )
                ),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .size(112.dp)
                    .clip(RoundedCornerShape(32.dp))
                    .background(LatticeColors.Panel)
                    .border(1.dp, LatticeColors.Accent.copy(alpha = 0.35f), RoundedCornerShape(32.dp)),
                contentAlignment = Alignment.Center
            ) {
                LatticeBrandMark(
                    modifier = Modifier.size(64.dp),
                    contentDescription = "Lattice"
                )
            }
        }
        Spacer(modifier = Modifier.height(22.dp))
        Text(
            text = "Private messaging,\neven offline.",
            style = LatticeType.Display.copy(fontSize = 30.sp, lineHeight = 36.sp),
            color = LatticeColors.TextPrimary,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "Lattice sends end-to-end sealed messages directly between nearby phones over Bluetooth. " +
                "No internet, no mobile data and no account required.",
            style = LatticeType.BodySecondary.copy(fontSize = 15.sp, lineHeight = 22.sp),
            color = LatticeColors.TextSecondary,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(22.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OnboardingPill("No internet", LatticeGlyph.NETWORK)
            OnboardingPill("No account", LatticeGlyph.SHIELD)
            OnboardingPill("Sealed", LatticeGlyph.LOCK)
        }
        Spacer(modifier = Modifier.height(22.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(LatticeShapes.CardSmall)
                .background(LatticeColors.Panel)
                .border(1.dp, LatticeColors.Border, LatticeShapes.CardSmall)
                .clickable { onOpenMigration() }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "Upgrading from Lattice v2.4.0?",
                style = LatticeType.ItemTitle.copy(fontSize = 14.sp),
                color = LatticeColors.TextPrimary
            )
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = "Read the clean-break steps, restore your identity and import your backup",
                style = LatticeType.Caption,
                color = LatticeColors.TextSecondary,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun OnboardingPill(label: String, glyph: LatticeGlyph) {
    Row(
        modifier = Modifier
            .clip(LatticeShapes.Pill)
            .background(LatticeColors.Panel)
            .border(1.dp, LatticeColors.Border, LatticeShapes.Pill)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        LatticeIcon(
            glyph = glyph,
            contentDescription = null,
            tint = LatticeColors.Accent,
            gradient = false,
            modifier = Modifier.size(14.dp)
        )
        Spacer(modifier = Modifier.width(5.dp))
        Text(
            text = label,
            style = LatticeType.Caption.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
            color = LatticeColors.TextSecondary,
            maxLines = 1
        )
    }
}

@Composable
private fun OnboardingHowPage() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 8.dp)
    ) {
        Text(
            text = "How Lattice works",
            style = LatticeType.Display.copy(fontSize = 28.sp, lineHeight = 34.sp),
            color = LatticeColors.TextPrimary
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "Messages hop phone to phone, travelling with people you trust.",
            style = LatticeType.BodySecondary,
            color = LatticeColors.TextSecondary
        )
        Spacer(modifier = Modifier.height(20.dp))
        OnboardingStepCard(
            glyph = LatticeGlyph.NETWORK,
            step = "DISCOVER",
            title = "Find nearby phones",
            body = "Lattice quietly scans for other Lattice devices around you over Bluetooth LE. " +
                "When one is close, a direct encrypted link opens."
        )
        Spacer(modifier = Modifier.height(12.dp))
        OnboardingStepCard(
            glyph = LatticeGlyph.LOCK,
            step = "SEAL",
            title = "Sealed for the recipient",
            body = "Every message and attachment is signed and encrypted on your device. " +
                "Relays only see routing metadata, never the content."
        )
        Spacer(modifier = Modifier.height(12.dp))
        OnboardingStepCard(
            glyph = LatticeGlyph.WAITING,
            step = "CARRY",
            title = "Delivered when paths meet",
            body = "If a friend is out of range, the message waits safely and moves forward " +
                "on the next nearby contact — like a digital relay letter."
        )
        Spacer(modifier = Modifier.height(12.dp))
        OnboardingStepCard(
            glyph = LatticeGlyph.GROUPS,
            step = "CONNECT",
            title = "Chats, groups and rich sharing",
            body = "Send photos, GIFs, emojis, locations and reactions. Create groups for " +
                "field teams, and see every delivery step clearly in the chat."
        )
    }
}

@Composable
private fun OnboardingStepCard(
    glyph: LatticeGlyph,
    step: String,
    title: String,
    body: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .latticeSurface(shape = LatticeShapes.Card, color = LatticeColors.SurfaceLow)
            .padding(14.dp),
        verticalAlignment = Alignment.Top
    ) {
        Box(
            modifier = Modifier
                .size(42.dp)
                .clip(LatticeShapes.CardSmall)
                .background(LatticeColors.AccentGhost),
            contentAlignment = Alignment.Center
        ) {
            LatticeIcon(
                glyph = glyph,
                contentDescription = null,
                active = true,
                gradient = true,
                modifier = Modifier.size(22.dp)
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = step,
                style = LatticeType.MonoLabel.copy(fontSize = 9.sp, letterSpacing = 1.1.sp),
                color = LatticeColors.Accent
            )
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = title,
                style = LatticeType.ItemTitle.copy(fontSize = 15.sp),
                color = LatticeColors.TextPrimary
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = body,
                style = LatticeType.BodySecondary.copy(fontSize = 13.sp, lineHeight = 19.sp),
                color = LatticeColors.TextSecondary
            )
        }
    }
}

@Composable
private fun OnboardingIdentityPage(
    name: String,
    onNameChange: (String) -> Unit,
    about: String,
    onAboutChange: (String) -> Unit,
    photoPath: String?,
    photoBusy: Boolean,
    userId: String,
    error: String?,
    onPickGallery: () -> Unit,
    onPickCamera: () -> Unit,
    onRemovePhoto: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "Create your identity",
            style = LatticeType.Display.copy(fontSize = 25.sp, lineHeight = 30.sp),
            color = LatticeColors.TextPrimary,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(5.dp))
        Text(
            text = "This is how you appear in chats on this device.",
            style = LatticeType.BodySecondary.copy(fontSize = 13.sp),
            color = LatticeColors.TextSecondary,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(18.dp))

        Box(contentAlignment = Alignment.BottomEnd) {
            InitialsAvatar(
                name = name.ifBlank { "Lattice user" },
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
                    .clickable(enabled = !photoBusy) { onPickGallery() },
                contentAlignment = Alignment.Center
            ) {
                LatticeIcon(
                    glyph = LatticeGlyph.CAMERA,
                    contentDescription = "Add profile photo",
                    tint = LatticeColors.OnGradient,
                    gradient = false,
                    modifier = Modifier.size(17.dp)
                )
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OnboardingPhotoAction(
                label = if (photoPath == null) "Choose photo" else "Change photo",
                glyph = LatticeGlyph.GALLERY,
                enabled = !photoBusy,
                onClick = onPickGallery
            )
            OnboardingPhotoAction(
                label = "Camera",
                glyph = LatticeGlyph.CAMERA,
                enabled = !photoBusy,
                onClick = onPickCamera
            )
            if (photoPath != null) {
                OnboardingPhotoAction(
                    label = "Remove",
                    glyph = LatticeGlyph.CLOSE,
                    enabled = !photoBusy,
                    onClick = onRemovePhoto
                )
            }
        }

        Spacer(modifier = Modifier.height(20.dp))
        OnboardingFieldLabel("YOUR NAME")
        Spacer(modifier = Modifier.height(6.dp))
        OnboardingTextField(
            value = name,
            onValueChange = { onNameChange(it.take(48)) },
            placeholder = "e.g. Pratham",
            singleLine = true
        )
        Spacer(modifier = Modifier.height(14.dp))
        OnboardingFieldLabel("ABOUT  ·  OPTIONAL")
        Spacer(modifier = Modifier.height(6.dp))
        OnboardingTextField(
            value = about,
            onValueChange = { onAboutChange(it.take(90)) },
            placeholder = LatticeProfileStore.DEFAULT_ABOUT,
            singleLine = true
        )

        if (userId.isNotBlank()) {
            Spacer(modifier = Modifier.height(14.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(LatticeShapes.CardSmall)
                    .background(LatticeColors.Panel)
                    .border(1.dp, LatticeColors.Border, LatticeShapes.CardSmall)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                LatticeIcon(
                    glyph = LatticeGlyph.SHIELD,
                    contentDescription = null,
                    tint = LatticeColors.Presence,
                    gradient = false,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(9.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "YOUR LATTICE ID",
                        style = LatticeType.MonoLabel.copy(fontSize = 8.5.sp, letterSpacing = 1.sp),
                        color = LatticeColors.TextTertiary
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = userId,
                        style = LatticeType.MonoValue.copy(fontSize = 12.sp),
                        color = LatticeColors.TextPrimary
                    )
                }
            }
        }

        if (error != null) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = error,
                style = LatticeType.Caption,
                color = LatticeColors.Danger,
                textAlign = TextAlign.Center
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "Your identity keys are protected by Android Keystore (hardware-backed where available). " +
                "You can export or restore them later in Settings.",
            style = LatticeType.Caption.copy(fontSize = 11.sp),
            color = LatticeColors.TextTertiary,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(8.dp))
    }
}

@Composable
private fun OnboardingPhotoAction(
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
            color = if (enabled) LatticeColors.TextSecondary else LatticeColors.TextTertiary,
            maxLines = 1
        )
    }
}

@Composable
private fun OnboardingFieldLabel(text: String) {
    Text(
        text = text,
        style = LatticeType.MonoLabel.copy(fontSize = 9.sp, letterSpacing = 1.1.sp),
        color = LatticeColors.TextTertiary,
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun OnboardingTextField(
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
