package mesh.ui.lattice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID

/**
 * Structured chat payloads carried inside the existing encrypted message body.
 *
 * Plain text keeps the legacy wire format (no prefix), so older nodes and
 * existing stored threads continue to render. Rich content uses one JSON
 * envelope behind [PREFIX]; receivers fall back to plain text if they do not
 * understand a newer variant.
 */
object LatticePayload {
    const val PREFIX = "LATTICE2:"

    sealed interface Content {
        data class Text(val text: String) : Content
        data class Photo(
            val mediaId: String,
            val thumbBase64: String,
            val width: Int,
            val height: Int,
            val caption: String? = null
        ) : Content
        data class Gif(val gifId: String) : Content
        data class Location(
            val liveId: String?,
            val lat: Double,
            val lng: Double,
            val live: Boolean,
            val expiresAtMs: Long = 0L,
            val label: String? = null
        ) : Content
        data class LiveUpdate(
            val liveId: String,
            val lat: Double,
            val lng: Double
        ) : Content
        data class Reaction(
            val targetId: String,
            val emoji: String,
            val removed: Boolean = false
        ) : Content
        /** Replace the text of an earlier message on both devices. */
        data class Edit(val targetId: String, val text: String) : Content
        /** Tombstone an earlier message on both devices. */
        data class Delete(val targetId: String) : Content
        /** Signed profile update carried inside the normal sealed channel. */
        data class Profile(
            val displayName: String,
            val about: String,
            /** Compact base64 JPEG avatar so peers can show the same photo. */
            val photoBase64: String? = null,
            /** Monotonic per-identity profile revision; 0 for legacy unsigned sends. */
            val revision: Long = 0L,
            /** Base64 Ed25519 signature over [LatticeProfileSigning.canonicalMessage]. */
            val signature: String? = null
        ) : Content {
            /** Any revision or signature field means the signed verification path applies. */
            val isSigned: Boolean get() = revision != 0L || signature != null
        }
        /**
         * A message that belongs to a group conversation. The transport has no
         * group envelope, so the sender fans this out over direct links; the
         * receiver uses [groupId]/[members] to recreate the group and route the
         * inner [body] into that group's thread instead of the personal chat.
         */
        data class GroupChat(
            val groupId: String,
            val groupName: String,
            val members: List<String>,
            val senderName: String,
            val body: String
        ) : Content
        /**
         * Announces a newly created group to its members so it appears on
         * their devices before the first message is sent. Carries no chat
         * message and never renders in a personal thread.
         */
        data class GroupCreate(
            val groupId: String,
            val groupName: String,
            val members: List<String>,
            val senderName: String
        ) : Content
    }

    fun encodeText(text: String): String =
        if (text.startsWith(PREFIX)) encode(Content.Text(text)) else text

    fun encode(content: Content): String {
        if (content is Content.Text && !content.text.startsWith(PREFIX)) return content.text
        val obj = JSONObject()
        when (content) {
            is Content.Text -> {
                obj.put("t", "text")
                obj.put("x", content.text)
            }
            is Content.Photo -> {
                obj.put("t", "photo")
                obj.put("mid", content.mediaId)
                obj.put("img", content.thumbBase64)
                obj.put("w", content.width)
                obj.put("h", content.height)
                content.caption?.takeIf { it.isNotBlank() }?.let { obj.put("cap", it) }
            }
            is Content.Gif -> {
                obj.put("t", "gif")
                obj.put("id", content.gifId)
            }
            is Content.Location -> {
                obj.put("t", "loc")
                obj.put("lat", content.lat)
                obj.put("lng", content.lng)
                obj.put("live", content.live)
                content.liveId?.let { obj.put("id", it) }
                content.expiresAtMs.takeIf { it > 0L }?.let { obj.put("exp", it) }
                content.label?.takeIf { it.isNotBlank() }?.let { obj.put("label", it) }
            }
            is Content.LiveUpdate -> {
                obj.put("t", "live")
                obj.put("id", content.liveId)
                obj.put("lat", content.lat)
                obj.put("lng", content.lng)
            }
            is Content.Reaction -> {
                obj.put("t", "react")
                obj.put("to", content.targetId)
                obj.put("e", content.emoji)
                if (content.removed) obj.put("off", true)
            }
            is Content.Edit -> {
                obj.put("t", "edit")
                obj.put("to", content.targetId)
                obj.put("x", content.text)
            }
            is Content.Delete -> {
                obj.put("t", "delete")
                obj.put("to", content.targetId)
            }
            is Content.Profile -> {
                obj.put("t", "profile")
                obj.put("name", content.displayName)
                obj.put("about", content.about)
                content.photoBase64?.takeIf { it.isNotBlank() }?.let { obj.put("photo", it) }
                if (content.revision != 0L) obj.put("rev", content.revision)
                content.signature?.takeIf { it.isNotBlank() }?.let { obj.put("sig", it) }
            }
            is Content.GroupChat -> {
                obj.put("t", "groupchat")
                obj.put("gid", content.groupId)
                obj.put("gname", content.groupName)
                obj.put("members", JSONArray().apply { content.members.forEach { put(it) } })
                obj.put("from", content.senderName)
                obj.put("body", content.body)
            }
            is Content.GroupCreate -> {
                obj.put("t", "groupcreate")
                obj.put("gid", content.groupId)
                obj.put("gname", content.groupName)
                obj.put("members", JSONArray().apply { content.members.forEach { put(it) } })
                obj.put("from", content.senderName)
            }
        }
        return PREFIX + obj.toString()
    }

