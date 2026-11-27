package com.marks.terminal.service

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Security guardrails: canonical path validation (blocking traversal & symlink escapes),
 * destructive host command detection, secret redaction, and bounded audit logging.
 */
object RootSecurityManager {
    private val PROTECTED_PARTITIONS = listOf(
        "/system", "/vendor", "/product", "/odm", "/apex", "/system_ext",
        "/dev/block", "/data/system", "/data/data", "/data/user", "/data/misc", "/data/app",
    )

    private val DESTRUCTIVE_VERBS = setOf(
        "rm", "mv", "rmdir", "chmod", "chown", "truncate", "shred", "unlink", "tee",
    )
    private val SHELL_BINS = setOf("sh", "bash", "ash", "dash", "zsh", "mksh")
    private val WRAPPER_BINS = setOf(
        "toybox", "busybox", "env", "xargs", "nohup", "nice",
        "timeout", "exec", "command", "sudo", "su", "time",
    )
    private val SHELL_CMD_PREFIX_WORDS = setOf(
        "do", "then", "else", "elif", "eval", "export", "local", "readonly", "declare",
    )
    private const val MAX_TOTAL_HOST_ARGV_BYTES = 64 * 1024
    private const val MAX_SCAN_VARS = 32
    private const val MAX_VAR_NAME_LEN = 64
    private const val MAX_VAR_VAL_LEN = 1024
    private const val MAX_SHELL_TOK_LEN = 4096
    private const val MAX_SHELL_DEPTH = 4

    private val PEM_KEY_REGEX = Regex(
        "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----",
    )
    private val BEARER_REGEX = Regex("(?i)(Bearer\\s+)[A-Za-z0-9._~+/=-]{6,}")
    private val PROXY_CRED_REGEX = Regex("([a-zA-Z0-9+.-]+://)([^/@\\s]+)@")
    private val SECRET_ASSIGN_REGEX = Regex(
        "(?i)\\b(ANTHROPIC_API_KEY|OPENAI_API_KEY|GEMINI_API_KEY|GH_TOKEN|GITHUB_TOKEN|AWS_SECRET_ACCESS_KEY|PASSWORD|PASSWD|SECRET|API_KEY|TOKEN)\\b\\s*([:=])\\s*(\"[^\"]*\"|'[^']*'|[^\\s,;]+)",
    )

    fun validateReadablePath(rawPath: String, allowedRoots: List<File>): Result<File> = runCatching {
        require(rawPath.isNotBlank() && !rawPath.contains('\u0000')) { "invalid path" }
        require(!rawPath.split('/', '\\').any { it == ".." }) { "path traversal rejected: $rawPath" }
        val canonical = File(rawPath).canonicalFile
        val inAllowedRoot = allowedRoots.any { root ->
            val rootCanon = root.canonicalFile
            canonical == rootCanon || canonical.path.startsWith(rootCanon.path.trimEnd('/') + "/")
        }
        require(inAllowedRoot) { "path escapes allowed roots: ${canonical.path}" }
        canonical
    }

    fun normalizeAbsPath(raw: String): String? {
        if (!raw.startsWith("/")) return null
        val stack = ArrayList<String>()
        for (seg in raw.split('/')) {
            when {
                seg.isEmpty() || seg == "." -> Unit
                seg == ".." -> if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
                else -> stack.add(seg)
            }
        }
        return if (stack.isEmpty()) "/" else "/" + stack.joinToString("/")
    }

    private fun pathMatchesRoot(normPath: String, root: String): Boolean =
        normPath == root || normPath.startsWith("$root/")

