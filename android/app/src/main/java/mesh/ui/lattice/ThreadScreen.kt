package mesh.ui.lattice

import android.Manifest
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mesh.transport.FragmentProgressInfo
import mesh.transport.LiveNode
import mesh.transport.UiMessage
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

/** The hop budget every bundle starts with. */
private const val meshMaxHops = 7

private enum class ComposerPanel { NONE, ATTACH, EMOJI, GIF }

/**
 * Conversation workspace.
 *
 * DTN state stays attached to its message as quiet metadata. There are no
 * separate packet cards competing with the conversation itself.
 *
 * Rich chat payloads (photos, GIF stickers, locations, live location updates)
 * travel inside the existing sealed text body using [LatticePayload]; legacy
 * plain-text messages remain valid and render unchanged.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ThreadScreen(
    title: String,
    node: LiveNode?,
    messages: List<UiMessage>,
    onBack: () -> Unit,
    onSend: (String) -> Unit,
    modifier: Modifier = Modifier,
    avatarPath: String? = null,
    groupStatus: String? = null,
    resolveSender: (ByteArray) -> String? = { null },
    carriersFor: (String) -> Int = { 0 },
    fragment: FragmentProgressInfo? = null,
    onOpenInfo: (() -> Unit)? = null,
    onMessageDeletedLocally: (String) -> Unit = {},
    onNotice: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val haptics = rememberLatticeHaptics()
    val scope = rememberCoroutineScope()
    val mediaStore = remember(context) { LatticeMediaStore(context) }
    val reactionStore = remember(context) { LatticeReactionStore(context) }
    val isGroup = node == null
    val tone = when {
        isGroup -> LatticeColors.AccentSoft
        node!!.connected -> LatticeColors.Accent
        else -> LatticeColors.Amber
    }
    val statusText = when {
        isGroup -> groupStatus ?: "Mesh broadcast · multi-hop"
        node!!.connected -> "Direct link · connected"
        else -> "Store-and-forward · awaiting contact"
    }

    var detailsExpanded by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    var actionTarget by remember { mutableStateOf<UiMessage?>(null) }
    var editingId by remember { mutableStateOf<String?>(null) }
    var viewerPhoto by remember { mutableStateOf<LatticePayload.Content.Photo?>(null) }
    var reactions by remember { mutableStateOf(reactionStore.load()) }
    var cameraUri by remember { mutableStateOf<Uri?>(null) }
    var pendingLocationLive by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    // The manifest counts seconds only while it is open; otherwise a coarse
    // half-minute tick is plenty for live-location expiry and delivery state.
    // This removes the old per-second recomposition of the entire thread.
    val nowMs by produceState(
        initialValue = System.currentTimeMillis(),
        detailsExpanded
    ) {
        while (true) {
            delay(if (detailsExpanded) 1_000L else 30_000L)
            value = System.currentTimeMillis()
        }
    }

    // Control envelopes (live-location pings) stay out of the visible stream.
    val visibleMessages = remember(messages) {
        messages.filter { LatticePayload.isRenderable(it.body) }
    }
    // Reactions sent by the other side are control envelopes too. Apply them in
    // arrival order; the local reaction store owns this device's own choices.
    val remoteReactions: Map<String, List<String>> = remember(messages) {
        val out = mutableMapOf<String, MutableSet<String>>()
        messages.forEach { message ->
            if (message.isOutgoing) return@forEach
            val content = LatticePayload.decode(message.body)
            if (content is LatticePayload.Content.Reaction && content.targetId.isNotBlank()) {
                val set = out.getOrPut(content.targetId) { linkedSetOf() }
                if (content.removed) {
                    set.remove(content.emoji)
                } else if (content.emoji.isNotBlank()) {
                    set.add(content.emoji)
                }
            }
        }
        out.mapValues { it.value.toList() }
    }
    val liveCoords: Map<String, Pair<Double, Double>> = remember(messages) {
        buildMap {
            messages.forEach { message ->
                val content = LatticePayload.decode(message.body)
                if (content is LatticePayload.Content.LiveUpdate) {
                    put(content.liveId, content.lat to content.lng)
                }
            }
        }
    }

    // Find the newest active outgoing live share so this screen keeps sending
    // position updates while it is open (and stops automatically at expiry).
    val activeLive = remember(messages) {
        val current = System.currentTimeMillis()
        messages.lastOrNull { message ->
            val content = LatticePayload.decode(message.body)
            message.isOutgoing &&
                content is LatticePayload.Content.Location &&
                content.live &&
                content.expiresAtMs > current
        }?.let { message ->
            LatticePayload.decode(message.body) as? LatticePayload.Content.Location
        }
    }
    LaunchedEffect(activeLive?.liveId, activeLive?.expiresAtMs) {
        val live = activeLive ?: return@LaunchedEffect
        val liveId = live.liveId ?: return@LaunchedEffect
        while (isActive) {
            delay(20_000L)
            if (System.currentTimeMillis() > live.expiresAtMs) break
            if (!LatticeLocation.hasPermission(context)) break
            LatticeLocation.requestCurrent(
                context,
                onResult = { lat, lng ->
                    onSend(
                        LatticePayload.encode(
                            LatticePayload.Content.LiveUpdate(liveId, lat, lng)
                        )
                    )
                },
                onError = { }
            )
        }
    }

    LaunchedEffect(visibleMessages.size) {
        if (visibleMessages.isNotEmpty()) {
            delay(60)
            val total = listState.layoutInfo.totalItemsCount
            if (total > 0) listState.animateScrollToItem(total - 1)
        }
    }

    fun queueBitmap(bitmap: Bitmap) {
        scope.launch {
            val saved = withContext(Dispatchers.IO) { mediaStore.saveImage(bitmap) }
            if (saved == null) {
                onNotice("PHOTO FAILED • try another image")
            } else {
                val (mediaId, thumbBase64) = saved
                onSend(
                    LatticePayload.encode(
                        LatticePayload.Content.Photo(
                            mediaId = mediaId,
                            thumbBase64 = thumbBase64,
                            width = bitmap.width,
                            height = bitmap.height
                        )
                    )
                )
            }
        }
    }

    val galleryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                onNotice("PREPARING PHOTO…")
                val bitmap = withContext(Dispatchers.IO) {
                    LatticeImageUtils.decodeUri(context, uri, maxDim = 1280)
                }
                if (bitmap != null) queueBitmap(bitmap) else onNotice("COULDN'T OPEN THAT PHOTO")
            }
        }
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { saved ->
        val uri = cameraUri
        if (saved && uri != null) {
            scope.launch {
                onNotice("PREPARING PHOTO…")
                val bitmap = withContext(Dispatchers.IO) {
                    LatticeImageUtils.decodeUri(context, uri, maxDim = 1280)
                }
                if (bitmap != null) queueBitmap(bitmap) else onNotice("COULDN'T OPEN THAT PHOTO")
            }
        }
    }

    fun launchCamera() {
        val uri = createCameraCaptureUri(context)
        if (uri == null) {
            onNotice("CAMERA STORAGE UNAVAILABLE")
            return
        }
        cameraUri = uri
        runCatching { cameraLauncher.launch(uri) }
            .onFailure { onNotice("NO CAMERA APP AVAILABLE") }
    }

    fun performLocationShare(live: Boolean) {
        onNotice("FINDING LOCATION…")
        LatticeLocation.requestCurrent(
            context,
            onResult = { lat, lng ->
                val liveId = if (live) UUID.randomUUID().toString().take(8) else null
                val content = LatticePayload.Content.Location(
                    liveId = liveId,
                    lat = lat,
                    lng = lng,
                    live = live,
                    expiresAtMs = if (live) {
                        System.currentTimeMillis() + LatticeLocation.LIVE_DURATION_MS
                    } else {
                        0L
                    }
                )
                onSend(LatticePayload.encode(content))
            },
            onError = { message ->
                onNotice(message.uppercase(Locale.US))
            }
        )
    }

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val granted = result.values.any { it } || LatticeLocation.hasPermission(context)
        if (granted) {
            performLocationShare(pendingLocationLive)
        } else {
            onNotice("LOCATION PERMISSION NEEDED")
        }
    }

    fun requestLocationShare(live: Boolean) {
        pendingLocationLive = live
        if (LatticeLocation.hasPermission(context)) {
            performLocationShare(live)
        } else {
            runCatching {
                locationPermissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    )
                )
            }.onFailure { onNotice("LOCATION UNAVAILABLE") }
        }
    }

    val carrierCount = remember(messages.size, messages.lastOrNull()?.id) {
        messages.lastOrNull {
            it.isOutgoing && LatticePayload.isRenderable(it.body)
        }?.let { carriersFor(it.id) } ?: 0
    }

    Box(modifier = modifier.fillMaxSize().imePadding()) {
        Column(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(LatticeColors.Canvas)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(LatticeShapes.CardSmall)
                            .clickable {
                                haptics.softTap()
                                onBack()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        LatticeIcon(
                            glyph = LatticeGlyph.BACK,
                            contentDescription = "Back",
                            tint = LatticeColors.TextPrimary,
                            gradient = false,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(2.dp))
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(LatticeShapes.CardSmall)
                            .clickable(enabled = onOpenInfo != null) {
                                haptics.softTap()
                                onOpenInfo?.invoke()
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (node != null) {
                            InitialsAvatar(
                                name = node.nickname,
                                tone = tone,
                                size = 42.dp,
                                online = node.connected,
                                photoPath = avatarPath
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(42.dp)
                                    .clip(LatticeShapes.Card)
                                    .background(LatticeColors.Panel)
                                    .border(
                                        1.dp,
                                        LatticeColors.AccentSoft.copy(alpha = 0.32f),
                                        LatticeShapes.Card
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                LatticeIcon(
                                    glyph = LatticeGlyph.GROUPS,
                                    contentDescription = null,
                                    active = true,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = title,
                                    style = LatticeType.Header.copy(fontSize = 17.sp),
                                    color = LatticeColors.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                if (!isGroup && (node?.trustLevel ?: 0) >= 2) {
                                    Spacer(modifier = Modifier.width(5.dp))
                                    LatticeIcon(
                                        glyph = LatticeGlyph.VERIFIED,
                                        contentDescription = "Verified identity",
                                        tint = LatticeColors.Accent,
                                        gradient = false,
                                        modifier = Modifier.size(15.dp)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = statusText,
                                style = LatticeType.Caption,
                                color = LatticeColors.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (onOpenInfo != null) {
                            LatticeIcon(
                                glyph = LatticeGlyph.CHEVRON,
                                contentDescription = "Open contact info",
                                tint = LatticeColors.TextTertiary,
                                gradient = false,
                                modifier = Modifier
                                    .padding(start = 4.dp, end = 6.dp)
                                    .size(15.dp)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    StatusPill(
                        text = when {
                            isGroup -> "Group"
                            node?.connected == true -> "Nearby"
                            else -> "Waiting"
                        },
                        tone = when {
                            isGroup -> LatticeColors.AccentSoft
                            node?.connected == true -> LatticeColors.Presence
                            else -> LatticeColors.Amber
                        }
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                }
                HairlineDivider()
                ShimmerLine(
                    active = visibleMessages.any { it.isOutgoing && !it.confirmed },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item(key = "privacy-note") {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        LatticeIcon(
                            glyph = LatticeGlyph.LOCK,
                            contentDescription = null,
                            tint = LatticeColors.TextTertiary,
                            gradient = false,
                            modifier = Modifier.size(12.dp)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = "End-to-end encrypted • long-press a message for actions",
                            style = LatticeType.Caption,
                            color = LatticeColors.TextTertiary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (!isGroup && node != null) {
                    item(key = "message-details") {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            MessageDetailsSummary(
                                node = node,
                                expanded = detailsExpanded,
                                carriers = carrierCount,
                                onToggle = { detailsExpanded = !detailsExpanded }
                            )
                            AnimatedVisibility(visible = detailsExpanded) {
                                Column {
                                    Spacer(modifier = Modifier.height(8.dp))
                                    PacketManifest(
                                        node = node,
                                        latestId = visibleMessages.lastOrNull()?.id,
                                        latestTs = visibleMessages.lastOrNull()?.timestampMs,
                                        nowMs = nowMs,
                                        carriers = carrierCount,
                                        fragment = fragment
                                    )
                                }
                            }
                        }
                    }
                }

                if (visibleMessages.isEmpty()) {
                    item(key = "empty-thread") {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 42.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(text = "Start the conversation", style = LatticeType.ItemTitle)
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = if (isGroup) {
                                    "Your message will be delivered to the members of this group."
                                } else {
                                    "If this node is offline, Lattice will deliver your message on your next contact."
                                },
                                style = LatticeType.BodySecondary,
                                color = LatticeColors.TextTertiary,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                } else {
                    var lastDate = ""
                    visibleMessages.forEachIndexed { index, message ->
                        val date = dateLabel(message.timestampMs)
                        if (date != lastDate) {
                            item(key = "date-$date-$index") { DateDivider(date) }
                            lastDate = date
                        }
                        item(key = message.id + message.timestampMs) {
                            MessageBubble(
                                message = message,
                                content = LatticePayload.decode(message.body),
                                nowMs = nowMs,
                                liveCoords = liveCoords,
                                senderName = if (isGroup && !message.isOutgoing) {
                                    resolveSender(message.senderEd)
                                } else {
                                    null
                                },
                                nodeConnected = node?.connected == true,
                                reactions = (
                                    reactions[message.id].orEmpty() +
                                        remoteReactions[message.id].orEmpty()
                                    ).distinct(),
                                mediaStore = mediaStore,
                                onOpenPhoto = { viewerPhoto = it },
                                onLongPress = {
                                    haptics.lightImpact()
                                    actionTarget = message
                                }
                            )
                        }
                    }
                }
            }

            Composer(
                draft = draft,
                editing = editingId != null,
                onCancelEdit = {
                    editingId = null
                    draft = ""
                },
                onDraftChange = { draft = it },
                onPickGallery = { runCatching { galleryLauncher.launch("image/*") }.onFailure { onNotice("NO PHOTO PICKER AVAILABLE") } },
                onPickCamera = { launchCamera() },
                onSendGif = { gif ->
                    onSend(LatticePayload.encode(LatticePayload.Content.Gif(gif.id)))
                },
                onShareLocation = { requestLocationShare(live = false) },
                onShareLiveLocation = { requestLocationShare(live = true) },
                onSend = {
                    val text = draft.trim()
                    if (text.isNotEmpty()) {
                        haptics.softTap()
                        val target = editingId
                        if (target != null) {
                            onSend(
                                LatticePayload.encode(
                                    LatticePayload.Content.Edit(target, text)
                                )
                            )
                            editingId = null
                        } else {
                            onSend(LatticePayload.encodeText(text))
                        }
                        draft = ""
                    }
                }
            )
        }

        // Long-press actions live in their own composable to keep this screen
        // within the Android verifier's method-size limits.
        actionTarget?.let { target ->
            MessageActionSheet(
                target = target,
                reactions = reactions[target.id].orEmpty(),
                onDismiss = { actionTarget = null },
                onReaction = { emoji ->
                    haptics.lightImpact()
                    val adding = emoji !in reactions[target.id].orEmpty()
                    reactions = reactionStore.toggle(target.id, emoji)
                    onSend(
                        LatticePayload.encode(
                            LatticePayload.Content.Reaction(
                                targetId = target.id,
                                emoji = emoji,
                                removed = !adding
                            )
                        )
                    )
                    actionTarget = null
                },
                onCopy = {
                    val text = (
                        LatticePayload.decode(target.body) as? LatticePayload.Content.Text
                        )?.text
                    val copyText = text ?: LatticePayload.preview(target.body)
                    if (!copyText.isNullOrBlank()) {
                        clipboard.setText(AnnotatedString(copyText))
                        onNotice("MESSAGE COPIED")
                    }
                    actionTarget = null
                },
                onEdit = { text ->
                    editingId = target.id
                    draft = text
                    actionTarget = null
                },
                onDelete = {
                    if (target.isOutgoing) {
                        onSend(
                            LatticePayload.encode(
                                LatticePayload.Content.Delete(target.id)
                            )
                        )
                    }
                    onMessageDeletedLocally(target.id)
                    actionTarget = null
                }
            )
        }

        viewerPhoto?.let { photo ->
            PhotoViewerDialog(
                photo = photo,
                mediaStore = mediaStore,
                onDismiss = { viewerPhoto = null }
            )
        }
    }
}

@Composable
private fun MessageActionSheet(
    target: UiMessage,
    reactions: List<String>,
    onDismiss: () -> Unit,
    onReaction: (String) -> Unit,
    onCopy: () -> Unit,
    onEdit: (String) -> Unit,
    onDelete: () -> Unit
) {
    val text = (
        LatticePayload.decode(target.body) as? LatticePayload.Content.Text
        )?.text
    Box(modifier = Modifier.fillMaxSize()) {
    Box(
        modifier = Modifier
            .matchParentSize()
            .background(LatticeColors.Scrim.copy(alpha = 0.34f))
            .clickable(onClick = onDismiss)
    )
    Column(
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(horizontal = 18.dp)
            .padding(bottom = 94.dp)
            .fillMaxWidth()
            .latticeSurface(shape = LatticeShapes.Card, color = LatticeColors.Panel)
            .clickable(enabled = false) {}
            .padding(horizontal = 12.dp, vertical = 12.dp)
    ) {
        Text(
            text = "MESSAGE ACTIONS",
            style = LatticeType.MonoLabel.copy(fontSize = 9.sp, letterSpacing = 1.1.sp),
            color = LatticeColors.TextTertiary
        )
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            LatticeEmojiCatalog.reactions.forEach { emoji ->
                val selected = emoji in reactions
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(
                            if (selected) LatticeColors.AccentGhost else Color.Transparent
                        )
                        .clickable { onReaction(emoji) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(text = emoji, fontSize = 22.sp)
                }
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        HairlineDivider()
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            MessageActionButton("Copy", Modifier.weight(1f), onClick = onCopy)
            if (target.isOutgoing && text != null) {
                MessageActionButton("Edit", Modifier.weight(1f)) { onEdit(text) }
            }
            MessageActionButton("Delete", Modifier.weight(1f), danger = true, onClick = onDelete)
        }
        Text(
            text = "Delete removes it on both devices for sent messages; " +
                "reaction taps toggle locally and for the peer.",
            style = LatticeType.Caption.copy(fontSize = 10.sp),
            color = LatticeColors.TextTertiary
        )
    }
    }
}

@Composable
private fun MessageActionButton(
    label: String,
    modifier: Modifier = Modifier,
    danger: Boolean = false,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val tone = if (danger) LatticeColors.Danger else LatticeColors.Accent
    Box(
        modifier = modifier
            .clip(LatticeShapes.Button)
            .background(
                if (pressed) tone.copy(alpha = 0.16f)
                else LatticeColors.SurfaceHigh
            )
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick
            )
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = LatticeType.Caption.copy(
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            ),
            color = tone
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageBubble(
    message: UiMessage,
    content: LatticePayload.Content,
    nowMs: Long,
    liveCoords: Map<String, Pair<Double, Double>>,
    senderName: String? = null,
    nodeConnected: Boolean = false,
    reactions: List<String> = emptyList(),
    mediaStore: LatticeMediaStore,
    onOpenPhoto: (LatticePayload.Content.Photo) -> Unit = {},
    onLongPress: () -> Unit
) {
    val context = LocalContext.current
    val outgoing = message.isOutgoing
    val targetTone = when {
        !outgoing -> LatticeColors.TextSecondary
        message.confirmed -> LatticeColors.Presence
        else -> LatticeColors.Accent
    }
    val tone by animateColorAsState(
        targetValue = targetTone,
        animationSpec = tween(LatticeMotion.STATUS_MUTATION_MS, easing = LinearEasing),
        label = "bubbleTone"
    )
    val delivery = if (!outgoing) {
        null
    } else {
        when {
            message.confirmed -> DeliveryState.DELIVERED
            message.timestampMs + DTN_BUNDLE_LIFETIME_MS <= nowMs -> DeliveryState.EXPIRED
            nodeConnected -> DeliveryState.SENDING
            else -> DeliveryState.WAITING
        }
    }
    // Controlled radii retain the sender silhouette without the generic pill look.
    val bubbleShape = RoundedCornerShape(
        topStart = 16.dp,
        topEnd = 16.dp,
        bottomStart = if (outgoing) 16.dp else 4.dp,
        bottomEnd = if (outgoing) 4.dp else 16.dp
    )
    val isJumbo = content is LatticePayload.Content.Text &&
        LatticeEmojiText.jumboSizeSp(content.text) != null
    val reactionCounts = reactions
        .groupingBy { it }
        .eachCount()
        .map { ReactionCount(it.key, it.value) }
        .sortedBy { it.emoji }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (outgoing) Arrangement.End else Arrangement.Start
    ) {
        Column(horizontalAlignment = if (outgoing) Alignment.End else Alignment.Start) {
            Column(
                modifier = Modifier
                    .widthIn(max = 302.dp)
                    .clip(bubbleShape)
                    .background(
                        if (outgoing) LatticeColors.BubbleOutgoing else LatticeColors.SurfaceMid
                    )
                    .border(
                        width = 1.dp,
                        brush = if (outgoing) {
                            LatticeColors.BrandBorderBrush
                        } else {
                            SolidColor(LatticeColors.Border)
                        },
                        shape = bubbleShape
                    )
                    .combinedClickable(
                        onClick = {},
                        onLongClick = { onLongPress() }
                    )
                    .padding(
                        horizontal = if (isJumbo) 12.dp else 14.dp,
                        vertical = if (isJumbo) 10.dp else 9.dp
                    )
            ) {
                if (senderName != null) {
                    Text(
                        text = senderName,
                        style = LatticeType.Caption.copy(fontWeight = FontWeight.SemiBold),
                        color = LatticeColors.AccentSoft
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                }
                when (content) {
                    is LatticePayload.Content.Text -> {
                        val jumbo = LatticeEmojiText.jumboSizeSp(content.text)
                        if (jumbo != null) {
                            Text(
                                text = content.text.trim(),
                                fontSize = jumbo.sp,
                                lineHeight = (jumbo * 1.16f).sp,
                                color = LatticeColors.TextPrimary
                            )
                        } else {
                            Text(
                                text = content.text,
                                style = LatticeType.Body,
                                color = LatticeColors.TextPrimary
                            )
                        }
                    }

                    is LatticePayload.Content.Photo -> {
                        ChatPhotoContent(
                            mediaStore = mediaStore,
                            content = content,
                            onClick = { onOpenPhoto(content) }
                        )
                    }

                    is LatticePayload.Content.Gif -> {
                        AnimatedGifSticker(
                            gif = LatticeGifCatalog.find(content.gifId),
                            large = true
                        )
                    }

                    is LatticePayload.Content.Location -> {
                        val live = content.liveId?.let { liveCoords[it] }
                        val effective = if (content.live && live != null) {
                            content.copy(lat = live.first, lng = live.second)
                        } else {
                            content
                        }
                        Column(
                            modifier = Modifier.clickable {
                                LatticeLocation.openMaps(context, effective.lat, effective.lng)
                            }
                        ) {
                            LocationBubbleContent(content = effective, nowMs = nowMs)
                        }
                    }

                    is LatticePayload.Content.LiveUpdate,
                    is LatticePayload.Content.Reaction,
                    is LatticePayload.Content.Edit,
                    is LatticePayload.Content.Delete,
                    is LatticePayload.Content.Profile,
                    is LatticePayload.Content.GroupCreate,
                    is LatticePayload.Content.GroupChat -> Unit
                }
                // Time and a plain-language delivery state stay inside the
                // bubble. Expiry and relay telemetry live in Message details.
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.align(Alignment.End),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = formatClockTime(message.timestampMs),
                        style = LatticeType.Caption.copy(fontSize = 10.sp),
                        color = if (outgoing) tone.copy(alpha = 0.68f) else LatticeColors.TextTertiary
                    )
                    if (delivery != null) {
                        Spacer(modifier = Modifier.width(7.dp))
                        DeliveryIndicator(state = delivery, compact = true, iconOnly = true)
                    }
                }
            }
            if (reactionCounts.isNotEmpty()) {
                ReactionPills(
                    reactions = reactionCounts,
                    outgoing = outgoing,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }
    }
}

private fun dateLabel(timestampMs: Long): String {
    val message = Calendar.getInstance().apply { timeInMillis = timestampMs }
    val today = Calendar.getInstance()
    val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }

    fun sameDay(a: Calendar, b: Calendar): Boolean =
        a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
            a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)

    return when {
        sameDay(message, today) -> "Today"
        sameDay(message, yesterday) -> "Yesterday"
        else -> SimpleDateFormat("d MMMM yyyy", Locale.getDefault()).format(Date(timestampMs))
    }
}

/**
 * A calm, collapsed summary. The packet manifest is one tap below this card,
 * so the default conversation remains a conversation.
 */