    fun decode(body: String): Content {
        if (!body.startsWith(PREFIX)) return Content.Text(body)
        val json = runCatching { JSONObject(body.removePrefix(PREFIX)) }.getOrNull()
            ?: return Content.Text(body)
        return runCatching {
            when (json.optString("t")) {
                "text" -> Content.Text(json.optString("x"))
                "photo" -> Content.Photo(
                    mediaId = json.optString("mid"),
                    thumbBase64 = json.optString("img"),
                    width = json.optInt("w", 0),
                    height = json.optInt("h", 0),
                    caption = json.optString("cap").takeIf { it.isNotBlank() }
                )
                "gif" -> Content.Gif(json.optString("id"))
                "loc" -> Content.Location(
                    liveId = json.optString("id").takeIf { it.isNotBlank() },
                    lat = json.optDouble("lat"),
                    lng = json.optDouble("lng"),
                    live = json.optBoolean("live", false),
                    expiresAtMs = json.optLong("exp", 0L),
                    label = json.optString("label").takeIf { it.isNotBlank() }
                )
                "live" -> Content.LiveUpdate(
                    liveId = json.optString("id"),
                    lat = json.optDouble("lat"),
                    lng = json.optDouble("lng")
                )
                "react" -> Content.Reaction(
                    targetId = json.optString("to"),
                    emoji = json.optString("e"),
                    removed = json.optBoolean("off", false)
                )
                "edit" -> Content.Edit(
                    targetId = json.optString("to"),
                    text = json.optString("x")
                )
                "delete" -> Content.Delete(json.optString("to"))
                "profile" -> Content.Profile(
                    displayName = json.optString("name"),
                    about = json.optString("about"),
                    photoBase64 = json.optString("photo").takeIf { it.isNotBlank() },
                    revision = json.optLong("rev", 0L),
                    signature = json.optString("sig").takeIf { it.isNotBlank() }
                )
                "groupchat" -> {
                    val membersArray = json.optJSONArray("members")
                    val members = buildList {
                        if (membersArray != null) {
                            for (i in 0 until membersArray.length()) {
                                val member = membersArray.optString(i)
                                if (member.isNotBlank()) add(member)
                            }
                        }
                    }
                    Content.GroupChat(
                        groupId = json.optString("gid"),
                        groupName = json.optString("gname"),
                        members = members,
                        senderName = json.optString("from"),
                        body = json.optString("body")
                    )
                }
                "groupcreate" -> {
                    val membersArray = json.optJSONArray("members")
                    val members = buildList {
                        if (membersArray != null) {
                            for (i in 0 until membersArray.length()) {
                                val member = membersArray.optString(i)
                                if (member.isNotBlank()) add(member)
                            }
                        }
                    }
                    Content.GroupCreate(
                        groupId = json.optString("gid"),
                        groupName = json.optString("gname"),
                        members = members,
                        senderName = json.optString("from")
                    )
                }
                else -> Content.Text(body)
            }
        }.getOrDefault(Content.Text(body))
    }

