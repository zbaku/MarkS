package com.marks.terminal.state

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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class SessionLifecycleManagerTest {

    private class FakeDaemonBackend : DaemonSessionBackend {
        val createCount = AtomicInteger(0)
        private var nextId = 1
        val sessions = LinkedHashMap<Int, RootdSessionInfo>()
        val fgInfo = LinkedHashMap<Int, ForegroundInfo>()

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
            sessions.remove(id)
            fgInfo.remove(id)
        }

        override suspend fun resizeSession(id: Int, cols: Int, rows: Int, widthPx: Int, heightPx: Int) = Unit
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
}
