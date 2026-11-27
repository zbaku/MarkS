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
    private val onCorruptionDetected: (raw: String, recoveredFromBackup: Boolean) -> Unit = { _, _ -> },
) : SessionMetaStore {
    private val json = Json { ignoreUnknownKeys = true }
    private var corruptionNotified = false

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
        writeSnapshot(
            SessionMetaSnapshot(lastActiveUuid = nextLast, entries = updated),
            extraRemovals = listOf("rename_$uuid"),
        )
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
        val staleRenameKeys = prefs.all.keys.filter { key ->
            key.startsWith("rename_") && key.removePrefix("rename_") !in activeUuids
        }
        writeSnapshot(
            SessionMetaSnapshot(lastActiveUuid = nextLast, entries = updated),
            extraRemovals = staleRenameKeys,
        )
    }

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
    ) {
        val encoded = json.encodeToString(snapshot)
        val editor = prefs.edit()
            .putString(KEY_META_SNAPSHOT, encoded)
            .putString(KEY_META_BACKUP, encoded)
        extraRemovals.forEach { editor.remove(it) }
        editor.commit()
    }

    companion object {
        private const val TAG = "SessionMetaStore"
        private const val KEY_META_SNAPSHOT = "session_meta_snapshot_v1"
        private const val KEY_META_BACKUP = "session_meta_snapshot_v1_backup"
        private const val KEY_META_CORRUPT_RAW = "session_meta_snapshot_v1_corrupt_raw"
        private const val KEY_META_CORRUPT_BACKUP_RAW = "session_meta_snapshot_v1_corrupt_backup_raw"
    }
}