@Composable
private fun MessageDetailsSummary(
    node: LiveNode,
    expanded: Boolean,
    carriers: Int,
    onToggle: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .latticeSurface(
                shape = LatticeShapes.CardSmall,
                color = LatticeColors.SurfaceLow
            )
            .clickable { onToggle() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(LatticeShapes.CardSmall)
                .background(LatticeColors.AccentGhost),
            contentAlignment = Alignment.Center
        ) {
            LatticeIcon(
                glyph = LatticeGlyph.LOCK,
                contentDescription = null,
                tint = LatticeColors.Accent,
                gradient = false,
                modifier = Modifier.size(16.dp)
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Message details",
                style = LatticeType.ItemTitle.copy(fontSize = 13.sp)
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "${if (node.connected) "Direct link" else "Store and forward"} · " +
                    "$carriers ${if (carriers == 1) "carrier" else "carriers"}",
                style = LatticeType.Caption.copy(fontSize = 10.5.sp),
                color = LatticeColors.TextTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        LatticeIcon(
            glyph = LatticeGlyph.CHEVRON,
            contentDescription = if (expanded) "Hide message details" else "Show message details",
            tint = LatticeColors.TextTertiary,
            gradient = false,
            modifier = Modifier
                .size(18.dp)
                .graphicsLayer { rotationZ = if (expanded) -90f else 90f }
        )
    }
}

/**
 * The packet manifest.
 *
 * This is the hardware layer of the conversation: what kind of payload this
 * is, what the envelope protects, what state the custody is in and how far it
 * has travelled. Everything here is monospace because none of it is prose.
 */
@Composable
private fun PacketManifest(
    node: LiveNode,
    latestId: String?,
    latestTs: Long?,
    nowMs: Long,
    carriers: Int,
    fragment: FragmentProgressInfo? = null
) {
    val remaining = (latestTs ?: nowMs) + DTN_BUNDLE_LIFETIME_MS - nowMs
    val hops = if (node.connected) 1 else 2
    val direct = node.connected
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(LatticeColors.Amber.copy(alpha = 0.04f))
            .border(1.dp, LatticeColors.Amber.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "[PACKET MANIFEST ID: ${if (latestId != null) shortPacketId(latestId) else "#——"}]",
                style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
                color = LatticeColors.Amber,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "TYPE: ${if (direct) "Encrypted direct message" else "Store-and-forward message"}",
            style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
            color = LatticeColors.TextTertiary
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = "ENVELOPE: Sealed sender · signature inside ciphertext",
            style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
            color = LatticeColors.TextTertiary
        )
        Spacer(modifier = Modifier.height(3.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "STATUS: ${if (direct) "Awaiting recipient acknowledgement" else "Waiting for the next nearby contact"}",
                style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
                color = LatticeColors.Amber,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(8.dp))
            StatusArc(color = LatticeColors.Amber, modifier = Modifier.size(12.dp))
        }
        Spacer(modifier = Modifier.height(7.dp))
        Text(
            text = "HOPS $hops/${meshMaxHops} · MTU 512B · PRIORITY ${if (direct) "NORMAL" else "BULK"}",
            style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
            color = LatticeColors.TextTertiary
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = "CUSTODY ${if (direct) "DIRECT" else "STORE-AND-FORWARD"} · TTL ${formatTtl(remaining)}",
            style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
            color = LatticeColors.Amber
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = "Relays see routing metadata only; they cannot read the sender or body.",
            style = LatticeType.Caption.copy(fontSize = 10.sp),
            color = LatticeColors.TextTertiary
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = "CARRIED BY $carriers ${if (carriers == 1) "PEER" else "PEERS"}",
            style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
            color = LatticeColors.TextTertiary
        )
        if (fragment != null) {
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = "FRAGMENTS ${fragment.received.size}/${fragment.total} RECEIVED • " +
                    "${fragment.missing.size} MISSING",
                style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
                color = LatticeColors.Accent
            )
        }
    }
}