    /** Short chat-list preview, or null for control envelopes hidden from the thread. */
    fun preview(body: String): String? = when (val content = decode(body)) {
        is Content.Text -> content.text.replace('\n', ' ').trim().ifEmpty { " " }
        is Content.Photo -> buildString {
            append("📷 Photo")
            content.caption?.let { append(" · ").append(it) }
        }
        is Content.Gif -> "GIF"
        is Content.Location -> if (content.live) "📍 Live location" else "📍 Location"
        is Content.LiveUpdate,
        is Content.Reaction,
        is Content.Edit,
        is Content.Delete,
        is Content.Profile,
        is Content.GroupChat,
        is Content.GroupCreate -> null
    }

    /**
     * Latest-activity label for the inbox. Unlike [preview], reactions and
     * edits count as activity and therefore move their conversation to the top.
     */
    fun activityPreview(body: String): String? = when (val content = decode(body)) {
        is Content.Reaction -> "Reacted ${content.emoji} to a message"
        is Content.Edit -> "Edited a message"
        is Content.Delete -> "Deleted a message"
        is Content.Profile,
        is Content.LiveUpdate,
        is Content.GroupChat,
        is Content.GroupCreate -> null
        else -> preview(body)
    }

    fun isRenderable(body: String): Boolean = preview(body) != null

    /**
     * The renderable inner body of a message. Group-chat envelopes carry the
     * real payload in [Content.GroupChat.body]; everything else is its own body.
     * Used to match delivery confirmations against locally stored group rows.
     */
    fun innerBody(body: String): String {
        val content = decode(body)
        return if (content is Content.GroupChat) content.body else body
    }
}

/** Emoji-only detection powers WhatsApp-style enlarged emoji messages. */
object LatticeEmojiText {
    private fun isEmojiBase(cp: Int): Boolean =
        cp in 0x1F000..0x1FAFF ||
            cp in 0x2600..0x27BF ||
            cp in 0x2300..0x23FF ||
            cp in 0x2B00..0x2BFF ||
            cp == 0x2764

    private fun isJoiner(cp: Int): Boolean =
        cp == 0xFE0F || cp == 0xFE0E || cp == 0x200D || cp in 0x1F3FB..0x1F3FF ||
            cp == 0x20E3 || cp == 0xE0020

    /** Returns a jumbo font size for emoji-only messages, or null for prose. */
    fun jumboSizeSp(text: String): Int? {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.length > 64) return null
        var baseCount = 0
        var hasEmoji = false
        var i = 0
        val cps = trimmed.codePoints().toArray()
        while (i < cps.size) {
            val cp = cps[i]
            if (Character.isWhitespace(cp)) {
                i++
                continue
            }
            if (isJoiner(cp)) {
                i++
                continue
            }
            // Keycap sequences: digit/#/* followed by VS16 + U+20E3.
            val keycap = (cp in '0'.code..'9'.code || cp == '#'.code || cp == '*'.code) &&
                cps.getOrNull(i + 1) == 0xFE0F && cps.getOrNull(i + 2) == 0x20E3
            if (keycap) {
                hasEmoji = true
                baseCount++
                i += 3
                continue
            }
            if (!isEmojiBase(cp) && cp != 0xA9 && cp != 0xAE && cp != 0x2122) return null
            hasEmoji = true
            baseCount++
            i++
        }
        if (!hasEmoji) return null
        return when {
            baseCount <= 3 -> 48
            baseCount <= 6 -> 38
            baseCount <= 9 -> 30
            else -> null
        }
    }
}

/** Built-in offline emoji picker catalog. */
object LatticeEmojiCatalog {
    val categories: List<Pair<String, List<String>>> = listOf(
        "Smileys" to listOf(
            "😀", "😃", "😄", "😁", "😆", "😅", "😂", "🤣", "😊", "🙂", "🙃", "😉",
            "😍", "🥰", "😘", "😗", "😋", "😜", "🤪", "🤗", "🤔", "🤭", "😶", "😐",
            "😴", "😢", "😭", "😤", "😡", "🥺", "😎", "🤓", "🥳", "😇", "🙏", "👍"
        ),
        "Hearts" to listOf(
            "❤️", "🧡", "💛", "💚", "💙", "💜", "🖤", "🤍", "💔", "❣️", "💕", "💞",
            "💓", "💗", "💖", "💘", "💝", "✨", "⭐", "🌟", "🔥", "💯", "✅", "🎉"
        ),
        "Life" to listOf(
            "👋", "🤝", "👏", "🙌", "💪", "✌️", "🤞", "☕", "🍕", "🍔", "🎂", "🎁",
            "🚀", "🚗", "🏠", "🌍", "📍", "📷", "🎵", "⚡", "☀️", "🌙", "🌊", "🏆"
        )
    )
    val reactions: List<String> = listOf("👍", "❤️", "😂", "😮", "😢", "🙏", "🔥", "🎉")
    val all: List<String> = categories.flatMap { it.second }.distinct()
}

