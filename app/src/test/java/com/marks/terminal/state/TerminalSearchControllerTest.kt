package com.marks.terminal.state

import com.marks.terminal.vt.GhosttyNative
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalSearchControllerTest {

    private class FakeSearchBackend(
        private val corpus: List<String>,
        private val chunksPerSearch: Int = 4,
    ) : TerminalSearchBackend {
        private var currentQuery: String = ""
        private var caseSensitive: Boolean = false
        private var chunkIdx = 0
        private var matches = emptyList<Int>()
        private var selectedPos = -1
        var cleared = false

        override fun start(query: String?, caseSensitive: Boolean): Boolean {
            this.currentQuery = query.orEmpty()
            this.caseSensitive = caseSensitive
            this.chunkIdx = 0
            this.cleared = false
            this.matches = emptyList()
            this.selectedPos = -1
            return this.currentQuery.isNotEmpty()
        }

        override fun step(): IntArray {
            chunkIdx = (chunkIdx + 1).coerceAtMost(chunksPerSearch)
            val limit = ((corpus.size * chunkIdx) + chunksPerSearch - 1) / chunksPerSearch
            matches = corpus.take(limit).mapIndexedNotNull { idx, line ->
                val hit = if (caseSensitive) line.contains(currentQuery) else line.contains(currentQuery, ignoreCase = true)
                if (hit) idx else null
            }
            if (matches.isNotEmpty() && selectedPos < 0) selectedPos = 1
            val status = if (chunkIdx >= chunksPerSearch) GhosttyNative.SEARCH_STATUS_COMPLETE else 1
            return intArrayOf(status, matches.size, if (matches.isEmpty()) -1 else selectedPos)
        }

        override fun select(nextOlder: Boolean): IntArray {
            if (matches.isEmpty()) return intArrayOf(0, -1)
            selectedPos = if (nextOlder) {
                if (selectedPos >= matches.size) 1 else selectedPos + 1
            } else {
                if (selectedPos <= 1) matches.size else selectedPos - 1
            }
            return intArrayOf(matches.size, selectedPos)
        }

        override fun viewportMatches(): IntArray? {
            if (matches.isEmpty()) return null
            return matches.flatMap { row -> listOf(row, 0, currentQuery.length) }.toIntArray()
        }

        override fun clear() {
            cleared = true
            matches = emptyList()
            selectedPos = -1
        }
    }

    @Test
    fun incrementalSearchFindsCjkAndNumericMatchesAcrossAllChunksAndWrapsAround() = runBlocking {
        val lines = listOf(
            "header line 00001",
            "普通日志：启动完成 LINE_00010",
            "ERROR: Alpha check failed",
            "警告：中文关键匹配 LINE_05000",
            "debug: alpha lowercase",
            "收尾：中文关键匹配 LINE_12000",
        )
        val backend = FakeSearchBackend(lines, chunksPerSearch = 12)
        val ctrl = TerminalSearchController(
            scope = this,
            workerDispatcher = Dispatchers.Default,
            mainDispatcher = Dispatchers.Default,
        )

        ctrl.open(backend)
        ctrl.updateQuery("中文关键匹配", backend)?.join()

        assertTrue(ctrl.snapshot.active)
        assertFalse(ctrl.snapshot.searching)
        assertEquals(2, ctrl.snapshot.total)
        assertEquals(1, ctrl.snapshot.current)
        assertArrayEquals(intArrayOf(3, 0, 6, 5, 0, 6), ctrl.snapshot.highlights)

        // Wrap forward: 1 -> 2 -> 1
        ctrl.stepMatch(nextOlder = true, backend)
        assertEquals(2, ctrl.snapshot.current)
        ctrl.stepMatch(nextOlder = true, backend)
        assertEquals(1, ctrl.snapshot.current)
        // Wrap backward: 1 -> 2
        ctrl.stepMatch(nextOlder = false, backend)
        assertEquals(2, ctrl.snapshot.current)
    }

    @Test
    fun togglingCaseSensitivityReRunsSearchAndUpdatesMatchCount() = runBlocking {
        val backend = FakeSearchBackend(listOf("Alpha", "alpha", "ALPHA", "other"), chunksPerSearch = 2)
        val ctrl = TerminalSearchController(this, Dispatchers.Default, Dispatchers.Default)

        ctrl.open(backend)
        ctrl.updateQuery("alpha", backend)?.join()
        assertEquals(3, ctrl.snapshot.total)

        ctrl.toggleCaseSensitive(backend)?.join()
        assertTrue(ctrl.snapshot.caseSensitive)
        assertEquals(1, ctrl.snapshot.total)
    }

    @Test
    fun closingSearchCancelsAndClearsState() = runBlocking {
        val backend = FakeSearchBackend(listOf("needle 1", "needle 2"), chunksPerSearch = 3)
        val ctrl = TerminalSearchController(this, Dispatchers.Default, Dispatchers.Default)

        ctrl.open(backend)
        ctrl.updateQuery("needle", backend)?.join()
        assertEquals(2, ctrl.snapshot.total)

        ctrl.close(backend)
        assertFalse(ctrl.snapshot.active)
        assertEquals("", ctrl.snapshot.query)
        assertEquals(0, ctrl.snapshot.total)
        assertEquals(0, ctrl.snapshot.current)
        assertNull(ctrl.snapshot.highlights)
        assertTrue(backend.cleared)
    }
}
