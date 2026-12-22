package mesh.ui.lattice

import android.content.Context
import org.json.JSONObject
import mesh.transport.UiMessage

/** Local presentation state that must survive process restarts. */
data class LatticeThreadMeta(
    val pinned: Boolean = false,
    val clearedAtMs: Long = 0L,
    val deletedAtMs: Long = 0L
)

/**
 * Pins, deleted-chat cut-offs and delete-for-me tombstones.
 *
 * The encrypted Rust store remains the source of message bytes. These records
 * only control local presentation, which keeps the existing v2 database and
 * wire format fully compatible.
 */
class LatticeChatMetaStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun meta(threadKey: String): LatticeThreadMeta {
        val raw = prefs.getString("$KEY_THREAD:$threadKey", null) ?: return LatticeThreadMeta()
        return runCatching {
            val obj = JSONObject(raw)
            LatticeThreadMeta(
                pinned = obj.optBoolean("pinned", false),
                clearedAtMs = obj.optLong("clearedAtMs", 0L),
                deletedAtMs = obj.optLong("deletedAtMs", 0L)
            )
        }.getOrDefault(LatticeThreadMeta())
    }

    fun snapshot(): Map<String, LatticeThreadMeta> {
        val out = mutableMapOf<String, LatticeThreadMeta>()
        prefs.all.keys.filter { it.startsWith("$KEY_THREAD:") }.forEach { prefKey ->
            val key = prefKey.removePrefix("$KEY_THREAD:")
            out[key] = meta(key)
        }
        return out
    }

    fun setPinned(threadKey: String, pinned: Boolean) {
        save(threadKey, meta(threadKey).copy(pinned = pinned))
    }

    /** Clear history but leave the conversation in the inbox. */
    fun clearThread(threadKey: String, nowMs: Long = System.currentTimeMillis()) {
        save(threadKey, meta(threadKey).copy(clearedAtMs = nowMs, deletedAtMs = 0L))
    }

    /** Delete/hide the conversation; a newer incoming message brings it back. */
    fun deleteThread(threadKey: String, nowMs: Long = System.currentTimeMillis()) {
        save(threadKey, LatticeThreadMeta(clearedAtMs = nowMs, deletedAtMs = nowMs))
    }

    fun restoreThread(threadKey: String) {
        save(threadKey, meta(threadKey).copy(deletedAtMs = 0L))
    }

    fun markMessageDeleted(threadKey: String, messageId: String) {
        if (messageId.isBlank()) return
        val key = "$KEY_LOCAL_DELETED:$threadKey"
        val ids = localDeletedIds(threadKey).toMutableSet().apply { add(messageId) }
        prefs.edit().putStringSet(key, ids).apply()
    }

    fun localDeletedIds(threadKey: String): Set<String> =
        prefs.getStringSet("$KEY_LOCAL_DELETED:$threadKey", emptySet())?.toSet() ?: emptySet()

    fun localDeletedSnapshot(): Map<String, Set<String>> {
        val out = LinkedHashMap<String, Set<String>>()
        prefs.all.keys.filter { it.startsWith("$KEY_LOCAL_DELETED:") }.forEach { prefKey ->
            val key = prefKey.removePrefix("$KEY_LOCAL_DELETED:")
            val ids = localDeletedIds(key)
            if (ids.isNotEmpty()) out[key] = ids
        }
        return out
    }

    fun replaceAll(
        threads: Map<String, LatticeThreadMeta>,
        localDeleted: Map<String, Set<String>> = emptyMap(),
        synchronous: Boolean = false
    ): Boolean {
        val editor = prefs.edit()
        prefs.all.keys.filter {
            it.startsWith("$KEY_THREAD:") || it.startsWith("$KEY_LOCAL_DELETED:")
        }.forEach { editor.remove(it) }
        threads.forEach { (key, meta) ->
            editor.putString("$KEY_THREAD:$key", metaToJson(meta).toString())
        }
        localDeleted.forEach { (key, ids) ->
            if (ids.isNotEmpty()) editor.putStringSet("$KEY_LOCAL_DELETED:$key", ids)
        }
        return if (synchronous) {
            editor.commit()
        } else {
            editor.apply()
            true
        }
    }

    private fun save(threadKey: String, meta: LatticeThreadMeta) {
        prefs.edit().putString("$KEY_THREAD:$threadKey", metaToJson(meta).toString()).apply()
    }

    private fun metaToJson(meta: LatticeThreadMeta): JSONObject = JSONObject().apply {
        put("pinned", meta.pinned)
        put("clearedAtMs", meta.clearedAtMs)
        put("deletedAtMs", meta.deletedAtMs)
    }

    companion object {
        private const val PREFS = "lattice_chat_meta"
        private const val KEY_THREAD = "thread_v1"
        private const val KEY_LOCAL_DELETED = "deleted_messages_v1"

        fun nodeKey(peerHex: String): String = "node:$peerHex"
        fun groupKey(groupId: String): String = "group:$groupId"
    }
}