/** Built-in animated sticker/GIF stickers rendered with Compose (fully offline). */
data class LatticeGif(
    val id: String,
    val label: String,
    val emoji: String,
    val accentIndex: Int
)

object LatticeGifCatalog {
    val items: List<LatticeGif> = listOf(
        LatticeGif("party", "Party", "🎉", 0),
        LatticeGif("rocket", "Launch", "🚀", 1),
        LatticeGif("heart", "Love", "❤️", 2),
        LatticeGif("lol", "LOL", "😂", 3),
        LatticeGif("fire", "Fire", "🔥", 4),
        LatticeGif("wave", "Hello", "👋", 5),
        LatticeGif("star", "Shine", "🌟", 6),
        LatticeGif("check", "Done", "✅", 7)
    )

    fun find(id: String): LatticeGif = items.firstOrNull { it.id == id } ?: items.first()
}

/**
 * Stores full-resolution chat photos in app-private storage. The structured
 * payload carries a compact base64 thumbnail so the receiving device can render
 * immediately even when the original file only exists on the sender.
 */
class LatticeMediaStore(context: Context) {
    private val dir = File(context.applicationContext.filesDir, "lattice_media").apply { mkdirs() }

    fun fileFor(mediaId: String): File? {
        if (mediaId.isBlank()) return null
        val safe = mediaId.replace(Regex("[^A-Za-z0-9_-]"), "")
        if (safe.isEmpty()) return null
        val file = File(dir, "$safe.jpg")
        return file.takeIf { it.exists() }
    }

    /** Saves a picked bitmap as a full image plus a compact transport thumbnail. */
    fun saveImage(bitmap: android.graphics.Bitmap): Pair<String, String>? {
        return runCatching {
            val mediaId = UUID.randomUUID().toString()
            val full = LatticeImageUtils.scaleDown(bitmap, 1280, recycleInput = false)
            FileOutputStream(File(dir, "$mediaId.jpg")).use { out ->
                full.compress(android.graphics.Bitmap.CompressFormat.JPEG, 86, out)
            }
            val thumb = LatticeImageUtils.scaleDown(full, 300, recycleInput = false)
            val bytes = java.io.ByteArrayOutputStream().use { out ->
                thumb.compress(android.graphics.Bitmap.CompressFormat.JPEG, 42, out)
                out.toByteArray()
            }
            mediaId to Base64.encodeToString(bytes, Base64.NO_WRAP)
        }.getOrNull()
    }

    /** Recreates a received thumbnail as a local file so rendering has one path. */
    fun ensureThumbnail(mediaId: String, thumbBase64: String): File? {
        val existing = fileFor(mediaId)
        if (existing != null) return existing
        if (mediaId.isBlank() || thumbBase64.isBlank()) return null
        return runCatching {
            val bytes = Base64.decode(thumbBase64, Base64.NO_WRAP)
            val safe = mediaId.replace(Regex("[^A-Za-z0-9_-]"), "")
            if (safe.isEmpty()) return null
            val target = File(dir, "$safe.jpg")
            FileOutputStream(target).use { it.write(bytes) }
            target
        }.getOrNull()
    }
}