/**
 * A static three-quarter ring.
 *
 * The blueprint draws one next to the manifest status. It is deliberately not
 * animated: the interface uses a 1 px shimmer instead of spinners.
 */
@Composable
private fun StatusArc(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val stroke = 1.8.dp.toPx()
        drawArc(
            color = color,
            startAngle = -40f,
            sweepAngle = 280f,
            useCenter = false,
            topLeft = Offset(stroke / 2f, stroke / 2f),
            size = Size(size.width - stroke, size.height - stroke),
            style = Stroke(width = stroke)
        )
    }
}

@Composable
private fun Composer(
    draft: String,
    editing: Boolean = false,
    onCancelEdit: () -> Unit = {},
    onDraftChange: (String) -> Unit,
    onPickGallery: () -> Unit,
    onPickCamera: () -> Unit,
    onSendGif: (LatticeGif) -> Unit,
    onShareLocation: () -> Unit,
    onShareLiveLocation: () -> Unit,
    onSend: () -> Unit
) {
    val enabled = draft.isNotBlank()
    var panel by remember { mutableStateOf(ComposerPanel.NONE) }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    fun togglePanel(target: ComposerPanel) {
        val next = if (panel == target) ComposerPanel.NONE else target
        panel = next
        if (next != ComposerPanel.NONE) {
            focusManager.clearFocus()
            keyboard?.hide()
        }
    }

    Column(modifier = Modifier.fillMaxWidth().background(LatticeColors.Canvas)) {
        HairlineDivider()

        AnimatedVisibility(visible = editing) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(LatticeColors.AccentGhost)
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "EDITING MESSAGE",
                    style = LatticeType.MonoLabel.copy(fontSize = 9.sp, letterSpacing = 1.sp),
                    color = LatticeColors.Accent,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = onCancelEdit) { Text("Cancel") }
            }
        }

        AnimatedVisibility(visible = panel == ComposerPanel.ATTACH) {
            AttachTray(
                onPickCamera = {
                    panel = ComposerPanel.NONE
                    onPickCamera()
                },
                onPickGallery = {
                    panel = ComposerPanel.NONE
                    onPickGallery()
                },
                onOpenGif = { panel = ComposerPanel.GIF },
                onShareLocation = {
                    panel = ComposerPanel.NONE
                    onShareLocation()
                },
                onShareLiveLocation = {
                    panel = ComposerPanel.NONE
                    onShareLiveLocation()
                }
            )
        }

        AnimatedVisibility(visible = panel == ComposerPanel.GIF) {
            GifTray(
                onSendGif = { gif ->
                    onSendGif(gif)
                    panel = ComposerPanel.NONE
                }
            )
        }

        AnimatedVisibility(visible = panel == ComposerPanel.EMOJI) {
            EmojiTray(onPick = { emoji -> onDraftChange(draft + emoji) })
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(LatticeShapes.CardSmall)
                    .background(
                        if (panel == ComposerPanel.ATTACH) LatticeColors.AccentGhost
                        else Color.Transparent
                    )
                    .clickable { togglePanel(ComposerPanel.ATTACH) },
                contentAlignment = Alignment.Center
            ) {
                LatticeIcon(
                    glyph = LatticeGlyph.ATTACH,
                    contentDescription = if (panel == ComposerPanel.ATTACH) "Close attachments" else "Add attachment",
                    tint = if (panel == ComposerPanel.ATTACH) LatticeColors.Accent else LatticeColors.TextSecondary,
                    active = panel == ComposerPanel.ATTACH,
                    gradient = false,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(modifier = Modifier.width(2.dp))
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(LatticeShapes.Card)
                    .background(LatticeColors.Panel)
                    .border(1.dp, LatticeColors.Border, LatticeShapes.Card)
                    .padding(horizontal = 16.dp, vertical = 11.dp)
            ) {
                if (draft.isEmpty()) {
                    Text(
                        text = "Message",
                        style = LatticeType.Body,
                        color = LatticeColors.TextTertiary
                    )
                }
                BasicTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    textStyle = LatticeType.Body.copy(color = LatticeColors.TextPrimary),
                    cursorBrush = SolidColor(LatticeColors.Accent),
                    maxLines = 4,
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { state ->
                            if (state.isFocused && panel != ComposerPanel.NONE) {
                                panel = ComposerPanel.NONE
                            }
                        }
                )
            }
            Spacer(modifier = Modifier.width(2.dp))
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(LatticeShapes.CardSmall)
                    .background(
                        if (panel == ComposerPanel.EMOJI) LatticeColors.AccentGhost
                        else Color.Transparent
                    )
                    .clickable { togglePanel(ComposerPanel.EMOJI) },
                contentAlignment = Alignment.Center
            ) {
                LatticeIcon(
                    glyph = LatticeGlyph.EMOJI,
                    contentDescription = "Choose emoji",
                    tint = if (panel == ComposerPanel.EMOJI) LatticeColors.Accent else LatticeColors.TextSecondary,
                    active = panel == ComposerPanel.EMOJI,
                    gradient = false,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(modifier = Modifier.width(4.dp))
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(LatticeShapes.Button)
                    .background(
                        if (enabled) LatticeColors.BrandBrush
                        else SolidColor(LatticeColors.SurfaceHigh)
                    )
                    .clickable(enabled = enabled) {
                        onSend()
                        panel = ComposerPanel.NONE
                    },
                contentAlignment = Alignment.Center
            ) {
                LatticeIcon(
                    glyph = LatticeGlyph.SEND,
                    contentDescription = "Send message",
                    tint = if (enabled) LatticeColors.OnGradient else LatticeColors.TextTertiary,
                    gradient = false,
                    enabled = enabled,
                    modifier = Modifier.size(21.dp)
                )
            }
        }
    }
}

