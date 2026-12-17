package mesh.ui.lattice

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.BatteryAlert
import androidx.compose.material.icons.outlined.BrightnessAuto
import androidx.compose.material.icons.outlined.CheckCircleOutline
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.EmojiEmotions
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.FlashOff
import androidx.compose.material.icons.outlined.FlashOn
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.GifBox
import androidx.compose.material.icons.outlined.GpsFixed
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.InstallMobile
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.LiveTv
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.MyLocation
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RocketLaunch
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.SystemUpdateAlt
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import mesh.app.R

/**
 * In-app controls use standard Material outlined vector icons (the Android
 * equivalent of SVG). The active/highlight state applies the Lattice gradient
 * to the vector silhouette without replacing its familiar geometry.
 */
enum class LatticeGlyph {
    CHATS,
    PEOPLE,
    NETWORK,
    GROUPS,
    SETTINGS,
    SEARCH,
    RADAR,
    EDIT,
    BACK,
    CLOSE,
    REFRESH,
    LOCK,
    VERIFIED,
    DELIVERED,
    WAITING,
    ERROR,
    ATTACH,
    EMOJI,
    SEND,
    KEY,
    QR,
    PROVISION,
    POWER,
    CUSTODY,
    LOG,
    LAYERS,
    DELETE,
    CHEVRON,
    SHIELD,
    AUTO,
    LIGHT,
    DARK,
    INFO,
    UPDATE,
    DOWNLOAD,
    INSTALL,
    CHECK,
    ADD,
    FLASH_ON,
    FLASH_OFF,
    CAMERA,
    GALLERY,
    GIF,
    LOCATION,
    LIVE_LOCATION,
    PERSON,
    COPY,
    PIN;

    val vector: ImageVector
        get() = when (this) {
            CHATS -> Icons.Outlined.ChatBubbleOutline
            PEOPLE -> Icons.Outlined.People
            NETWORK -> Icons.Outlined.Hub
            GROUPS -> Icons.Outlined.Groups
            SETTINGS -> Icons.Outlined.Settings
            SEARCH -> Icons.Outlined.Search
            RADAR -> Icons.Outlined.GpsFixed
            EDIT -> Icons.Outlined.Edit
            BACK -> Icons.AutoMirrored.Outlined.ArrowBack
            CLOSE -> Icons.Outlined.Close
            REFRESH -> Icons.Outlined.Refresh
            LOCK -> Icons.Outlined.Lock
            VERIFIED -> Icons.Outlined.VerifiedUser
            DELIVERED -> Icons.Outlined.DoneAll
            WAITING -> Icons.Outlined.Schedule
            ERROR -> Icons.Outlined.ErrorOutline
            ATTACH -> Icons.Outlined.AttachFile
            EMOJI -> Icons.Outlined.EmojiEmotions
            SEND -> Icons.AutoMirrored.Outlined.Send
            KEY -> Icons.Outlined.Key
            QR -> Icons.Outlined.QrCodeScanner
            PROVISION -> Icons.Outlined.RocketLaunch
            POWER -> Icons.Outlined.BatteryAlert
            CUSTODY -> Icons.Outlined.Inventory2
            LOG -> Icons.Outlined.Description
            LAYERS -> Icons.Outlined.Layers
            DELETE -> Icons.Outlined.DeleteSweep
            CHEVRON -> Icons.Outlined.ChevronRight
            SHIELD -> Icons.Outlined.Shield
            AUTO -> Icons.Outlined.BrightnessAuto
            LIGHT -> Icons.Outlined.LightMode
            DARK -> Icons.Outlined.DarkMode
            INFO -> Icons.Outlined.Info
            UPDATE -> Icons.Outlined.SystemUpdateAlt
            DOWNLOAD -> Icons.Outlined.FileDownload
            INSTALL -> Icons.Outlined.InstallMobile
            CHECK -> Icons.Outlined.CheckCircleOutline
            ADD -> Icons.Outlined.Add
            FLASH_ON -> Icons.Outlined.FlashOn
            FLASH_OFF -> Icons.Outlined.FlashOff
            CAMERA -> Icons.Outlined.PhotoCamera
            GALLERY -> Icons.Outlined.PhotoLibrary
            GIF -> Icons.Outlined.GifBox
            LOCATION -> Icons.Outlined.LocationOn
            LIVE_LOCATION -> Icons.Outlined.MyLocation
            PERSON -> Icons.Outlined.Person
            COPY -> Icons.Outlined.ContentCopy
            PIN -> Icons.Outlined.PushPin
        }
}

@Composable
fun LatticeIcon(
    glyph: LatticeGlyph,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color = LatticeColors.TextSecondary,
    active: Boolean = false,
    gradient: Boolean = active,
    enabled: Boolean = true
) {
    val useGradient = gradient && enabled
    val gradientColors = LatticeColors.Gradient
    val contentModifier = modifier
        .size(24.dp)
        .graphicsLayer {
            alpha = if (enabled) 1f else 0.38f
        }
        .let { base ->
            if (!useGradient) {
                base
            } else {
                base
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .drawWithContent {
                        drawContent()
                        drawRect(
                            brush = Brush.linearGradient(
                                colors = gradientColors,
                                start = androidx.compose.ui.geometry.Offset.Zero,
                                end = androidx.compose.ui.geometry.Offset(size.width, size.height)
                            ),
                            blendMode = BlendMode.SrcIn
                        )
                    }
            }
        }

    Icon(
        imageVector = glyph.vector,
        contentDescription = contentDescription,
        tint = when {
            !enabled -> LatticeColors.TextTertiary
            useGradient -> Color.White
            else -> tint
        },
        modifier = contentModifier
    )
}

/**
 * The supplied transparent Lattice mark (`no_bg_appicon`), cropped and scaled
 * into the app's drawable resources. It is used only as branding, never as a
 * control glyph.
 */
@Composable
fun LatticeBrandMark(
    modifier: Modifier = Modifier,
    contentDescription: String? = null
) {
    Image(
        painter = painterResource(id = R.drawable.no_bg_appicon),
        contentDescription = contentDescription,
        contentScale = ContentScale.Fit,
        modifier = modifier.size(28.dp)
    )
}

/**
 * The in-app app icon: the transparent mark sits on a true-black tile in the
 * Obsidian theme and a true-white tile in Daybreak. Used on the About page so
 * the icon preview follows the active appearance.
 */
@Composable
fun LatticeAppIconBadge(
    modifier: Modifier = Modifier,
    contentDescription: String? = "Lattice app icon"
) {
    Box(
        modifier = modifier
            .clip(LatticeShapes.Card)
            .background(LatticeColors.Canvas)
            .border(1.dp, LatticeColors.Border, LatticeShapes.Card)
            .padding(12.dp),
        contentAlignment = Alignment.Center
    ) {
        LatticeBrandMark(
            modifier = Modifier.size(44.dp),
            contentDescription = contentDescription
        )
    }
}