/** Result of folding edit/delete control envelopes into a thread. */
data class LatticePresentedMessages(
    val messages: List<UiMessage>,
    val editedIds: Set<String>
)

/**
 * Applies edit/delete controls in arrival order and removes non-renderable
 * envelopes from the visible conversation. Controls remain in the encrypted
 * store, so edits and remote deletions are reconstructed after a restart.
 */
fun presentThreadMessages(
    messages: List<UiMessage>,
    clearedAtMs: Long = 0L,
    locallyDeletedIds: Set<String> = emptySet()
): LatticePresentedMessages {
    val ordered = messages.sortedBy { it.timestampMs }
    val edits = mutableMapOf<String, String>()
    val deleted = locallyDeletedIds.toMutableSet()
    val editedIds = mutableSetOf<String>()
    ordered.forEach { message ->
        when (val content = LatticePayload.decode(message.body)) {
            is LatticePayload.Content.Edit -> {
                if (content.targetId.isNotBlank() && content.text.isNotBlank()) {
                    edits[content.targetId] = LatticePayload.encodeText(content.text)
                    editedIds += content.targetId
                }
            }
            is LatticePayload.Content.Delete -> {
                if (content.targetId.isNotBlank()) deleted += content.targetId
            }
            else -> Unit
        }
    }
    val visible = ordered.mapNotNull { message ->
        if (message.timestampMs <= clearedAtMs || message.id in deleted) return@mapNotNull null
        val body = edits[message.id] ?: message.body
        if (!LatticePayload.isRenderable(body)) return@mapNotNull null
        if (body == message.body) message else message.copy(body = body)
    }
    return LatticePresentedMessages(visible, editedIds)
}

/**
 * Latest profile control received from each peer, bounded by verified signed
 * revision state.
 *
 * A signed profile is shown only when it matches the highest revision this
 * device accepted for that sender after Ed25519 verification. Once any signed
 * revision has been stored, unsigned legacy profiles and older signed
 * revisions are ignored (rollback protection). Legacy unsigned profiles remain
 * visible only while no signed revision exists for that peer, which keeps
 * upgrades from v2.4.0 peers compatible.
 */
fun latestPeerProfiles(
    messages: List<UiMessage>,
    acceptedProfile: (String) -> LatticePeerProfileRevision? = { null }
): Map<String, LatticePayload.Content.Profile> {
    val out = mutableMapOf<String, LatticePayload.Content.Profile>()
    messages.sortedBy { it.timestampMs }.forEach { message ->
        if (message.isOutgoing) return@forEach
        val content = LatticePayload.decode(message.body)
        if (content !is LatticePayload.Content.Profile || content.displayName.isBlank()) {
            return@forEach
        }
        val senderHex = message.senderEd.joinToString("") { "%02x".format(it) }
        val accepted = acceptedProfile(senderHex)
        val eligible = if (content.isSigned) {
            val digest = LatticeProfileSigning.profileContentDigest(
                content.revision,
                content.displayName,
                content.about,
                content.photoBase64
            )
            content.revision > 0L &&
                content.signature != null &&
                accepted != null &&
                accepted.revision == content.revision &&
                accepted.signature == content.signature &&
                accepted.contentDigest == digest
        } else {
            accepted == null
        }
        if (eligible) out[senderHex] = content
    }
    return out
}
