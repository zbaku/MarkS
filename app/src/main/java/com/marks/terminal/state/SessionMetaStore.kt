package com.marks.terminal.state

import android.content.SharedPreferences
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class SessionMeta(
    val uuid: String,
    val customName: String = "",
    val lastActiveAtMs: Long = 0L,
    val lastCwd: String = "/root",
    val pinned: Boolean = false,
)

@Serializable
private data class SessionMetaSnapshot(
    val lastActiveUuid: String? = null,
    val entries: Map<String, SessionMeta> = emptyMap(),
)

interface SessionMetaStore {
    fun get(uuid: String): SessionMeta?
    fun put(meta: SessionMeta)
    fun remove(uuid: String)
    fun loadAll(): Map<String, SessionMeta>
    fun getLastActiveUuid(): String?
    fun setLastActiveUuid(uuid: String?)
    fun pruneExcept(activeUuids: Set<String>)
}

class InMemorySessionMetaStore : SessionMetaStore {
    private val map = LinkedHashMap<String, SessionMeta>()
    private var lastActive: String? = null

    override fun get(uuid: String): SessionMeta? = map[uuid]
    override fun put(meta: SessionMeta) { map[meta.uuid] = meta }
    override fun remove(uuid: String) {
        map.remove(uuid)
        if (lastActive == uuid) lastActive = null
    }

    override fun loadAll(): Map<String, SessionMeta> = map.toMap()
    override fun getLastActiveUuid(): String? = lastActive
    override fun setLastActiveUuid(uuid: String?) { lastActive = uuid }
    override fun pruneExcept(activeUuids: Set<String>) {
        map.keys.retainAll(activeUuids)
        if (lastActive !in activeUuids) lastActive = null
    }
}

class SharedPreferencesSessionMetaStore(
    private val prefs: SharedPreferences,
) : SessionMetaStore {
    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    override fun get(uuid: String): SessionMeta? {
        val snapshot = readSnapshot()
        snapshot.entries[uuid]?.let { return it }
        val legacyRename = prefs.getString("rename_$uuid", "").orEmpty()
        return if (legacyRename.isNotBlank()) SessionMeta(uuid = uuid, customName = legacyRename) else null
    }

    @Synchronized
    override fun put(meta: SessionMeta) {
        val snapshot = readSnapshot()
        val updated = snapshot.entries.toMutableMap().apply { put(meta.uuid, meta) }
        writeSnapshot(snapshot.copy(entries = updated))
    }

    @Synchronized
    override fun remove(uuid: String) {
        val snapshot = readSnapshot()
        val updated = snapshot.entries.toMutableMap().apply { remove(uuid) }
        val nextLast = if (snapshot.lastActiveUuid == uuid) null else snapshot.lastActiveUuid
        writeSnapshot(SessionMetaSnapshot(lastActiveUuid = nextLast, entries = updated))
        prefs.edit().remove("rename_$uuid").apply()
    }

    @Synchronized
    override fun loadAll(): Map<String, SessionMeta> = readSnapshot().entries

    @Synchronized
    override fun getLastActiveUuid(): String? = readSnapshot().lastActiveUuid

    @Synchronized
    override fun setLastActiveUuid(uuid: String?) {
        writeSnapshot(readSnapshot().copy(lastActiveUuid = uuid))
    }

    @Synchronized
    override fun pruneExcept(activeUuids: Set<String>) {
        val snapshot = readSnapshot()
        val updated = snapshot.entries.filterKeys { it in activeUuids }
        val nextLast = snapshot.lastActiveUuid?.takeIf { it in activeUuids }
        writeSnapshot(SessionMetaSnapshot(lastActiveUuid = nextLast, entries = updated))
    }

    private fun readSnapshot(): SessionMetaSnapshot {
        val raw = prefs.getString(KEY_META_SNAPSHOT, null) ?: return SessionMetaSnapshot()
        return runCatching { json.decodeFromString<SessionMetaSnapshot>(raw) }.getOrElse { SessionMetaSnapshot() }
    }

    private fun writeSnapshot(snapshot: SessionMetaSnapshot) {
        prefs.edit().putString(KEY_META_SNAPSHOT, json.encodeToString(snapshot)).apply()
    }

    companion object {
        private const val KEY_META_SNAPSHOT = "session_meta_snapshot_v1"
    }
}
