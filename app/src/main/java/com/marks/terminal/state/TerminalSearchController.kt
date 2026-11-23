package com.marks.terminal.state

import com.marks.terminal.vt.GhosttyNative
import com.marks.terminal.vt.GhosttySession
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

interface TerminalSearchBackend {
    fun start(query: String?, caseSensitive: Boolean): Boolean
    fun step(): IntArray?
    fun select(nextOlder: Boolean): IntArray?
    fun viewportMatches(): IntArray?
    fun clear()
}

class GhosttySearchBackend(private val session: GhosttySession) : TerminalSearchBackend {
    override fun start(query: String?, caseSensitive: Boolean): Boolean = session.searchStart(query, caseSensitive)
    override fun step(): IntArray? = session.searchStep()
    override fun select(nextOlder: Boolean): IntArray? = session.searchSelect(nextOlder)
    override fun viewportMatches(): IntArray? = session.searchViewportMatches()
    override fun clear() = session.searchClear()
}

data class SearchStateSnapshot(
    val active: Boolean = false,
    val query: String = "",
    val caseSensitive: Boolean = false,
    val current: Int = 0,
    val total: Int = 0,
    val searching: Boolean = false,
    val highlights: IntArray? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SearchStateSnapshot) return false
        return active == other.active &&
            query == other.query &&
            caseSensitive == other.caseSensitive &&
            current == other.current &&
            total == other.total &&
            searching == other.searching &&
            highlights.contentEquals(other.highlights)
    }

    override fun hashCode(): Int {
        var result = active.hashCode()
        result = 31 * result + query.hashCode()
        result = 31 * result + caseSensitive.hashCode()
        result = 31 * result + current
        result = 31 * result + total
        result = 31 * result + searching.hashCode()
        result = 31 * result + (highlights?.contentHashCode() ?: 0)
        return result
    }
}

/**
 * Coordinates incremental asynchronous scrollback search without blocking the UI thread.
 */
class TerminalSearchController(
    private val scope: CoroutineScope,
    private val workerDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val onStateChanged: (SearchStateSnapshot) -> Unit = {},
) {
    var snapshot: SearchStateSnapshot = SearchStateSnapshot()
        private set

    private var stepJob: Job? = null
    private var generation = 0L

    fun open(backend: TerminalSearchBackend?) {
        val next = snapshot.copy(
            active = true,
            highlights = if (snapshot.query.isNotEmpty() && backend != null) backend.viewportMatches() else null,
        )
        publish(next)
        if (next.query.isNotEmpty() && backend != null) {
            runIncrementalSearch(next.query, next.caseSensitive, backend)
        }
    }

    fun updateQuery(query: String, backend: TerminalSearchBackend?): Job? {
        val next = snapshot.copy(active = true, query = query)
        publish(next)
        return if (backend == null) null else runIncrementalSearch(query, next.caseSensitive, backend)
    }

    fun toggleCaseSensitive(backend: TerminalSearchBackend?): Job? {
        val next = snapshot.copy(caseSensitive = !snapshot.caseSensitive)
        publish(next)
        return if (!next.active || backend == null) null else runIncrementalSearch(next.query, next.caseSensitive, backend)
    }

    fun refreshHighlights(backend: TerminalSearchBackend?) {
        val hl = if (snapshot.active && snapshot.query.isNotEmpty() && backend != null) {
            backend.viewportMatches()
        } else {
            null
        }
        publish(snapshot.copy(highlights = hl))
    }

    fun stepMatch(nextOlder: Boolean, backend: TerminalSearchBackend?): SearchStateSnapshot {
        if (backend == null || !snapshot.active || snapshot.query.isEmpty()) return snapshot
        val res = backend.select(nextOlder) ?: return snapshot
        val total = res.getOrElse(0) { 0 }.coerceAtLeast(0)
        val sel = res.getOrElse(1) { -1 }
        val current = if (total == 0 || sel < 0) 0 else sel
        val next = snapshot.copy(
            total = total,
            current = current,
            highlights = backend.viewportMatches(),
        )
        publish(next)
        return next
    }

    fun close(backend: TerminalSearchBackend?) {
        generation++
        stepJob?.cancel()
        stepJob = null
        backend?.clear()
        publish(
            SearchStateSnapshot(
                active = false,
                query = "",
                caseSensitive = snapshot.caseSensitive,
                current = 0,
                total = 0,
                searching = false,
                highlights = null,
            ),
        )
    }

    private fun runIncrementalSearch(
        query: String,
        caseSensitive: Boolean,
        backend: TerminalSearchBackend,
    ): Job? {
        generation++
        val myGen = generation
        stepJob?.cancel()
        if (query.isEmpty()) {
            backend.clear()
            publish(snapshot.copy(current = 0, total = 0, searching = false, highlights = null))
            return null
        }
        publish(snapshot.copy(searching = true))
        val job = scope.launch(workerDispatcher) {
            if (!backend.start(query, caseSensitive)) {
                withContext(mainDispatcher) {
                    if (generation == myGen) {
                        publish(snapshot.copy(current = 0, total = 0, searching = false, highlights = null))
                    }
                }
                return@launch
            }
            var steps = 0
            while (isActive && steps < MAX_INCREMENTAL_STEPS) {
                var finished = false
                var total = 0
                var sel = -1
                repeat(STEPS_PER_YIELD) {
                    if (!isActive || generation != myGen) return@launch
                    val res = backend.step() ?: run {
                        finished = true
                        return@repeat
                    }
                    steps++
                    val status = res.getOrElse(0) { GhosttyNative.SEARCH_STATUS_COMPLETE }
                    total = res.getOrElse(1) { 0 }.coerceAtLeast(0)
                    sel = res.getOrElse(2) { -1 }
                    if (status == GhosttyNative.SEARCH_STATUS_COMPLETE || steps >= MAX_INCREMENTAL_STEPS) {
                        finished = true
                        return@repeat
                    }
                }
                val highlights = backend.viewportMatches()
                val current = if (total == 0 || sel < 0) 0 else sel
                withContext(mainDispatcher) {
                    if (generation == myGen) {
                        publish(
                            snapshot.copy(
                                total = total,
                                current = current,
                                searching = !finished,
                                highlights = highlights,
                            ),
                        )
                    }
                }
                if (finished) break
                yield()
            }
        }
        stepJob = job
        return job
    }

    private fun publish(next: SearchStateSnapshot) {
        snapshot = next
        onStateChanged(next)
    }

    companion object {
        private const val STEPS_PER_YIELD = 8
        private const val MAX_INCREMENTAL_STEPS = 4_000
    }
}
