package mesh.ui.lattice

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import mesh.transport.UiMessage

/**
 * A user-visible group chat definition.
 *
 * `memberKeys` holds the full hex Ed25519 keys of the selected devices. An
 * empty member list is reserved for the built-in mesh-wide broadcast group;
 * user-created groups always select at least one member.
 */
data class LatticeGroup(
    val id: String,
    val name: String,
    val memberKeys: List<String>,
    val createdAtMs: Long
)

/** One message in a group conversation, persisted locally per group. */
data class LatticeGroupMessage(
    val id: String,
    val groupId: String,
    val body: String,
    val isOutgoing: Boolean,
    val confirmed: Boolean,
    val timestampMs: Long,
    val senderKey: String? = null,
    val senderName: String? = null
)

/** Human label for a member count (avoids the "1 members" edge case). */
fun memberCountLabel(count: Int): String =
    if (count == 1) "1 member" else "$count members"

/** Pre-computed presentation data for a group row card. */
data class GroupChatSummary(
    val id: String,
    val name: String,
    val memberCount: Int,
    val carriers: Int,
    val latest: UiMessage?,
    val memberNames: List<String> = emptyList(),
    /** Includes reactions and edit/delete controls for inbox ordering. */
    val latestActivity: UiMessage? = latest
)

/** Small SharedPreferences-backed store for local groups and their chats. */
class LatticeGroupStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun loadGroups(): List<LatticeGroup> {
        val raw = prefs.getString(KEY_GROUPS, null) ?: return seedDefaultGroup()
        val parsed = runCatching {
            val array = JSONArray(raw)
            val result = mutableListOf<LatticeGroup>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                if (id.isEmpty()) continue
                val name = obj.optString("name").trim().ifEmpty { "Group" }
                val membersArray = obj.optJSONArray("members") ?: JSONArray()
                val members = buildList {
                    for (j in 0 until membersArray.length()) {
                        val key = membersArray.optString(j).trim()
                        if (key.isNotEmpty()) add(key)
                    }
                }
                result += LatticeGroup(
                    id = id,
                    name = name,
                    memberKeys = members,
                    createdAtMs = obj.optLong("createdAtMs", 0L)
                )
            }
            result
        }.getOrNull()
        if (parsed.isNullOrEmpty()) return seedDefaultGroup()
        return parsed
    }

    private fun seedDefaultGroup(): List<LatticeGroup> {
        val seeded = listOf(defaultGroup())
        saveGroups(seeded)
        return seeded
    }

    fun saveGroups(groups: List<LatticeGroup>, synchronous: Boolean = false): Boolean {
        val array = JSONArray()
        groups.forEach { group ->
            val obj = JSONObject()
            obj.put("id", group.id)
            obj.put("name", group.name)
            obj.put("members", JSONArray().apply { group.memberKeys.forEach { put(it) } })
            obj.put("createdAtMs", group.createdAtMs)
            array.put(obj)
        }
        val editor = prefs.edit().putString(KEY_GROUPS, array.toString())
        return if (synchronous) {
            editor.commit()
        } else {
            editor.apply()
            true
        }
    }

    fun loadMessages(): List<LatticeGroupMessage> {
        val raw = prefs.getString(KEY_MESSAGES, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            val result = mutableListOf<LatticeGroupMessage>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                val groupId = obj.optString("groupId")
                if (id.isEmpty() || groupId.isEmpty()) continue
                result += LatticeGroupMessage(
                    id = id,
                    groupId = groupId,
                    body = obj.optString("body"),
                    isOutgoing = obj.optBoolean("isOutgoing", true),
                    confirmed = obj.optBoolean("confirmed", false),
                    timestampMs = obj.optLong("timestampMs", 0L),
                    senderKey = obj.optString("senderKey").takeIf { it.isNotBlank() },
                    senderName = obj.optString("senderName").takeIf { it.isNotBlank() }
                )
            }
            result
        }.getOrDefault(emptyList())
    }

    fun saveMessages(messages: List<LatticeGroupMessage>, synchronous: Boolean = false): Boolean {
        val trimmed = if (messages.size > MAX_STORED_MESSAGES) {
            messages.takeLast(MAX_STORED_MESSAGES)
        } else {
            messages
        }
        val array = JSONArray()
        trimmed.forEach { message ->
            val obj = JSONObject()
            obj.put("id", message.id)
            obj.put("groupId", message.groupId)
            obj.put("body", message.body)
            obj.put("isOutgoing", message.isOutgoing)
            obj.put("confirmed", message.confirmed)
            obj.put("timestampMs", message.timestampMs)
            if (message.senderKey != null) obj.put("senderKey", message.senderKey)
            if (message.senderName != null) obj.put("senderName", message.senderName)
            array.put(obj)
        }
        val editor = prefs.edit().putString(KEY_MESSAGES, array.toString())
        return if (synchronous) {
            editor.commit()
        } else {
            editor.apply()
            true
        }
    }

    companion object {
        const val DEFAULT_GROUP_ID = "mesh-broadcast"
        const val DEFAULT_GROUP_NAME = "Operation Alpha"
        private const val PREFS = "lattice_groups"
        private const val KEY_GROUPS = "groups_v1"
        private const val KEY_MESSAGES = "group_messages_v1"
        private const val MAX_STORED_MESSAGES = 2000

        fun defaultGroup(nowMs: Long = System.currentTimeMillis()): LatticeGroup =
            LatticeGroup(
                id = DEFAULT_GROUP_ID,
                name = DEFAULT_GROUP_NAME,
                memberKeys = emptyList(),
                createdAtMs = nowMs
            )

        fun newGroupId(): String = "group-${UUID.randomUUID()}"
    }
}
