package mesh.ui.lattice

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import android.util.Base64
import mesh.transport.MeshForegroundService
import java.io.File

/** One direct-message row in a user-selected JSON backup. */
data class LatticeBackupMessage(
    val id: String,
    val senderHex: String,
    val peerHex: String,
    val body: String,
    val outgoing: Boolean,
    val confirmed: Boolean,
    val timestampMs: Long
)

/** Offline overlay for direct messages restored into a fresh installation. */
class LatticeBackupMessageStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): List<LatticeBackupMessage> {
        val raw = prefs.getString(KEY, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    if (id.isBlank()) continue
                    add(
                        LatticeBackupMessage(
                            id = id,
                            senderHex = obj.optString("sender"),
                            peerHex = obj.optString("peer"),
                            body = obj.optString("body"),
                            outgoing = obj.optBoolean("outgoing"),
                            confirmed = obj.optBoolean("confirmed"),
                            timestampMs = obj.optLong("timestampMs")
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun save(messages: List<LatticeBackupMessage>) {
        val array = JSONArray()
        messages.forEach { message ->
            array.put(
                JSONObject().apply {
                    put("id", message.id)
                    put("sender", message.senderHex)
                    put("peer", message.peerHex)
                    put("body", message.body)
                    put("outgoing", message.outgoing)
                    put("confirmed", message.confirmed)
                    put("timestampMs", message.timestampMs)
                }
            )
        }
        prefs.edit().putString(KEY, array.toString()).apply()
    }

    companion object {
        private const val PREFS = "lattice_backup_messages"
        private const val KEY = "messages_v1"
    }
}

/**
 * User-selected JSON backup. It carries profile/avatar, chat photos, groups,
 * reactions, pin/delete metadata and message history. Private-key material is
 * deliberately excluded: identity rotation remains an explicit Identity action.
 */
object LatticeBackup {
    private const val FORMAT = "lattice-backup"
    private const val VERSION = 1

    suspend fun export(
        context: Context,
        uri: Uri,
        service: MeshForegroundService?,
        profile: LatticeProfile,
        groupStore: LatticeGroupStore,
        groups: List<LatticeGroup>,
        groupMessages: List<LatticeGroupMessage>,
        metaStore: LatticeChatMetaStore,
        reactionStore: LatticeReactionStore
    ): Result<Int> = runCatching {
        val app = context.applicationContext
        val root = JSONObject()
        root.put("format", FORMAT)
        root.put("version", VERSION)
        root.put("createdAtMs", System.currentTimeMillis())

        root.put("profile", JSONObject().apply {
            put("displayName", profile.displayName)
            put("about", profile.about)
            put("photoBase64", profile.photoPath?.let { encodeFile(File(it)) } ?: "")
        })

        val stored = service?.meshNode?.getMessages(500).orEmpty()
        val messages = JSONArray()
        stored.forEach { message ->
            val sender = if (message.isOutgoing) message.senderEd else message.senderEd
            val peer = message.peerEd
            messages.put(JSONObject().apply {
                put("id", message.msgId.joinToString("") { "%02x".format(it) })
                put("sender", sender.joinToString("") { "%02x".format(it) })
                put("peer", peer.joinToString("") { "%02x".format(it) })
                put("body", message.body)
                put("outgoing", message.isOutgoing)
                put("confirmed", message.confirmed)
                put("timestampMs", message.timestampMs)
            })
        }
        root.put("messages", messages)

        val groupsArray = JSONArray()
        groups.forEach { group ->
            groupsArray.put(JSONObject().apply {
                put("id", group.id)
                put("name", group.name)
                put("members", JSONArray().apply { group.memberKeys.forEach { put(it) } })
                put("createdAtMs", group.createdAtMs)
            })
        }
        root.put("groups", groupsArray)
        val messagesToExport = if (groupMessages.isEmpty()) {
            groupStore.loadMessages()
        } else {
            groupMessages
        }
        root.put("groupMessages", groupMessagesToJson(messagesToExport))
        root.put("reactions", JSONObject().apply {
            reactionStore.load().forEach { (id, emojis) ->
                put(id, JSONArray().apply { emojis.forEach { put(it) } })
            }
        })

        val meta = JSONObject()
        metaStore.snapshot().forEach { (key, value) ->
            meta.put(key, JSONObject().apply {
                put("pinned", value.pinned)
                put("clearedAtMs", value.clearedAtMs)
                put("deletedAtMs", value.deletedAtMs)
            })
        }
        root.put("threadMeta", meta)

        val media = JSONArray()
        File(app.filesDir, "lattice_media").listFiles { file ->
            file.isFile && file.extension.equals("jpg", ignoreCase = true)
        }?.forEach { file ->
            media.put(JSONObject().apply {
                put("name", file.name)
                put("data", encodeFile(file))
            })
        }
        root.put("media", media)

        app.contentResolver.openOutputStream(uri, "wt")?.use { output ->
            output.write(root.toString().toByteArray(Charsets.UTF_8))
        } ?: error("Could not open the selected backup file")
        stored.size
    }

    suspend fun restore(
        context: Context,
        uri: Uri,
        service: MeshForegroundService?,
        profileStore: LatticeProfileStore,
        groupStore: LatticeGroupStore,
        metaStore: LatticeChatMetaStore,
        reactionStore: LatticeReactionStore
    ): Result<String> = runCatching {
        val app = context.applicationContext
        val root = app.contentResolver.openInputStream(uri)?.use { input ->
            JSONObject(String(input.readBytes(), Charsets.UTF_8))
        }?.takeIf { it.optString("format") == FORMAT }
            ?: error("This file is not a Lattice backup")

        // Profile and avatar.
        val profileJson = root.optJSONObject("profile")
        val avatarBytes = profileJson?.optString("photoBase64")
            ?.takeIf { it.isNotBlank() }
            ?.let { decodeFile(it) }
        var photoPath: String? = null
        if (avatarBytes != null) {
            val dir = File(app.filesDir, "profile").apply { mkdirs() }
            val file = File(dir, "avatar-restored.jpg")
            file.writeBytes(avatarBytes)
            photoPath = file.absolutePath
        }
        val profile = profileStore.save(
            displayName = profileJson?.optString("displayName").orEmpty(),
            about = profileJson?.optString("about").orEmpty(),
            photoPath = photoPath
        )

        // Chat media.
        val media = root.optJSONArray("media")
        if (media != null) {
            val dir = File(app.filesDir, "lattice_media").apply { mkdirs() }
            for (i in 0 until media.length()) {
                val obj = media.optJSONObject(i) ?: continue
                val name = obj.optString("name")
                val data = obj.optString("data")
                if (name.isBlank() || data.isBlank()) continue
                val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "")
                if (!safe.endsWith(".jpg", ignoreCase = true)) continue
                runCatching { File(dir, safe).writeBytes(decodeFile(data)) }
            }
        }

        // Local metadata and group content.
        val threads = mutableMapOf<String, LatticeThreadMeta>()
        root.optJSONObject("threadMeta")?.let { obj ->
            obj.keys().forEach { key ->
                val value = obj.optJSONObject(key) ?: return@forEach
                threads[key] = LatticeThreadMeta(
                    pinned = value.optBoolean("pinned"),
                    clearedAtMs = value.optLong("clearedAtMs"),
                    deletedAtMs = value.optLong("deletedAtMs")
                )
            }
        }
        metaStore.replaceAll(threads)

        val reactions = mutableMapOf<String, List<String>>()
        root.optJSONObject("reactions")?.let { obj ->
            obj.keys().forEach { id ->
                val array = obj.optJSONArray(id) ?: return@forEach
                reactions[id] = buildList {
                    for (i in 0 until array.length()) {
                        val emoji = array.optString(i)
                        if (emoji.isNotBlank()) add(emoji)
                    }
                }
            }
        }
        reactionStore.restore(reactions)

        val groupsArray = root.optJSONArray("groups")
        val restoredGroups = buildList {
            if (groupsArray != null) {
                for (i in 0 until groupsArray.length()) {
                    val obj = groupsArray.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    if (id.isBlank()) continue
                    val members = buildList {
                        val array = obj.optJSONArray("members")
                        if (array != null) {
                            for (j in 0 until array.length()) {
                                val key = array.optString(j)
                                if (key.isNotBlank()) add(key)
                            }
                        }
                    }
                    add(
                        LatticeGroup(
                            id = id,
                            name = obj.optString("name").ifEmpty { "Group" },
                            memberKeys = members,
                            createdAtMs = obj.optLong("createdAtMs")
                        )
                    )
                }
            }
        }
        if (restoredGroups.isNotEmpty()) groupStore.saveGroups(restoredGroups)
        groupStore.saveMessages(groupMessagesFromJson(root.optJSONArray("groupMessages")))

        val messagesArray = root.optJSONArray("messages")
        val messages = buildList {
            if (messagesArray != null) {
                for (i in 0 until messagesArray.length()) {
                    val obj = messagesArray.optJSONObject(i) ?: continue
                    val id = obj.optString("id")
                    if (id.isBlank()) continue
                    add(
                        LatticeBackupMessage(
                            id = id,
                            senderHex = obj.optString("sender"),
                            peerHex = obj.optString("peer"),
                            body = obj.optString("body"),
                            outgoing = obj.optBoolean("outgoing"),
                            confirmed = obj.optBoolean("confirmed"),
                            timestampMs = obj.optLong("timestampMs")
                        )
                    )
                }
            }
        }
        LatticeBackupMessageStore(app).save(messages)
        service?.reloadMessages()
        "${profile.displayName} · ${messages.size} messages · ${restoredGroups.size} groups"
    }

    internal fun groupMessagesToJson(messages: List<LatticeGroupMessage>): JSONArray {
        val array = JSONArray()
        messages.forEach { message ->
            array.put(JSONObject().apply {
                put("id", message.id)
                put("groupId", message.groupId)
                put("body", message.body)
                put("isOutgoing", message.isOutgoing)
                put("confirmed", message.confirmed)
                put("timestampMs", message.timestampMs)
                if (message.senderKey != null) put("senderKey", message.senderKey)
                if (message.senderName != null) put("senderName", message.senderName)
            })
        }
        return array
    }

    internal fun groupMessagesFromJson(array: JSONArray?): List<LatticeGroupMessage> {
        if (array == null) return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                val groupId = obj.optString("groupId")
                if (id.isBlank() || groupId.isBlank()) continue
                add(
                    LatticeGroupMessage(
                        id = id,
                        groupId = groupId,
                        body = obj.optString("body"),
                        isOutgoing = obj.optBoolean("isOutgoing", true),
                        confirmed = obj.optBoolean("confirmed"),
                        timestampMs = obj.optLong("timestampMs"),
                        senderKey = obj.optString("senderKey").takeIf { it.isNotBlank() },
                        senderName = obj.optString("senderName").takeIf { it.isNotBlank() }
                    )
                )
            }
        }
    }

    private fun encodeFile(file: File): String =
        Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)

    private fun decodeFile(value: String): ByteArray =
        Base64.decode(value, Base64.NO_WRAP)
}
