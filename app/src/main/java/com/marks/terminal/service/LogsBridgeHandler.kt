package com.marks.terminal.service

import java.io.File

/**
 * Handles `marks-logs` CLI commands forwarded through `app-bridge.sock`:
 * `status`, `tail [app|io|audit|crash|stall|pty] [-n N]`, `io [on|off|status]`, and `clear [scope]`.
 */
class LogsBridgeHandler(
    private val logsDirProvider: () -> File,
    private val isRawIoEnabled: () -> Boolean,
    private val setRawIoEnabled: (Boolean) -> Unit,
    private val ptyStatsProvider: () -> List<PtyIoSnapshot> = { emptyList() },
    private val flushLogs: () -> Unit = {},
) {
    fun handleCli(args: List<String>): String {
        val sub = args.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: "status"
        return when (sub) {
            "status" -> {
                require(args.size <= 1) { "Usage: marks-logs status" }
                handleStatus()
            }
            "tail" -> handleTail(args.drop(1))
            "io" -> handleIo(args.drop(1))
            "clear" -> handleClear(args.drop(1))
            else -> throw IllegalArgumentException(
                "Unknown marks-logs command: $sub (expected status|tail|io|clear)",
            )
        }
    }

    private fun handleStatus(): String {
        flushLogs()
        val dir = logsDirProvider()
        val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()
        val crashCount = files.count { it.name.startsWith("crash-") && it.name.endsWith(".log") }
        val stallCount = files.count { it.name.startsWith("stall-") && it.name.endsWith(".log") }
        val rawFlag = if (isRawIoEnabled()) "on" else "off"
        val stats = ptyStatsProvider()

        return buildString {
            appendLine("logs_dir=${dir.absolutePath}")
            appendLine("raw_pty_recording=$rawFlag")
            appendLine("crash_count=$crashCount stall_count=$stallCount")
            if (files.isEmpty()) {
                appendLine("files=(empty)")
            } else {
                files.forEach { f -> appendLine("file ${f.name} size=${f.length()}B") }
            }
            if (stats.isEmpty()) {
                appendLine("pty_sessions=(none)")
            } else {
                stats.forEach { st ->
                    val errTotal = st.readErrors + st.writeErrors
                    appendLine(
                        "pty_session s${st.sessionId} rx=${st.rxBytes} tx=${st.txBytes} " +
                            "err=$errTotal slow=${st.slowWrites} max_write_us=${st.maxWriteUs} errno=${st.lastErrno}",
                    )
                }
            }
        }.trimEnd()
    }

    private fun handleTail(args: List<String>): String {
        var target: String? = null
        var linesCount = DEFAULT_TAIL_LINES
        var idx = 0
        while (idx < args.size) {
            val tok = args[idx]
            when {
                tok == "-n" || tok == "--lines" -> {
                    val rawVal = args.getOrNull(idx + 1)
                        ?: throw IllegalArgumentException("Missing line count after $tok")
                    linesCount = parseTailCount(rawVal)
                    idx += 2
                }
                tok.startsWith("-n") && tok.length > 2 -> {
                    linesCount = parseTailCount(tok.substring(2))
                    idx += 1
                }
                tok.startsWith("-") -> throw IllegalArgumentException("Unknown tail flag: $tok")
                target == null -> {
                    if (tok !in VALID_TAIL_TARGETS) {
                        throw IllegalArgumentException(
                            "Invalid tail target: $tok (expected app|io|audit|crash|stall|pty)",
                        )
                    }
                    target = tok
                    idx += 1
                }
                else -> throw IllegalArgumentException("Unexpected argument: $tok")
            }
        }

        val resolvedTarget = target ?: "app"
        flushLogs()
        val dir = logsDirProvider()
        val source = resolveTailFile(dir, resolvedTarget)
            ?: return "(empty: no $resolvedTarget log)"
        if (!source.isFile) {
            return "(empty: no $resolvedTarget log)"
        }
        val lines = RollingFileSink(source, redact = true, enforcePrivatePerm = false).readTail(linesCount)
        if (lines.isEmpty()) {
            return "(empty: ${source.name})"
        }
        return RootSecurityManager.redactSensitive(lines.joinToString("\n"))
    }

    private fun handleIo(args: List<String>): String {
        if (args.size > 1) throw IllegalArgumentException("Usage: marks-logs io [on|off|status]")
        val mode = args.firstOrNull() ?: "status"
        return when (mode) {
            "on" -> {
                setRawIoEnabled(true)
                "pty_raw_io=on"
            }
            "off" -> {
                setRawIoEnabled(false)
                "pty_raw_io=off"
            }
            "status" -> "pty_raw_io=${if (isRawIoEnabled()) "on" else "off"}"
            else -> throw IllegalArgumentException("Usage: marks-logs io [on|off|status]")
        }
    }

    private fun handleClear(args: List<String>): String {
        if (args.size > 1) throw IllegalArgumentException("Usage: marks-logs clear [all|pty|crash|stall|app|io]")
        val scope = args.firstOrNull() ?: "all"
        if (scope !in VALID_CLEAR_SCOPES) {
            throw IllegalArgumentException("Invalid clear scope: $scope (expected all|pty|crash|stall|app|io)")
        }
        flushLogs()
        val dir = logsDirProvider()
        if (!dir.isDirectory) return "cleared $scope files=0"
        val targets = dir.listFiles()?.filter { f ->
            f.isFile && matchesClearScope(f.name, scope)
        }.orEmpty()
        var deleted = 0
        targets.forEach { f ->
            if (runCatching { f.delete() }.getOrDefault(false)) deleted++
        }
        return "cleared $scope files=$deleted"
    }

    private fun matchesClearScope(name: String, scope: String): Boolean {
        if (name == "security-audit.log" || name == "security-audit.log.1") return false
        return when (scope) {
            "crash" -> name.startsWith("crash-") && name.endsWith(".log")
            "stall" -> name.startsWith("stall-") && name.endsWith(".log")
            "pty" -> name.startsWith("pty-io-") && (name.endsWith(".log") || name.endsWith(".log.1"))
            "app" -> name == "app.log" || name == "app.log.1"
            "io" -> name == "io.log" || name == "io.log.1"
            "all" -> matchesClearScope(name, "crash") ||
                matchesClearScope(name, "stall") ||
                matchesClearScope(name, "pty") ||
                matchesClearScope(name, "app") ||
                matchesClearScope(name, "io")
            else -> false
        }
    }

    private fun resolveTailFile(dir: File, target: String): File? = when (target) {
        "app" -> File(dir, "app.log")
        "io" -> File(dir, "io.log")
        "audit" -> File(dir, "security-audit.log")
        "crash" -> findLatestMatching(dir, "crash-", ".log")
        "stall" -> findLatestMatching(dir, "stall-", ".log")
        "pty" -> findLatestMatching(dir, "pty-io-", ".log")
        else -> null
    }

    private fun findLatestMatching(dir: File, prefix: String, suffix: String): File? {
        if (!dir.isDirectory) return null
        return dir.listFiles { _, name ->
            name.startsWith(prefix) && name.endsWith(suffix)
        }?.maxWithOrNull(compareBy<File> { it.lastModified() }.thenBy { it.name })
    }

    private fun parseTailCount(raw: String): Int {
        val parsed = raw.toIntOrNull()
            ?: throw IllegalArgumentException("Invalid line count: $raw")
        if (parsed <= 0) throw IllegalArgumentException("Line count must be positive: $raw")
        return parsed.coerceIn(1, MAX_TAIL_LINES)
    }

    companion object {
        private const val DEFAULT_TAIL_LINES = 50
        private const val MAX_TAIL_LINES = 500
        private val VALID_TAIL_TARGETS = setOf("app", "io", "audit", "crash", "stall", "pty")
        private val VALID_CLEAR_SCOPES = setOf("all", "pty", "crash", "stall", "app", "io")
    }
}
