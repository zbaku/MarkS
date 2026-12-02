package com.marks.terminal.state

import android.content.SharedPreferences
import android.util.Log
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
    fun markActive(uuid: String, activeAtMs: Long) {
        setLastActiveUuid(uuid)
        val prev = get(uuid) ?: SessionMeta(uuid = uuid)
        put(prev.copy(lastActiveAtMs = activeAtMs))
    }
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
    override fun markActive(uuid: String, activeAtMs: Long) {
        lastActive = uuid
        val prev = map[uuid] ?: SessionMeta(uuid = uuid)
        map[uuid] = prev.copy(lastActiveAtMs = activeAtMs)
    }
    override fun pruneExcept(activeUuids: Set<String>) {
        map.keys.retainAll(activeUuids)
        if (lastActive !in activeUuids) lastActive = null
    }
}

class SharedPreferencesSessionMetaStore(
    private val prefs: SharedPreferences,
    private val onCorruptionDetected: (raw: String, recoveredFromBackup: Boolean) -> Unit = { _, _ -> },
) : SessionMetaStore {
    private val json = Json { ignoreUnknownKeys = true }
    private var corruptionNotified = false
    private var cachedSnapshot: SessionMetaSnapshot? = null

    @Synchronized
    override fun get(uuid: String): SessionMeta? {
        val snapshot = getOrReadSnapshot()
        snapshot.entries[uuid]?.let { return it }
        val legacyRename = prefs.getString("rename_$uuid", "").orEmpty()
        return if (legacyRename.isNotBlank()) SessionMeta(uuid = uuid, customName = legacyRename) else null
    }

    @Synchronized
    override fun put(meta: SessionMeta) {
        val snapshot = getOrReadSnapshot()
        val updated = snapshot.entries.toMutableMap().apply { put(meta.uuid, meta) }
        writeSnapshot(snapshot.copy(entries = updated), sync = false)
    }

    @Synchronized
    override fun remove(uuid: String) {
        val snapshot = getOrReadSnapshot()
        val updated = snapshot.entries.toMutableMap().apply { remove(uuid) }
        val nextLast = if (snapshot.lastActiveUuid == uuid) null else snapshot.lastActiveUuid
        writeSnapshot(
            SessionMetaSnapshot(lastActiveUuid = nextLast, entries = updated),
            extraRemovals = listOf("rename_$uuid"),
            sync = true,
        )
    }

    @Synchronized
    override fun loadAll(): Map<String, SessionMeta> = getOrReadSnapshot().entries

    @Synchronized
    override fun getLastActiveUuid(): String? = getOrReadSnapshot().lastActiveUuid

    @Synchronized
    override fun setLastActiveUuid(uuid: String?) {
        writeSnapshot(getOrReadSnapshot().copy(lastActiveUuid = uuid), sync = false)
    }

    @Synchronized
    override fun markActive(uuid: String, activeAtMs: Long) {
        val snapshot = getOrReadSnapshot()
        val prev = snapshot.entries[uuid] ?: run {
            val legacyRename = prefs.getString("rename_$uuid", "").orEmpty()
            SessionMeta(uuid = uuid, customName = legacyRename)
        }
        val updated = snapshot.entries.toMutableMap().apply {
            put(uuid, prev.copy(lastActiveAtMs = activeAtMs))
        }
        writeSnapshot(snapshot.copy(lastActiveUuid = uuid, entries = updated), sync = false)
    }

    @Synchronized
    override fun pruneExcept(activeUuids: Set<String>) {
        val snapshot = getOrReadSnapshot()
        val updated = snapshot.entries.filterKeys { it in activeUuids }
        val nextLast = snapshot.lastActiveUuid?.takeIf { it in activeUuids }
        val staleRenameKeys = prefs.all.keys.filter { key ->
            key.startsWith("rename_") && key.removePrefix("rename_") !in activeUuids
        }
        writeSnapshot(
            SessionMetaSnapshot(lastActiveUuid = nextLast, entries = updated),
            extraRemovals = staleRenameKeys,
            sync = true,
        )
    }

    private fun getOrReadSnapshot(): SessionMetaSnapshot =
        cachedSnapshot ?: readSnapshot().also { cachedSnapshot = it }

    private fun readSnapshot(): SessionMetaSnapshot {
        val raw = prefs.getString(KEY_META_SNAPSHOT, null) ?: return SessionMetaSnapshot()
        val decoded = runCatching { json.decodeFromString<SessionMetaSnapshot>(raw) }
        if (decoded.isSuccess) return decoded.getOrThrow()

        runCatching { Log.w(TAG, "Corrupted session meta JSON in $KEY_META_SNAPSHOT", decoded.exceptionOrNull()) }
        val backupRaw = prefs.getString(KEY_META_BACKUP, null)
        val recovered = backupRaw?.let { br -> runCatching { json.decodeFromString<SessionMetaSnapshot>(br) }.getOrNull() }
        if (recovered != null) {
            prefs.edit()
                .putString(KEY_META_CORRUPT_RAW, raw)
                .putString(KEY_META_SNAPSHOT, json.encodeToString(recovered))
                .commit()
            if (!corruptionNotified) {
                corruptionNotified = true
                onCorruptionDetected(raw, true)
            }
            return recovered
        }

        val forensicEditor = prefs.edit().putString(KEY_META_CORRUPT_RAW, raw)
        if (backupRaw != null) {
            forensicEditor.putString(KEY_META_CORRUPT_BACKUP_RAW, backupRaw)
        }
        forensicEditor.commit()
        if (!corruptionNotified) {
            corruptionNotified = true
            onCorruptionDetected(raw, false)
        }
        return SessionMetaSnapshot()
    }

    private fun writeSnapshot(
        snapshot: SessionMetaSnapshot,
        extraRemovals: Collection<String> = emptyList(),
        sync: Boolean = false,
    ) {
        cachedSnapshot = snapshot
        val encoded = json.encodeToString(snapshot)
        val editor = prefs.edit()
            .putString(KEY_META_SNAPSHOT, encoded)
            .putString(KEY_META_BACKUP, encoded)
        extraRemovals.forEach { editor.remove(it) }
        if (sync) editor.commit() else editor.apply()
    }

    companion object {
        private const val TAG = "SessionMetaStore"
        private const val KEY_META_SNAPSHOT = "session_meta_snapshot_v1"
        private const val KEY_META_BACKUP = "session_meta_snapshot_v1_backup"
        private const val KEY_META_CORRUPT_RAW = "session_meta_snapshot_v1_corrupt_raw"
        private const val KEY_META_CORRUPT_BACKUP_RAW = "session_meta_snapshot_v1_corrupt_backup_raw"
    }
}