    private fun isEnvAssignment(tok: String): Boolean {
        val eq = tok.indexOf('=')
        if (eq <= 0) return false
        val first = tok[0]
        if (first in '0'..'9') return false
        for (i in 0 until eq) {
            val c = tok[i]
            val ok = (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') || c == '_'
            if (!ok) return false
        }
        return true
    }

    private class HostScanState {
        var immediateBlock = false
        var hasDestructiveVerb = false
        var hasProtectedRef = false
        var sawDd = false
        var sawOfDangerous = false
        var sawMount = false
        var sawRemount = false
        var sawRw = false
        var sawShell = false
        var expectShellScript = false
        var expectSubcmd = false
        var expectRedirTarget = false
        var inFindCmd = false
        var expectFindExecCmd = false
        val vars = LinkedHashMap<String, String>()
    }

    private fun setScanVar(
        st: HostScanState,
        name: String,
        value: String,
        normalizedOwnRoots: List<String>,
    ) {
        if (name.isEmpty() || name.length >= MAX_VAR_NAME_LEN) return
        if (value.length >= MAX_VAR_VAL_LEN) {
            if (value.startsWith("/")) {
                inspectPathToken(value, false, normalizedOwnRoots, st)
            }
            return
        }
        if (st.vars.containsKey(name)) {
            st.vars.remove(name)
        } else if (st.vars.size >= MAX_SCAN_VARS) {
            val eldest = st.vars.keys.firstOrNull()
            if (eldest != null) st.vars.remove(eldest)
        }
        st.vars[name] = value
    }

    private fun inspectPathToken(
        rawPath: String,
        isCmdPos: Boolean,
        normalizedOwnRoots: List<String>,
        st: HostScanState,
    ) {
        if (!rawPath.startsWith("/")) return
        val norm = normalizeAbsPath(rawPath) ?: run {
            st.hasProtectedRef = true
            return
        }
        if (pathMatchesRoot(norm, "/dev/block")) {
            st.immediateBlock = true
            return
        }
        val inOwnRoot = normalizedOwnRoots.any { own -> pathMatchesRoot(norm, own) }
        if (inOwnRoot) return
        if (!isCmdPos && PROTECTED_PARTITIONS.any { root -> pathMatchesRoot(norm, root) }) {
            st.hasProtectedRef = true
        }
    }

    private fun inspectSingleToken(
        tok: String,
        cmdPos: BooleanArray,
        normalizedOwnRoots: List<String>,
        st: HostScanState,
    ) {
        if (tok.isEmpty()) return

        if (st.expectRedirTarget) {
            st.expectRedirTarget = false
            if (tok.startsWith("/")) {
                val probe = HostScanState()
                inspectPathToken(tok, false, normalizedOwnRoots, probe)
                if (probe.immediateBlock || probe.hasProtectedRef) {
                    st.immediateBlock = true
                }
            }
            return
        }

        val slashIdx = tok.lastIndexOf('/')
        val base = if (slashIdx >= 0) tok.substring(slashIdx + 1) else tok

        if (cmdPos[0]) {
            st.inFindCmd = false
            st.expectFindExecCmd = false

            if (base.startsWith("mkfs") || base == "mke2fs") {
                st.immediateBlock = true
                return
            }
            if (base == "dd") st.sawDd = true
            if (base == "mount") st.sawMount = true
            if (base == "find") st.inFindCmd = true
            if (base in DESTRUCTIVE_VERBS) st.hasDestructiveVerb = true
            if (base in SHELL_BINS) st.sawShell = true
            if (base == "eval") st.expectShellScript = true

            if (isEnvAssignment(tok)) {
                val eq = tok.indexOf('=')
                val name = tok.substring(0, eq)
                val v = tok.substring(eq + 1)
                setScanVar(st, name, v, normalizedOwnRoots)
                if (v.startsWith("/")) {
                    inspectPathToken(v, false, normalizedOwnRoots, st)
                }
            }

            val isDeclWord = tok == "export" || tok == "local" || tok == "readonly" || tok == "declare"
            val keepCmdPos = base in WRAPPER_BINS ||
                tok in SHELL_CMD_PREFIX_WORDS ||
                isEnvAssignment(tok) ||
                (st.expectSubcmd && (tok.startsWith("-") || tok.all { it in '0'..'9' }))

            if (tok.startsWith("/")) {
                inspectPathToken(tok, true, normalizedOwnRoots, st)
            }

            if (keepCmdPos) {
                st.expectSubcmd = st.expectSubcmd || (base in WRAPPER_BINS) || isDeclWord
                cmdPos[0] = true
            } else {
                st.expectSubcmd = false
                cmdPos[0] = false
            }
            return
        }

        if (st.sawShell && tok.startsWith("-") && tok.length >= 2 && tok.indexOf('c', 1) >= 0) {
            st.expectShellScript = true
        }
        if (st.inFindCmd) {
            when (tok) {
                "-delete" -> st.hasDestructiveVerb = true
                "-exec", "-execdir", "-ok", "-okdir" -> {
                    st.expectFindExecCmd = true
                    cmdPos[0] = true
                    return
                }
            }
        }

        if (tok.startsWith("of=")) {
            val v = tok.substring(3)
            if (v.startsWith("/")) {
                val norm = normalizeAbsPath(v)
                val inOwnRoot = norm != null && normalizedOwnRoots.any { own -> pathMatchesRoot(norm, own) }
                if (norm == null ||
                    pathMatchesRoot(norm, "/dev") ||
                    (!inOwnRoot && PROTECTED_PARTITIONS.any { root -> pathMatchesRoot(norm, root) })
                ) {
                    st.sawOfDangerous = true
                }
            }
        }

        for (opt in tok.split(',')) {
            if (opt == "remount") st.sawRemount = true
            if (opt == "rw") st.sawRw = true
        }

        if (tok.startsWith("/")) {
            inspectPathToken(tok, false, normalizedOwnRoots, st)
        } else {
            val eq = tok.indexOf('=')
            if (eq >= 0 && eq + 1 < tok.length) {
                val v = tok.substring(eq + 1)
                if (v.startsWith("/")) {
                    inspectPathToken(v, false, normalizedOwnRoots, st)
                }
            }
        }
    }

    private fun isShellSepChar(c: Char): Boolean =
        c == ' ' || c == '\t' || c == '\n' || c == '\r' ||
            c == ';' || c == '|' || c == '&' || c == '(' || c == ')' ||
            c == '`' || c == '<' || c == '>'

    private fun isCmdBoundaryChar(c: Char): Boolean =
        c == ';' || c == '|' || c == '&' || c == '(' || c == '`' || c == '\n'

    private fun isVarStartChar(c: Char): Boolean =
        (c in 'A'..'Z') || (c in 'a'..'z') || c == '_'

    private fun isVarBodyChar(c: Char): Boolean =
        isVarStartChar(c) || (c in '0'..'9')

    private fun appendTok(tokBuf: StringBuilder, text: String, st: HostScanState): Boolean {
        if (tokBuf.length + text.length > MAX_SHELL_TOK_LEN) {
            st.immediateBlock = true
            return false
        }
        tokBuf.append(text)
        return true
    }

    private fun findMatchingParen(s: String, start: Int): Int {
        var depth = 1
        var sq = false
        var dq = false
        var i = start
        val len = s.length
        while (i < len) {
            val c = s[i]
            if (sq) {
                if (c == '\'') sq = false
                i++
                continue
            }
            if (c == '\\' && i + 1 < len) {
                i += 2
                continue
            }
            if (dq) {
                if (c == '"') dq = false
                else if (c == '$' && i + 1 < len && s[i + 1] == '(') {
                    depth++
                    i += 2
                    continue
                }
                i++
                continue
            }
            when (c) {
                '\'' -> sq = true
                '"' -> dq = true
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return len
    }

    private fun consumeVarExpansion(
        s: String,
        pos: Int,
        tokBuf: StringBuilder,
        st: HostScanState,
    ): Int {
        val len = s.length
        if (pos + 1 >= len) {
            appendTok(tokBuf, "$", st)
            return pos + 1
        }
        if (s[pos + 1] == '{') {
            val ns = pos + 2
            if (ns < len && isVarStartChar(s[ns])) {
                var ne = ns + 1
                while (ne < len && isVarBodyChar(s[ne])) ne++
                var close = ne
                var bdepth = 1
                while (close < len && bdepth > 0) {
                    if (s[close] == '\\' && close + 1 < len) {
                        close += 2
                        continue
                    }
                    when (s[close]) {
                        '{' -> bdepth++
                        '}' -> {
                            bdepth--
                            if (bdepth == 0) break
                        }
                    }
                    close++
                }
                if (close < len && s[close] == '}') {
                    val v = st.vars[s.substring(ns, ne)]
                    if (!v.isNullOrEmpty()) {
                        appendTok(tokBuf, v, st)
                    } else if (v == null && ne + 1 < close &&
                        ((s[ne] == ':' && (s[ne + 1] == '-' || s[ne + 1] == '=')) || s[ne] == '-')
                    ) {
                        val fbStart = if (s[ne] == ':') ne + 2 else ne + 1
                        appendTok(tokBuf, s.substring(fbStart, close), st)
                    } else {
                        appendTok(tokBuf, s.substring(pos, close + 1), st)
                    }
                    return close + 1
                }
            }
            appendTok(tokBuf, "\${", st)
            return pos + 2
        }
        if (isVarStartChar(s[pos + 1])) {
            var ne = pos + 2
            while (ne < len && isVarBodyChar(s[ne])) ne++
            val name = s.substring(pos + 1, ne)
            val v = st.vars[name]
            if (v != null) {
                appendTok(tokBuf, v, st)
            } else {
                appendTok(tokBuf, s.substring(pos, ne), st)
            }
            return ne
        }
        appendTok(tokBuf, "$", st)
        return pos + 1
    }

    private fun flushShellToken(
        tokBuf: StringBuilder,
        sawQuote: Boolean,
        cmdPos: BooleanArray,
        normalizedOwnRoots: List<String>,
        st: HostScanState,
        depth: Int,
    ) {
        if (tokBuf.isEmpty() && !sawQuote) return
        if (tokBuf.isEmpty()) {
            cmdPos[0] = false
            return
        }
        val tok = tokBuf.toString()
        tokBuf.setLength(0)
        if (st.expectShellScript && depth < MAX_SHELL_DEPTH) {
            st.expectShellScript = false
            scanShellString(tok, true, normalizedOwnRoots, st, depth + 1)
            cmdPos[0] = false
            return
        }
        inspectSingleToken(tok, cmdPos, normalizedOwnRoots, st)
    }

    private fun scanShellString(
        s: String,
        startInCmdPos: Boolean,
        normalizedOwnRoots: List<String>,
        st: HostScanState,
        depth: Int = 0,
    ) {
        val cmdPos = booleanArrayOf(startInCmdPos)
        val tokBuf = StringBuilder()
        var sawQuote = false
        var i = 0
        val len = s.length
        while (i < len && !st.immediateBlock) {
            val c = s[i]
            if (c == '\'') {
                sawQuote = true
                i++
                val start = i
                while (i < len && s[i] != '\'') i++
                if (!appendTok(tokBuf, s.substring(start, i), st)) return
                if (i < len && s[i] == '\'') i++
                continue
            }
            if (c == '"') {
                sawQuote = true
                i++
                while (i < len && s[i] != '"' && !st.immediateBlock) {
                    val dc = s[i]
                    if (dc == '\\' && i + 1 < len) {
                        val nc = s[i + 1]
                        if (nc == '"' || nc == '\\' || nc == '$' || nc == '`') {
                            if (!appendTok(tokBuf, nc.toString(), st)) return
                        } else {
                            if (!appendTok(tokBuf, s.substring(i, i + 2), st)) return
                        }
                        i += 2
                        continue
                    }
                    if (dc == '$' && i + 1 < len && s[i + 1] == '(' && depth < MAX_SHELL_DEPTH) {
                        val subEnd = findMatchingParen(s, i + 2)
                        scanShellString(s.substring(i + 2, subEnd), true, normalizedOwnRoots, st, depth + 1)
                        i = if (subEnd < len) subEnd + 1 else len
                        continue
                    }
                    if (dc == '`') {
                        var btEnd = i + 1
                        while (btEnd < len && s[btEnd] != '`') {
                            btEnd += if (s[btEnd] == '\\' && btEnd + 1 < len) 2 else 1
                        }
                        if (depth < MAX_SHELL_DEPTH) {
                            scanShellString(s.substring(i + 1, btEnd), true, normalizedOwnRoots, st, depth + 1)
                        }
                        i = if (btEnd < len) btEnd + 1 else len
                        continue
                    }
                    if (dc == '$') {
                        i = consumeVarExpansion(s, i, tokBuf, st)
                        continue
                    }
                    if (!appendTok(tokBuf, dc.toString(), st)) return
                    i++
                }
                if (i < len && s[i] == '"') i++
                continue
            }
            if (c == '\\' && i + 1 < len) {
                if (!appendTok(tokBuf, s[i + 1].toString(), st)) return
                i += 2
                continue
            }
            if (c == '$' && i + 1 < len && s[i + 1] == '(') {
                flushShellToken(tokBuf, sawQuote, cmdPos, normalizedOwnRoots, st, depth)
                sawQuote = false
                cmdPos[0] = true
                st.expectRedirTarget = false
                i += 2
                continue
            }
            if (c == '$') {
                i = consumeVarExpansion(s, i, tokBuf, st)
                continue
            }
            if (c == '>') {
                if (!sawQuote && tokBuf.isNotEmpty() && tokBuf.all { it in '0'..'9' }) {
                    tokBuf.setLength(0)
                } else {
                    flushShellToken(tokBuf, sawQuote, cmdPos, normalizedOwnRoots, st, depth)
                    sawQuote = false
                }
                i++
                if (i < len && s[i] == '>') i++
                if (i < len && s[i] == '&') {
                    i++
                    st.expectRedirTarget = false
                } else {
                    st.expectRedirTarget = true
                }
                continue
            }
            if (isShellSepChar(c)) {
                flushShellToken(tokBuf, sawQuote, cmdPos, normalizedOwnRoots, st, depth)
                sawQuote = false
                if (isCmdBoundaryChar(c)) {
                    cmdPos[0] = true
                    st.expectRedirTarget = false
                    st.expectShellScript = false
                }
                i++
                continue
            }
            if (!appendTok(tokBuf, c.toString(), st)) return
            i++
        }
        if (!st.immediateBlock) {
            flushShellToken(tokBuf, sawQuote, cmdPos, normalizedOwnRoots, st, depth)
        }
    }

    fun isDestructiveHostCommand(
        argv: List<String>,
        allowedOwnRoots: List<String> = emptyList(),
    ): Boolean {
        if (argv.isEmpty() || argv[0].isEmpty()) return true
        var totalBytes = 0
        for (a in argv) {
            val bytes = a.toByteArray(Charsets.UTF_8).size + 1
            if (bytes > MAX_TOTAL_HOST_ARGV_BYTES - totalBytes) return true
            totalBytes += bytes
        }

        val normalizedOwnRoots = allowedOwnRoots.mapNotNull { r ->
            normalizeAbsPath(r)?.trimEnd('/')?.takeIf { it.length > 1 }
        }
        val st = HostScanState()
        var nextArgCmdPos = true

        for (arg in argv) {
            if (st.immediateBlock) break
            var hasShellMeta = false
            for (ch in arg) {
                if (isShellSepChar(ch)) {
                    hasShellMeta = true
                    break
                }
            }
            if (st.expectShellScript) {
                st.expectShellScript = false
                scanShellString(arg, startInCmdPos = true, normalizedOwnRoots = normalizedOwnRoots, st = st)
                nextArgCmdPos = false
                continue
            }
            if (hasShellMeta) {
                scanShellString(arg, startInCmdPos = nextArgCmdPos, normalizedOwnRoots = normalizedOwnRoots, st = st)
                nextArgCmdPos = st.expectSubcmd || st.expectFindExecCmd
            } else {
                val cmdPos = booleanArrayOf(nextArgCmdPos || st.expectSubcmd || st.expectFindExecCmd)
                inspectSingleToken(arg, cmdPos, normalizedOwnRoots, st)
                nextArgCmdPos = cmdPos[0]
            }
        }

        if (st.immediateBlock) return true
        if (st.sawDd && st.sawOfDangerous) return true
        if (st.sawMount && st.sawRemount && st.sawRw) st.hasDestructiveVerb = true
        return st.hasDestructiveVerb && st.hasProtectedRef
    }

    fun guardHostSuCommand(
        command: String,
        allowedOwnRoots: List<String> = emptyList(),
        auditFile: File? = null,
    ) {
        if (isDestructiveHostCommand(listOf("/system/bin/sh", "-c", command), allowedOwnRoots)) {
            if (auditFile != null) {
                runCatching { recordAudit(auditFile, "HOST_SU_BLOCKED", command) }
            }
            throw SecurityException("Blocked destructive host su command")
        }
    }

    fun redactSensitive(text: String): String {
        var out = PEM_KEY_REGEX.replace(text, "[REDACTED_PRIVATE_KEY]")
        out = BEARER_REGEX.replace(out) { "${it.groupValues[1]}[REDACTED]" }
        out = PROXY_CRED_REGEX.replace(out) { "${it.groupValues[1]}***@" }
        out = SECRET_ASSIGN_REGEX.replace(out) { "${it.groupValues[1]}${it.groupValues[2]}[REDACTED]" }
        return out
    }

    @Synchronized
    fun recordAudit(auditFile: File, event: String, detail: String, maxBytes: Long = 512L * 1024L) {
        auditFile.parentFile?.mkdirs()
        if (auditFile.isFile && auditFile.length() >= maxBytes) {
            val rotated = File(auditFile.parentFile, "${auditFile.name}.1")
            rotated.delete()
            auditFile.renameTo(rotated)
        }
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val safeEvent = event.replace(Regex("[\\r\\n\\t]+"), "_")
        val safeDetail = redactSensitive(detail).replace(Regex("[\\r\\n]+"), " ")
        auditFile.appendText("$ts [$safeEvent] $safeDetail\n")
    }

    @Synchronized
    fun readRecentAudit(auditFile: File, limit: Int = 50): List<String> {
        if (!auditFile.isFile || limit <= 0) return emptyList()
        val lines = runCatching { auditFile.readLines() }.getOrElse { emptyList() }
        return if (lines.size <= limit) lines else lines.takeLast(limit)
    }
}