/** Locally recorded reactions so they survive restarts and service rebinds. */
class LatticeReactionStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("lattice_reactions", Context.MODE_PRIVATE)

    fun load(): Map<String, List<String>> {
        val raw = prefs.getString(KEY, null) ?: return emptyMap()
        return runCatching {
            val root = JSONObject(raw)
            val out = mutableMapOf<String, List<String>>()
            root.keys().forEach { messageId ->
                val array = root.optJSONArray(messageId) ?: return@forEach
                val list = buildList {
                    for (i in 0 until array.length()) {
                        val emoji = array.optString(i)
                        if (emoji.isNotBlank()) add(emoji)
                    }
                }
                if (list.isNotEmpty()) out[messageId] = list
            }
            out
        }.getOrDefault(emptyMap())
    }

    fun toggle(messageId: String, emoji: String): Map<String, List<String>> {
        val current = load().toMutableMap()
        val existing = current[messageId].orEmpty().toMutableList()
        if (!existing.remove(emoji)) existing.add(emoji)
        if (existing.isEmpty()) current.remove(messageId) else current[messageId] = existing
        save(current)
        return current
    }

    fun restore(map: Map<String, List<String>>, synchronous: Boolean = false): Boolean =
        save(map, synchronous)

    private fun save(map: Map<String, List<String>>, synchronous: Boolean = false): Boolean {
        val root = JSONObject()
        map.forEach { (messageId, emojis) ->
            root.put(messageId, org.json.JSONArray().apply { emojis.forEach { put(it) } })
        }
        val editor = prefs.edit().putString(KEY, root.toString())
        return if (synchronous) {
            editor.commit()
        } else {
            editor.apply()
            true
        }
    }

    companion object {
        private const val KEY = "reactions_v1"
    }
}

/** Offline location capture: last known fix, then one fresh update per request. */
object LatticeLocation {
    const val LIVE_DURATION_MS = 15 * 60 * 1000L

    fun hasPermission(context: Context): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    fun geoUri(lat: Double, lng: Double): Uri =
        Uri.parse(String.format(Locale.US, "geo:%f,%f?q=%f,%f(Lattice)", lat, lng, lat, lng))

    fun openMaps(context: Context, lat: Double, lng: Double): Boolean {
        val intent = Intent(Intent.ACTION_VIEW, geoUri(lat, lng)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    /**
     * Calls [onResult] exactly once with a coordinate, or [onError] when no
     * provider can produce a fix. Runs entirely through platform LocationManager
     * so it works on every supported Android version without Play Services.
     */
    @SuppressLint("MissingPermission")
    fun requestCurrent(
        context: Context,
        onResult: (lat: Double, lng: Double) -> Unit,
        onError: (String) -> Unit
    ) {
        if (!hasPermission(context)) {
            onError("Location permission is needed")
            return
        }
        val app = context.applicationContext
        val manager = app.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (manager == null) {
            onError("Location is unavailable")
            return
        }
        val main = Handler(Looper.getMainLooper())
        var finished = false

        fun bestLastKnown(): Location? {
            val providers = runCatching { manager.getProviders(true) }.getOrNull().orEmpty()
            return providers.mapNotNull { provider ->
                runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
            }.maxByOrNull { it.time }
        }

        fun finish(location: Location?) {
            if (finished) return
            if (location != null) {
                finished = true
                onResult(location.latitude, location.longitude)
            }
        }

        fun fail() {
            if (finished) return
            finished = true
            onError("No location fix · enable GPS and try again")
        }

        val last = bestLastKnown()
        if (last != null && System.currentTimeMillis() - last.time < 90_000L) {
            finish(last)
            return
        }

        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .filter { provider -> runCatching { manager.isProviderEnabled(provider) }.getOrDefault(false) }
        if (providers.isEmpty()) {
            if (last != null) finish(last) else fail()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            var providerIndex = 0
            fun tryNext() {
                if (finished) return
                if (providerIndex >= providers.size) {
                    if (last != null) finish(last) else fail()
                    return
                }
                val provider = providers[providerIndex++]
                runCatching {
                    manager.getCurrentLocation(
                        provider,
                        null,
                        ContextCompat.getMainExecutor(app)
                    ) { location ->
                        if (location != null) finish(location) else tryNext()
                    }
                }.onFailure { tryNext() }
            }
            tryNext()
            main.postDelayed({ if (!finished) finish(last ?: bestLastKnown()) }, 9_000L)
            return
        }

        // Android 7–10 (API 24–29): single fresh update, then fall back to last known.
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                runCatching { manager.removeUpdates(this) }
                finish(location)
            }

            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = Unit
        }
        var registered = false
        for (provider in providers) {
            val ok = runCatching {
                manager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                true
            }.getOrDefault(false)
            if (ok) registered = true
        }
        if (!registered) {
            if (last != null) finish(last) else fail()
            return
        }
        main.postDelayed({
            if (!finished) {
                runCatching { manager.removeUpdates(listener) }
                if (last != null) finish(last) else fail()
            }
        }, 9_000L)
    }
}
