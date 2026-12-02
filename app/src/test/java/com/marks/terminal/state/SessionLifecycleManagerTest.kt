package com.marks.terminal.state

import android.content.SharedPreferences
import com.marks.terminal.service.ForegroundInfo
import com.marks.terminal.service.NewSessionResult
import com.marks.terminal.service.RootdSessionInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class SessionLifecycleManagerTest {

    private class FakeDaemonBackend : DaemonSessionBackend {
        val createCount = AtomicInteger(0)
        private var nextId = 1
        val sessions = LinkedHashMap<Int, RootdSessionInfo>()
        val fgInfo = LinkedHashMap<Int, ForegroundInfo>()
        var failNextKill = false

        override suspend fun listSessions(): List<RootdSessionInfo> = sessions.values.toList()

        override suspend fun createSession(cols: Int, rows: Int, title: String): NewSessionResult {
            delay(20L)
            val id = nextId++
            val uuid = "uuid-$id"
            createCount.incrementAndGet()
            sessions[id] = RootdSessionInfo(id, uuid, 1000 + id, cols, rows, true, 0, 0, 0L, title)
            return NewSessionResult(id, uuid)
        }

        override suspend fun queryForegroundInfo(id: Int): ForegroundInfo? = fgInfo[id]

        override suspend fun killSession(id: Int) {
            if (failNextKill) {
                failNextKill = false
                throw IllegalStateException("simulated kill timeout")
            }
            sessions.remove(id)
            fgInfo.remove(id)
        }
    }

    @Test
    fun concurrentEnsureInitialSessionOnlyCreatesOneSession() = runBlocking {
        val backend = FakeDaemonBackend()
        val store = InMemorySessionMetaStore()
        val mgr = SessionLifecycleManager(backend, store)

        val jobs = (1..4).map { async(Dispatchers.Default) { mgr.ensureInitialSession(80, 24) } }
        jobs.awaitAll()

        assertEquals(1, backend.createCount.get())
        assertEquals(1, mgr.snapshotRecords().size)
        assertEquals(1, mgr.activeSessionId)
    }

    @Test
    fun reconcileAdoptsDaemonTruthRestoresRenameAndTracksExits() {
        val backend = FakeDaemonBackend()
        val store = InMemorySessionMetaStore()
        store.put(SessionMeta(uuid = "u-keep", customName = "数据库调试", lastCwd = "/var/log"))
        store.put(SessionMeta(uuid = "u-dead", customName = "编译任务"))
        store.setLastActiveUuid("u-keep")
        val mgr = SessionLifecycleManager(backend, store)

        val d1 = RootdSessionInfo(2, "u-dead", 2002, 80, 24, true, 0, 0, 50L, "make")
        val d2 = RootdSessionInfo(5, "u-keep", 2005, 80, 24, true, 0, 0, 900L, "bash")
        mgr.reconcile(listOf(d1, d2), mapOf(5 to ForegroundInfo("/etc/nginx", "nginx", "nginx")))

        assertEquals(5, mgr.activeSessionId)
        assertEquals("数据库调试", mgr.getRecord(5)?.customName)
        assertEquals("nginx", mgr.getRecord(5)?.fgProcess)
        assertEquals(SessionState.DETACHED, mgr.getRecord(5)?.state)

        // Mark running then simulate signal exit on session 2 + external disappear on session 5.
        mgr.markAttaching(2)
        mgr.markAttached(2)
        assertEquals(SessionState.RUNNING, mgr.getRecord(2)?.state)

        val events = mgr.reconcile(
            listOf(d1.copy(alive = false, exitSig = 9)),
            emptyMap(),
        )
        assertEquals(1, mgr.snapshotRecords().size)
        val exited = mgr.getRecord(2)!!
        assertEquals(SessionState.EXITED_ABNORMAL, exited.state)
        assertFalse(exited.isAlive)
        assertTrue(events.any { it is SessionLifecycleEvent.SessionExited && it.classification == ExitClassification.SIGNALED })
    }

    @Test
    fun killProtectsLastSessionAndClearsRemovedMetadata() = runBlocking {
        val backend = FakeDaemonBackend()
        val store = InMemorySessionMetaStore()
        val mgr = SessionLifecycleManager(backend, store)

        mgr.ensureInitialSession(80, 24)
        val firstProtect = mgr.killSession(1)
        assertTrue(firstProtect is SessionLifecycleEvent.LastSessionProtected)
        assertEquals(1, mgr.snapshotRecords().size)

        mgr.createSession(80, 24, "second")
        assertEquals(2, mgr.snapshotRecords().size)
        assertEquals(2, mgr.activeSessionId)

        val killed = mgr.killSession(2)
        assertTrue(killed is SessionLifecycleEvent.SessionKilled)
        assertEquals(1, mgr.snapshotRecords().size)
        assertEquals(1, mgr.activeSessionId)
        assertEquals(null, store.get("uuid-2"))
    }

    @Test
    fun killProtectsLastAliveSessionWhenExitedRecordsRemainAndSupportsMarkDetached() = runBlocking {
        val backend = FakeDaemonBackend()
        val store = InMemorySessionMetaStore()
        val mgr = SessionLifecycleManager(backend, store)

        mgr.ensureInitialSession(80, 24)
        mgr.createSession(80, 24, "second")
        // Mark session 2 EXITED_CLEAN while keeping it in records.
        mgr.markExited(2, 0, 0)
        assertEquals(SessionState.EXITED_CLEAN, mgr.getRecord(2)?.state)

        // Trying to kill the ONLY alive session (id=1) MUST be blocked!
        val protectedRes = mgr.killSession(1)
        assertTrue(protectedRes is SessionLifecycleEvent.LastSessionProtected)
        assertTrue(mgr.getRecord(1)?.isAlive == true)

        // Cleaning up the exited session (id=2) succeeds.
        val exitedKill = mgr.killSession(2)
        assertTrue(exitedKill is SessionLifecycleEvent.SessionKilled)
        assertNull(mgr.getRecord(2))

        // markDetached reverts ATTACHING/RUNNING -> DETACHED without clobbering EXITED states.
        mgr.markAttaching(1)
        assertEquals(SessionState.ATTACHING, mgr.getRecord(1)?.state)
        mgr.markDetached(1)
        assertEquals(SessionState.DETACHED, mgr.getRecord(1)?.state)

        // Reconcile reusing same numeric ID with a brand-new UUID must not inherit stale state/customName.
        mgr.markAttached(1)
        mgr.renameSession(1, "OldName")
        mgr.reconcile(
            listOf(RootdSessionInfo(1, "uuid-new", 3001, 80, 24, true, 0, 0, 0L, "bash")),
            emptyMap(),
        )
        assertEquals(SessionState.DETACHED, mgr.getRecord(1)?.state)
        assertNotEquals("OldName", mgr.getRecord(1)?.customName)
    }

    @Test
    fun sharedPrefsMetaStore_recoversFromBackupPreservesForensicsAllowsRecoveryWritesAndCommitsLegacyRemovals() {
        val backing = LinkedHashMap<String, Any?>()
        val fakePrefs = object : SharedPreferences {
            override fun getAll(): MutableMap<String, *> = LinkedHashMap(backing)
            override fun getString(key: String?, defValue: String?): String? = backing[key] as? String ?: defValue
            @Suppress("UNCHECKED_CAST")
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
                backing[key] as? MutableSet<String> ?: defValues
            override fun getInt(key: String?, defValue: Int): Int = backing[key] as? Int ?: defValue
            override fun getLong(key: String?, defValue: Long): Long = backing[key] as? Long ?: defValue
            override fun getFloat(key: String?, defValue: Float): Float = backing[key] as? Float ?: defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = backing[key] as? Boolean ?: defValue
            override fun contains(key: String?): Boolean = backing.containsKey(key)
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
                private val pending = LinkedHashMap<String, Any?>()
                private val removals = HashSet<String>()
                private var clear = false
                override fun putString(key: String?, value: String?) = apply { if (key != null) { removals.remove(key); pending[key] = value } }
                override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) { removals.remove(key); pending[key] = values } }
                override fun putInt(key: String?, value: Int) = apply { if (key != null) { removals.remove(key); pending[key] = value } }
                override fun putLong(key: String?, value: Long) = apply { if (key != null) { removals.remove(key); pending[key] = value } }
                override fun putFloat(key: String?, value: Float) = apply { if (key != null) { removals.remove(key); pending[key] = value } }
                override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) { removals.remove(key); pending[key] = value } }
                override fun remove(key: String?) = apply { if (key != null) { pending.remove(key); removals.add(key) } }
                override fun clear() = apply { clear = true; pending.clear(); removals.clear() }
                override fun commit(): Boolean {
                    if (clear) backing.clear()
                    removals.forEach { backing.remove(it) }
                    backing.putAll(pending)
                    return true
                }
                override fun apply() { commit() }
            }
            override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
            override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        }

        val store1 = SharedPreferencesSessionMetaStore(fakePrefs)
        store1.put(SessionMeta(uuid = "u1", customName = "数据库调试", pinned = true, lastCwd = "/var/log"))
        store1.setLastActiveUuid("u1")
        assertTrue(fakePrefs.contains("session_meta_snapshot_v1"))
        assertTrue(fakePrefs.contains("session_meta_snapshot_v1_backup"))

        // Scenario A: primary corrupt, backup valid -> seamless restore + corrupt quarantined
        fakePrefs.edit().putString("session_meta_snapshot_v1", "{corrupt-primary").commit()
        val alertsA = mutableListOf<Pair<String, Boolean>>()
        val storeA = SharedPreferencesSessionMetaStore(fakePrefs) { raw, rec -> alertsA += raw to rec }
        assertEquals("数据库调试", storeA.get("u1")?.customName)
        assertEquals("u1", storeA.getLastActiveUuid())
        assertEquals(listOf("{corrupt-primary" to true), alertsA)
        assertEquals("{corrupt-primary", fakePrefs.getString("session_meta_snapshot_v1_corrupt_raw", null))
        assertTrue(fakePrefs.getString("session_meta_snapshot_v1", "")!!.contains("数据库调试"))

        // Scenario B: both primary and backup corrupt -> pure reads leave primary/backup untouched & archive forensics,
        // while subsequent explicit writes persist normally via commit() instead of permanently silently dropping updates.
        fakePrefs.edit()
            .putString("session_meta_snapshot_v1", "{corrupt-both")
            .putString("session_meta_snapshot_v1_backup", "{corrupt-backup")
            .putString("rename_u-legacy-rm", "Legacy1")
            .putString("rename_u-legacy-prune", "Legacy2")
            .commit()
        val alertsB = mutableListOf<Pair<String, Boolean>>()
        val storeB = SharedPreferencesSessionMetaStore(fakePrefs) { raw, rec -> alertsB += raw to rec }
        assertNull(storeB.get("u1"))
        assertEquals(listOf("{corrupt-both" to false), alertsB)
        assertEquals("{corrupt-both", fakePrefs.getString("session_meta_snapshot_v1", null))
        assertEquals("{corrupt-both", fakePrefs.getString("session_meta_snapshot_v1_corrupt_raw", null))
        assertEquals("{corrupt-backup", fakePrefs.getString("session_meta_snapshot_v1_corrupt_backup_raw", null))

        storeB.put(SessionMeta(uuid = "u-recovered-write", customName = "恢复后新名"))
        val storeBAfterRestart = SharedPreferencesSessionMetaStore(fakePrefs)
        assertEquals("恢复后新名", storeBAfterRestart.get("u-recovered-write")?.customName)
        assertEquals("{corrupt-both", fakePrefs.getString("session_meta_snapshot_v1_corrupt_raw", null))
        assertEquals("{corrupt-backup", fakePrefs.getString("session_meta_snapshot_v1_corrupt_backup_raw", null))

        // Scenario C: remove & pruneExcept synchronously clear legacy rename_* keys using commit(), even if apply() is dropped.
        val syncBacking = LinkedHashMap<String, Any?>()
        syncBacking["rename_u-drop-1"] = "OldName1"
        syncBacking["rename_u-drop-2"] = "OldName2"
        val noApplyPrefs = object : SharedPreferences {
            override fun getAll(): MutableMap<String, *> = LinkedHashMap(syncBacking)
            override fun getString(key: String?, defValue: String?): String? = syncBacking[key] as? String ?: defValue
            @Suppress("UNCHECKED_CAST")
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
                syncBacking[key] as? MutableSet<String> ?: defValues
            override fun getInt(key: String?, defValue: Int): Int = syncBacking[key] as? Int ?: defValue
            override fun getLong(key: String?, defValue: Long): Long = syncBacking[key] as? Long ?: defValue
            override fun getFloat(key: String?, defValue: Float): Float = syncBacking[key] as? Float ?: defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = syncBacking[key] as? Boolean ?: defValue
            override fun contains(key: String?): Boolean = syncBacking.containsKey(key)
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
                private val pending = LinkedHashMap<String, Any?>()
                private val removals = HashSet<String>()
                private var clear = false
                override fun putString(key: String?, value: String?) = apply { if (key != null) { removals.remove(key); pending[key] = value } }
                override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) { removals.remove(key); pending[key] = values } }
                override fun putInt(key: String?, value: Int) = apply { if (key != null) { removals.remove(key); pending[key] = value } }
                override fun putLong(key: String?, value: Long) = apply { if (key != null) { removals.remove(key); pending[key] = value } }
                override fun putFloat(key: String?, value: Float) = apply { if (key != null) { removals.remove(key); pending[key] = value } }
                override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) { removals.remove(key); pending[key] = value } }
                override fun remove(key: String?) = apply { if (key != null) { pending.remove(key); removals.add(key) } }
                override fun clear() = apply { clear = true; pending.clear(); removals.clear() }
                override fun commit(): Boolean {
                    if (clear) syncBacking.clear()
                    removals.forEach { syncBacking.remove(it) }
                    syncBacking.putAll(pending)
                    return true
                }
                override fun apply() {
                    // Intentionally no-op to simulate SIGKILL before async apply() flushes!
                }
            }
            override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
            override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        }
        val syncStore = SharedPreferencesSessionMetaStore(noApplyPrefs)
        syncStore.remove("u-drop-1")
        assertNull(syncStore.get("u-drop-1"))
        assertFalse(noApplyPrefs.contains("rename_u-drop-1"))
        syncStore.pruneExcept(emptySet())
        assertNull(syncStore.get("u-drop-2"))
        assertFalse(noApplyPrefs.contains("rename_u-drop-2"))
    }

    @Test
    fun boundedSessionReconnect_reattachesImmediatelyWhenLiveSessionDrops() = runBlocking {
        val delays = mutableListOf<Long>()
        var attachCalls = 0
        val outcome = executeBoundedSessionReconnect(
            isAlreadyAttached = { false },
            queryDaemonInfo = {
                RootdSessionInfo(1, "uuid-1", 1001, 80, 24, true, 0, 0, 4096L, "bash")
            },
            tryAttach = {
                attachCalls++
                "fresh-session"
            },
            delayFn = { delays += it },
        )
        assertEquals(SessionReconnectOutcome.Reattached("fresh-session"), outcome)
        assertEquals(1, attachCalls)
        assertTrue(delays.isEmpty())
    }

    @Test
    fun boundedSessionReconnect_retriesWithBackoffAndRecoversOnThirdAttempt() = runBlocking {
        val delays = mutableListOf<Long>()
        var attachCalls = 0
        val outcome = executeBoundedSessionReconnect(
            isAlreadyAttached = { false },
            queryDaemonInfo = {
                RootdSessionInfo(1, "uuid-1", 1001, 80, 24, true, 0, 0, 8192L, "agy")
            },
            tryAttach = {
                attachCalls++
                if (attachCalls < 3) null else "recovered-session"
            },
            delayFn = { delays += it },
        )
        assertEquals(SessionReconnectOutcome.Reattached("recovered-session"), outcome)
        assertEquals(3, attachCalls)
        assertEquals(listOf(150L, 500L), delays)
    }

    @Test
    fun boundedSessionReconnect_stopsImmediatelyWhenSessionExitsMidRetry() = runBlocking {
        val delays = mutableListOf<Long>()
        var queryCalls = 0
        var attachCalls = 0
        val outcome = executeBoundedSessionReconnect(
            isAlreadyAttached = { false },
            queryDaemonInfo = {
                queryCalls++
                if (queryCalls == 1) {
                    RootdSessionInfo(1, "uuid-1", 1001, 80, 24, true, 0, 0, 1024L, "bash")
                } else {
                    RootdSessionInfo(1, "uuid-1", 1001, 80, 24, false, 137, 9, 1024L, "bash")
                }
            },
            tryAttach = {
                attachCalls++
                null
            },
            delayFn = { delays += it },
        )
        assertEquals(SessionReconnectOutcome.Exited(137, 9), outcome)
        assertEquals(1, attachCalls)
        assertEquals(listOf(150L), delays)
    }

    @Test
    fun boundedSessionReconnect_returnsDetachedAfterExhaustingRetries() = runBlocking {
        val delays = mutableListOf<Long>()
        var attachCalls = 0
        val outcome = executeBoundedSessionReconnect(
            isAlreadyAttached = { false },
            queryDaemonInfo = {
                RootdSessionInfo(1, "uuid-1", 1001, 80, 24, true, 0, 0, 2048L, "bash")
            },
            tryAttach = {
                attachCalls++
                null
            },
            delayFn = { delays += it },
        )
        assertEquals(SessionReconnectOutcome.Detached, outcome)
        assertEquals(4, attachCalls)
        assertEquals(listOf(150L, 500L, 1500L), delays)
    }

    @Test
    fun boundedSessionReconnect_shortCircuitsWhenAlreadyReattachedConcurrently() = runBlocking {
        val delays = mutableListOf<Long>()
        var attachedAlready = false
        var attachCalls = 0
        val outcome = executeBoundedSessionReconnect(
            isAlreadyAttached = { attachedAlready },
            queryDaemonInfo = {
                RootdSessionInfo(1, "uuid-1", 1001, 80, 24, true, 0, 0, 2048L, "bash")
            },
            tryAttach = {
                attachCalls++
                attachedAlready = true
                null
            },
            delayFn = { delays += it },
        )
        assertEquals(SessionReconnectOutcome.AlreadyAttached, outcome)
        assertEquals(1, attachCalls)
        assertEquals(listOf(150L), delays)
    }

    @Test
    fun setActiveSession_usesSingleCachedMarkActiveApplyInsteadOfRepeatedCommits() {
        val backing = LinkedHashMap<String, Any?>()
        var getStringReads = 0
        var applyCalls = 0
        var commitCalls = 0
        val countingPrefs = object : SharedPreferences {
            override fun getAll(): MutableMap<String, *> = LinkedHashMap(backing)
            override fun getString(key: String?, defValue: String?): String? {
                if (key == "session_meta_snapshot_v1") getStringReads++
                return backing[key] as? String ?: defValue
            }
            @Suppress("UNCHECKED_CAST")
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
                backing[key] as? MutableSet<String> ?: defValues
            override fun getInt(key: String?, defValue: Int): Int = backing[key] as? Int ?: defValue
            override fun getLong(key: String?, defValue: Long): Long = backing[key] as? Long ?: defValue
            override fun getFloat(key: String?, defValue: Float): Float = backing[key] as? Float ?: defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = backing[key] as? Boolean ?: defValue
            override fun contains(key: String?): Boolean = backing.containsKey(key)
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
                private val pending = LinkedHashMap<String, Any?>()
                private val removals = HashSet<String>()
                private var clear = false
                override fun putString(key: String?, value: String?) = apply { if (key != null) { removals.remove(key); pending[key] = value } }
                override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) { removals.remove(key); pending[key] = values } }
                override fun putInt(key: String?, value: Int) = apply { if (key != null) { removals.remove(key); pending[key] = value } }
                override fun putLong(key: String?, value: Long) = apply { if (key != null) { removals.remove(key); pending[key] = value } }
                override fun putFloat(key: String?, value: Float) = apply { if (key != null) { removals.remove(key); pending[key] = value } }
                override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) { removals.remove(key); pending[key] = value } }
                override fun remove(key: String?) = apply { if (key != null) { pending.remove(key); removals.add(key) } }
                override fun clear() = apply { clear = true; pending.clear(); removals.clear() }
                private fun flush() {
                    if (clear) backing.clear()
                    removals.forEach { backing.remove(it) }
                    backing.putAll(pending)
                }
                override fun commit(): Boolean { commitCalls++; flush(); return true }
                override fun apply() { applyCalls++; flush() }
            }
            override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
            override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        }

        val store = SharedPreferencesSessionMetaStore(countingPrefs)
        store.put(SessionMeta(uuid = "u-1", customName = "Primary", pinned = true, lastCwd = "/srv"))
        var nowMs = 5000L
        val mgr = SessionLifecycleManager(
            backend = FakeDaemonBackend(),
            metaStore = store,
            clockMs = { nowMs },
        )
        mgr.reconcile(
            listOf(
                RootdSessionInfo(1, "u-1", 10, 80, 24, true, 0, 0, 0L, "Primary"),
                RootdSessionInfo(2, "u-2", 11, 80, 24, true, 0, 0, 0L, "bash"),
            ),
            emptyMap(),
        )
        val readsBefore = getStringReads
        val appliesBefore = applyCalls
        val commitsBefore = commitCalls

        nowMs = 9999L
        assertTrue(mgr.setActiveSession(1))
        nowMs = 10001L
        assertTrue(mgr.setActiveSession(2))

        // Cached snapshot avoids repeated JSON parses; each setActiveSession triggers 1 apply() and 0 commit()s.
        assertEquals(readsBefore, getStringReads)
        assertEquals(appliesBefore + 2, applyCalls)
        assertEquals(commitsBefore, commitCalls)
        assertEquals("u-2", store.getLastActiveUuid())
        assertEquals(10001L, store.get("u-2")?.lastActiveAtMs)
        assertEquals("Primary", store.get("u-1")?.customName)
        assertEquals(9999L, store.get("u-1")?.lastActiveAtMs)
        assertTrue(store.get("u-1")?.pinned == true)
    }

    @Test
    fun killSession_rollsBackClosingStateWhenBackendThrows() = runBlocking {
        val backend = FakeDaemonBackend()
        val store = InMemorySessionMetaStore()
        val mgr = SessionLifecycleManager(backend, store)

        val c1 = mgr.createSession(80, 24, "s1")
        val c2 = mgr.createSession(80, 24, "s2")
        backend.failNextKill = true

        val err = runCatching { mgr.killSession(c1.id) }.exceptionOrNull()
        assertTrue("Expected IllegalStateException, got $err", err is IllegalStateException)
        val rec1 = mgr.getRecord(c1.id)!!
        assertNotEquals(SessionState.CLOSING, rec1.state)
        assertTrue(rec1.isAlive)
        assertTrue(backend.sessions.containsKey(c1.id))

        val killed = mgr.killSession(c1.id)
        assertTrue(killed is SessionLifecycleEvent.SessionKilled)
        assertNull(mgr.getRecord(c1.id))
        assertEquals(c2.id, mgr.activeSessionId)
    }

    @Test
    fun attachOrReuseSession_replacesDeadOrUuidMismatchedSessionAndReusesLiveMatch() {
        data class FakeVt(val tag: String, var alive: Boolean, var closed: Boolean = false)

        val sessionMap = LinkedHashMap<Int, FakeVt>()
        val uuidMap = LinkedHashMap<Int, String>()
        val dead = FakeVt("dead", alive = false)
        sessionMap[1] = dead
        uuidMap[1] = "uuid-a"

        var created = 0
        val attached1 = attachOrReuseSession(
            id = 1,
            uuid = "uuid-a",
            sessionMap = sessionMap,
            sessionUuidMap = uuidMap,
            isAlive = { it.alive },
            closeSession = { it.closed = true },
            attachNew = { created++; FakeVt("fresh-$created", alive = true) },
        )
        assertTrue(dead.closed)
        assertEquals("fresh-1", attached1?.tag)

        val reused = attachOrReuseSession(
            id = 1,
            uuid = "uuid-a",
            sessionMap = sessionMap,
            sessionUuidMap = uuidMap,
            isAlive = { it.alive },
            closeSession = { it.closed = true },
            attachNew = { created++; FakeVt("fresh-$created", alive = true) },
        )
        assertEquals("fresh-1", reused?.tag)
        assertEquals(1, created)

        val replaced = attachOrReuseSession(
            id = 1,
            uuid = "uuid-b",
            sessionMap = sessionMap,
            sessionUuidMap = uuidMap,
            isAlive = { it.alive },
            closeSession = { it.closed = true },
            attachNew = { created++; FakeVt("fresh-$created", alive = true) },
        )
        assertTrue(attached1!!.closed)
        assertEquals("fresh-2", replaced?.tag)
        assertEquals("uuid-b", uuidMap[1])
    }

    @Test
    fun launchExclusiveOp_neverDoubleUnlocksOnCancelPreCancelledScopeOrConcurrentChurn() = runBlocking {
        val mutex = kotlinx.coroutines.sync.Mutex()
        var busyNotices = 0
        val busyHistory = ArrayList<Boolean>()

        // Pre-cancelled scope must neither lock nor leak busy state.
        val deadScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job().apply { cancel() })
        assertFalse(
            launchExclusiveOp(
                scope = deadScope,
                mutex = mutex,
                onBusy = { busyNotices++ },
                onBusyChanged = { busyHistory += it },
                block = {},
            ),
        )
        assertFalse(mutex.isLocked)
        assertTrue(busyHistory.none { it })

        // Cancellation inside running block must release mutex exactly once.
        val liveScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        assertTrue(
            launchExclusiveOp(
                scope = liveScope,
                mutex = mutex,
                onBusy = { busyNotices++ },
                onBusyChanged = { busyHistory += it },
                block = {
                    started.complete(Unit)
                    delay(5000L)
                },
            ),
        )
        started.await()
        assertFalse(
            launchExclusiveOp(
                scope = liveScope,
                mutex = mutex,
                onBusy = { busyNotices++ },
                onBusyChanged = { busyHistory += it },
                block = {},
            ),
        )
        assertEquals(1, busyNotices)

        liveScope.coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }
        liveScope.coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.join() }
        assertFalse(mutex.isLocked)
        assertEquals(false, busyHistory.lastOrNull())

        // Subsequent acquisition succeeds cleanly.
        val nextScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val ran = kotlinx.coroutines.CompletableDeferred<Boolean>()
        assertTrue(
            launchExclusiveOp(
                scope = nextScope,
                mutex = mutex,
                onBusy = { busyNotices++ },
                onBusyChanged = { busyHistory += it },
                block = { ran.complete(true) },
            ),
        )
        assertTrue(ran.await())
        nextScope.coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.join() }
        assertFalse(mutex.isLocked)
    }
}