@Composable
private fun AttachTray(
    onPickCamera: () -> Unit,
    onPickGallery: () -> Unit,
    onOpenGif: () -> Unit,
    onShareLocation: () -> Unit,
    onShareLiveLocation: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.Top
    ) {
        AttachAction("Camera", LatticeGlyph.CAMERA, Modifier.weight(1f), onPickCamera)
        AttachAction("Gallery", LatticeGlyph.GALLERY, Modifier.weight(1f), onPickGallery)
        AttachAction("GIF", LatticeGlyph.GIF, Modifier.weight(1f), onOpenGif)
        AttachAction("Location", LatticeGlyph.LOCATION, Modifier.weight(1f), onShareLocation)
        AttachAction("Live", LatticeGlyph.LIVE_LOCATION, Modifier.weight(1f), onShareLiveLocation)
    }
}

@Composable
private fun AttachAction(
    label: String,
    glyph: LatticeGlyph,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Column(
        modifier = modifier
            .clip(LatticeShapes.CardSmall)
            .clickable { onClick() }
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(15.dp))
                .background(LatticeColors.AccentGhost)
                .border(
                    1.dp,
                    LatticeColors.Accent.copy(alpha = 0.24f),
                    RoundedCornerShape(15.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            LatticeIcon(
                glyph = glyph,
                contentDescription = label,
                active = true,
                gradient = true,
                modifier = Modifier.size(22.dp)
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = label,
            style = LatticeType.Caption.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium),
            color = LatticeColors.TextSecondary,
            maxLines = 1
        )
    }
}

