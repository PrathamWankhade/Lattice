package mesh.ui.lattice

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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import mesh.transport.LiveNode
import mesh.ui.formatSafetyNumber

/**
 * WhatsApp-style contact sheet reached by tapping the chat header. Shows the
 * avatar, display name, about line, stable Lattice user ID, safety number,
 * verification state and a direct way back into the conversation.
 */
@Composable
fun ContactInfoScreen(
    node: LiveNode?,
    name: String,
    about: String,
    photoPath: String? = null,
    safetyNumber: ByteArray,
    messageCount: Int,
    mediaCount: Int,
    onBack: () -> Unit,
    onMessage: () -> Unit,
    onVerify: () -> Unit,
    onRevoke: () -> Unit,
    modifier: Modifier = Modifier
) {
    val clipboard = LocalClipboardManager.current
    val haptics = rememberLatticeHaptics()
    val peerEd = node?.peerEd
    val userId = LatticeUserId.display(peerEd)
    val hasId = LatticeUserId.of(peerEd).isNotBlank()
    val verified = (node?.trustLevel ?: 0) >= 2
    val tone = when {
        node?.connected == true -> LatticeColors.Accent
        node?.hasLiveSignal == true -> LatticeColors.AccentSoft
        else -> LatticeColors.TextSecondary
    }
    var notice by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(LatticeColors.Canvas)
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp),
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
                    contentDescription = "Back to chat",
                    tint = LatticeColors.TextPrimary,
                    gradient = false
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "CONTACT / INFO",
                    style = LatticeType.MonoLabel.copy(letterSpacing = 1.4.sp),
                    color = LatticeColors.TextSecondary
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Contact info",
                    style = LatticeType.Display.copy(fontSize = 26.sp, lineHeight = 30.sp),
                    color = LatticeColors.TextPrimary
                )
            }
        }
        HairlineDivider()

        Spacer(modifier = Modifier.height(22.dp))
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            InitialsAvatar(
                name = name,
                tone = tone,
                size = 112.dp,
                online = node?.connected == true,
                photoPath = photoPath
            )
            Spacer(modifier = Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = name,
                    style = LatticeType.Display.copy(fontSize = 24.sp, lineHeight = 28.sp),
                    color = LatticeColors.TextPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
                if (verified) {
                    Spacer(modifier = Modifier.width(6.dp))
                    LatticeIcon(
                        glyph = LatticeGlyph.VERIFIED,
                        contentDescription = "Verified contact",
                        tint = LatticeColors.Accent,
                        gradient = false,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(5.dp))
            Text(
                text = when {
                    node == null -> "Not seen on the mesh yet"
                    node.connected -> "Connected now · direct link"
                    node.hasLiveSignal -> "Nearby · establishing link"
                    else -> "Last seen ${formatRelativeTime(node.lastSeenAt)} · store-and-forward"
                },
                style = LatticeType.Caption.copy(fontSize = 11.5.sp),
                color = if (node?.connected == true) LatticeColors.Presence else LatticeColors.TextTertiary,
                textAlign = TextAlign.Center
            )
        }

        Spacer(modifier = Modifier.height(18.dp))
        InfoCard(label = "ABOUT") {
            Text(
                text = about.ifBlank { "On the Lattice mesh" },
                style = LatticeType.Body.copy(fontSize = 14.sp),
                color = LatticeColors.TextPrimary
            )
        }

        Spacer(modifier = Modifier.height(12.dp))
        InfoCard(label = "LATTICE USER ID") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = userId,
                    style = LatticeType.MonoValue.copy(fontSize = 14.sp),
                    color = LatticeColors.TextPrimary,
                    modifier = Modifier.weight(1f)
                )
                if (hasId) {
                    Row(
                        modifier = Modifier
                            .clip(LatticeShapes.Chip)
                            .background(LatticeColors.AccentGhost)
                            .clickable {
                                clipboard.setText(AnnotatedString(userId))
                                haptics.softTap()
                                notice = "User ID copied"
                            }
                            .padding(horizontal = 9.dp, vertical = 5.dp),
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
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Stable ID derived from $name's public identity key.",
                style = LatticeType.Caption.copy(fontSize = 11.sp),
                color = LatticeColors.TextTertiary
            )
        }

        Spacer(modifier = Modifier.height(12.dp))
        InfoCard(label = "SAFETY NUMBER") {
            Text(
                text = if (safetyNumber.isNotEmpty()) {
                    formatSafetyNumber(safetyNumber)
                } else {
                    "Available after the first nearby contact"
                },
                style = LatticeType.MonoValue.copy(fontSize = 13.sp, lineHeight = 19.sp),
                color = LatticeColors.TextPrimary
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Compare this number in person or scan the contact's QR code to verify their identity.",
                style = LatticeType.Caption.copy(fontSize = 11.sp),
                color = LatticeColors.TextTertiary
            )
            Spacer(modifier = Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                LatticeIcon(
                    glyph = LatticeGlyph.VERIFIED,
                    contentDescription = null,
                    tint = if (verified) LatticeColors.Presence else LatticeColors.Amber,
                    gradient = false,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (verified) "Verified identity" else "Not verified yet (trust on first use)",
                    style = LatticeType.Caption.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
                    color = if (verified) LatticeColors.Presence else LatticeColors.Amber,
                    modifier = Modifier.weight(1f)
                )
                if (node != null) {
                    Text(
                        text = if (verified) "REVOKE" else "VERIFY",
                        style = LatticeType.MonoLabel.copy(fontSize = 9.sp, letterSpacing = 0.8.sp),
                        color = if (verified) LatticeColors.Danger else LatticeColors.Accent,
                        modifier = Modifier
                            .clip(LatticeShapes.Chip)
                            .clickable {
                                haptics.softTap()
                                if (verified) {
                                    onRevoke()
                                    notice = "Verification revoked"
                                } else {
                                    onVerify()
                                    notice = "Contact verified"
                                }
                            }
                            .padding(horizontal = 9.dp, vertical = 5.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            InfoStat(
                label = "MESSAGES",
                value = messageCount.toString(),
                modifier = Modifier.weight(1f)
            )
            InfoStat(
                label = "PHOTOS & GIFS",
                value = mediaCount.toString(),
                modifier = Modifier.weight(1f)
            )
        }

        if (notice != null) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = notice.orEmpty(),
                style = LatticeType.Caption,
                color = LatticeColors.Accent,
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center
            )
        }

        Spacer(modifier = Modifier.height(20.dp))
        LatticePrimaryButton(
            label = "Message $name",
            glyph = LatticeGlyph.CHATS,
            onClick = {
                haptics.softTap()
                onMessage()
            },
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(modifier = Modifier.height(28.dp))
    }
}

@Composable
private fun InfoCard(label: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(LatticeShapes.Card)
            .background(LatticeColors.Panel)
            .border(1.dp, LatticeColors.Border, LatticeShapes.Card)
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Text(
            text = label,
            style = LatticeType.MonoLabel.copy(fontSize = 9.sp, letterSpacing = 1.sp),
            color = LatticeColors.TextTertiary
        )
        Spacer(modifier = Modifier.height(6.dp))
        content()
    }
}