@Composable
private fun GifTray(onSendGif: (LatticeGif) -> Unit) {
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(LatticeGifCatalog.items, key = { it.id }) { gif ->
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { onSendGif(gif) }
            ) {
                AnimatedGifSticker(gif = gif, large = false)
            }
        }
    }
}

@Composable
private fun EmojiTray(onPick: (String) -> Unit) {
    var categoryIndex by remember { mutableStateOf(0) }
    val categories = LatticeEmojiCatalog.categories
    val emojis = categories.getOrElse(categoryIndex) { categories.first() }.second
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(LatticeColors.SurfaceLow)
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            categories.forEachIndexed { index, (name, _) ->
                val selected = index == categoryIndex
                Box(
                    modifier = Modifier
                        .clip(LatticeShapes.Chip)
                        .background(if (selected) LatticeColors.AccentGhost else Color.Transparent)
                        .border(
                            1.dp,
                            if (selected) LatticeColors.Accent.copy(alpha = 0.35f) else LatticeColors.Border,
                            LatticeShapes.Chip
                        )
                        .clickable { categoryIndex = index }
                        .padding(horizontal = 11.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = name,
                        style = LatticeType.Caption.copy(
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                        ),
                        color = if (selected) LatticeColors.Accent else LatticeColors.TextSecondary
                    )
                }
            }
            Spacer(modifier = Modifier.width(2.dp))
            Text(
                text = "EMOJI-ONLY MESSAGES APPEAR LARGE",
                style = LatticeType.MonoLabel.copy(fontSize = 8.sp, letterSpacing = 0.8.sp),
                color = LatticeColors.TextTertiary,
                maxLines = 1
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        LazyVerticalGrid(
            columns = GridCells.Fixed(8),
            modifier = Modifier.fillMaxWidth().height(116.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            gridItems(emojis) { emoji ->
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(LatticeShapes.CardSmall)
                        .clickable { onPick(emoji) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(text = emoji, fontSize = 23.sp)
                }
            }
        }
    }
}