@Composable
private fun InfoStat(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(LatticeShapes.Card)
            .background(LatticeColors.Panel)
            .border(1.dp, LatticeColors.Border, LatticeShapes.Card)
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Text(
            text = label,
            style = LatticeType.MonoLabel.copy(fontSize = 8.5.sp, letterSpacing = 1.sp),
            color = LatticeColors.TextTertiary
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = value,
            style = LatticeType.MonoLarge.copy(fontSize = 20.sp),
            color = LatticeColors.TextPrimary
        )
    }
}

/** Group info sheet: name, member list and a shortcut back into the group chat. */
@Composable
fun GroupInfoScreen(
    groupName: String,
    groupId: String,
    members: List<LiveNode>,
    totalMembers: Int,
    messageCount: Int,
    mediaCount: Int,
    onBack: () -> Unit,
    onMessage: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isDefault = groupId == LatticeGroupStore.DEFAULT_GROUP_ID
    val clipboard = LocalClipboardManager.current
    val haptics = rememberLatticeHaptics()
    var notice by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(LatticeColors.Canvas)
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp),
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
                    contentDescription = "Back to group",
                    tint = LatticeColors.TextPrimary,
                    gradient = false
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "GROUP / INFO",
                    style = LatticeType.MonoLabel.copy(letterSpacing = 1.4.sp),
                    color = LatticeColors.TextSecondary
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Group info",
                    style = LatticeType.Display.copy(fontSize = 26.sp, lineHeight = 30.sp),
                    color = LatticeColors.TextPrimary
                )
            }
        }
        HairlineDivider()

        Spacer(modifier = Modifier.height(22.dp))
        Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                modifier = Modifier
                    .size(104.dp)
                    .clip(RoundedCornerShape(28.dp))
                    .background(LatticeColors.AccentGhost)
                    .border(1.dp, LatticeColors.Accent.copy(alpha = 0.35f), RoundedCornerShape(28.dp)),
                contentAlignment = Alignment.Center
            ) {
                LatticeIcon(
                    glyph = LatticeGlyph.GROUPS,
                    contentDescription = null,
                    active = true,
                    gradient = true,
                    modifier = Modifier.size(46.dp)
                )
            }
            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = groupName,
                style = LatticeType.Display.copy(fontSize = 24.sp, lineHeight = 28.sp),
                color = LatticeColors.TextPrimary,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = if (isDefault) {
                    "Mesh broadcast · ${memberCountLabel(totalMembers)}"
                } else {
                    "Group · ${memberCountLabel(totalMembers)}"
                },
                style = LatticeType.Caption,
                color = LatticeColors.TextTertiary
            )
        }

        Spacer(modifier = Modifier.height(18.dp))
        InfoCard(label = "ABOUT THIS GROUP") {
            Text(
                text = if (isDefault) {
                    "Operation Alpha is the built-in mesh-wide broadcast. Messages are sealed " +
                        "individually for every connected device and delivered when paths meet."
                } else {
                    "A group conversation on Lattice. Each message is encrypted " +
                        "individually for the selected member devices and progresses across " +
                        "the mesh until delivered. There is no group key ratchet or MLS."
                },
                style = LatticeType.BodySecondary.copy(fontSize = 13.sp, lineHeight = 19.sp),
                color = LatticeColors.TextSecondary
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .clip(LatticeShapes.Chip)
                    .background(LatticeColors.AccentGhost)
                    .clickable {
                        clipboard.setText(AnnotatedString(groupId))
                        haptics.softTap()
                        notice = "Group ID copied"
                    }
                    .padding(horizontal = 9.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                LatticeIcon(
                    glyph = LatticeGlyph.COPY,
                    contentDescription = "Copy group ID",
                    tint = LatticeColors.Accent,
                    gradient = false,
                    modifier = Modifier.size(13.dp)
                )
                Spacer(modifier = Modifier.width(5.dp))
                Text(
                    text = "COPY GROUP ID",
                    style = LatticeType.MonoLabel.copy(fontSize = 8.5.sp),
                    color = LatticeColors.Accent
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            InfoStat("MESSAGES", messageCount.toString(), Modifier.weight(1f))
            InfoStat("PHOTOS & GIFS", mediaCount.toString(), Modifier.weight(1f))
        }

        Spacer(modifier = Modifier.height(12.dp))
        InfoCard(label = "MEMBERS · ${members.size} SEEN") {
            if (members.isEmpty()) {
                Text(
                    text = "No member devices have been discovered on the mesh yet.",
                    style = LatticeType.BodySecondary.copy(fontSize = 13.sp),
                    color = LatticeColors.TextTertiary
                )
            } else {
                members.forEachIndexed { index, member ->
                    if (index > 0) {
                        Spacer(modifier = Modifier.height(10.dp))
                        HairlineDivider()
                        Spacer(modifier = Modifier.height(10.dp))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        InitialsAvatar(
                            name = member.nickname,
                            tone = if (member.connected) LatticeColors.Accent else LatticeColors.TextSecondary,
                            size = 36.dp,
                            online = member.connected
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = member.nickname,
                                style = LatticeType.ItemTitle.copy(fontSize = 13.5.sp),
                                color = LatticeColors.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = LatticeUserId.display(member.peerEd),
                                style = LatticeType.MonoMetric.copy(fontSize = 10.sp),
                                color = LatticeColors.TextTertiary,
                                maxLines = 1
                            )
                        }
                        StatusPill(
                            text = if (member.connected) "Connected" else if (member.hasLiveSignal) "Nearby" else "Cached",
                            tone = if (member.connected) LatticeColors.Presence else if (member.hasLiveSignal) LatticeColors.Accent else LatticeColors.TextTertiary
                        )
                    }
                }
            }
        }

        if (notice != null) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = notice.orEmpty(),
                style = LatticeType.Caption,
                color = LatticeColors.Accent,
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center
            )
        }
        Spacer(modifier = Modifier.height(20.dp))
        LatticePrimaryButton(
            label = "Open group chat",
            glyph = LatticeGlyph.CHATS,
            onClick = {
                haptics.softTap()
                onMessage()
            },
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(modifier = Modifier.height(28.dp))
    }
}
