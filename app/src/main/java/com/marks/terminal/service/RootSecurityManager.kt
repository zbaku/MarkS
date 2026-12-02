package com.marks.terminal.service

import android.system.Os
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Security guardrails: canonical path validation (blocking traversal & symlink escapes),
 * strict read-only protected-partition enforcement for host commands, secret redaction,
 * and bounded audit logging.
 */
object RootSecurityManager {
    private val PROTECTED_PARTITIONS = listOf(
        "/system", "/vendor", "/product", "/odm", "/apex", "/system_ext",
        "/dev/block", "/data/system", "/data/data", "/data/user", "/data/misc", "/data/app",
    )

    private val READONLY_CMDS = setOf(
        "ls", "stat", "cat", "head", "tail", "wc", "file", "readlink", "realpath",
        "md5sum", "sha1sum", "sha256sum", "sha512sum", "cksum",
        "grep", "egrep", "fgrep", "strings", "hexdump", "od", "xxd",
        "du", "df", "diff", "cmp", "comm", "cut", "tr", "basename", "dirname",
        "test", "[", "[[", "echo", "printf", "true", "false",
        "id", "whoami", "pwd", "uname", "lsattr", "readelf", "nm", "which",
        "ps", "pgrep", "lsof", "getprop", "dumpsys", "logcat",
    )
    private val SHELL_BENIGN_BUILTINS = setOf(
        "for", "in", "case", "esac", "fi", "done", "}",
        "continue", "break", "return", "exit", "shift", "set", "unset", ":",
    )
    private val SHELL_BINS = setOf("sh", "bash", "ash", "dash", "zsh", "mksh")
    private val WRAPPER_BINS = setOf(
        "toybox", "busybox", "env", "xargs", "nohup", "nice",
        "timeout", "exec", "command", "time",
    )
    private val SHELL_CMD_PREFIX_WORDS = setOf(
        "do", "then", "else", "elif", "if", "while", "until", "!", "{",
        "export", "local", "readonly", "declare",
    )
    private val UNCONDITIONAL_BLOCK_CMDS = setOf(
        "mke2fs", "su", "sudo", "magisk", "ksud", "apd",
        "nsenter", "unshare", "chroot", "pivot_root",
        "reboot", "poweroff", "halt", "shutdown",
        "setenforce", "insmod", "rmmod", "modprobe",
        "kexec", "flash_image", "fastboot",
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
    private val AUTH_HEADER_REGEX = Regex("(?i)\\b(Authorization\\s*:\\s*(?:Bearer|Basic|Digest|Token|ApiKey)\\s+)([^\\s\\r\\n]+)")
    private val BEARER_REGEX = Regex("(?i)(Bearer\\s+)[A-Za-z0-9._~+/=-]{6,}")
    private val PROXY_CRED_REGEX = Regex("([a-zA-Z0-9+.-]+://)([^/@\\s]+)@")
    private val HEADER_SECRET_REGEX = Regex(
        "(?i)\\b(x-api-key|x-auth-token|x-access-token|api-key)\\b\\s*([:=])\\s*(\"[^\"]*\"|'[^']*'|[^\\s,;]+)",
    )
    private val SECRET_ASSIGN_REGEX = Regex(
        "(?i)((?:\"|')?[A-Za-z0-9_-]*(?:API[_-]?KEY|SECRET|PASS(?:WORD|WD)?|TOKEN|PRIVATE[_-]?KEY|ACCESS[_-]?KEY|AUTH[_-]?KEY|CREDENTIAL)[A-Za-z0-9_-]*(?:\"|')?)\\s*([:=])\\s*(\"[^\"]*\"|'[^']*'|[^\\s,;}\\]]+)",
    )
    private val SCHEMELESS_USERINFO_REGEX = Regex("(?<![:/\\w*])([A-Za-z0-9._%+-]+):([^\\s@:/]{2,})@([A-Za-z0-9.-]+)")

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

    private fun containsDotDotSegment(tok: String): Boolean =
        tok.split('/', '\\').any { it == ".." }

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
        var hasNonReadonlyCmd = false
        var hasProtectedRef = false
        var sawAnyCmd = false
        var hasMultipleCmds = false
        var sawBoundary = false
        var sawCd = false
        var sawDd = false
        var sawOfDangerous = false
        var sawMount = false
        var sawRemount = false
        var sawRw = false
        var sawShell = false
        var sawLnOrMount = false
        var inCpCmd = false
        var cpExpectTargetDir = false
        var cpTargetUnsafe = false
        var cpEndOfOpts = false
        var cpPosCount = 0
        var cpLastPosSafe = false
        var inLnCmd = false
        var expectShellScript = false
        var inEvalCmd = false
        var evalCmdPos = false
        var expectSubcmd = false
        var expectRedirTarget = false
        var inFindCmd = false
        var expectFindExecCmd = false
        val vars = LinkedHashMap<String, String>()
    }

    private fun isEnvAssignmentPrefix(tokBuf: CharSequence): Boolean {
        val eq = tokBuf.indexOf('=')
        if (eq <= 0) return false
        return isEnvAssignment(tokBuf.substring(0, eq + 1))
    }

    private fun scanBacktickSubshell(
        s: String,
        openTickIdx: Int,
        startInCmdPos: Boolean,
        wasCmdPos: Boolean,
        normalizedOwnRoots: List<String>,
        st: HostScanState,
        depth: Int,
    ): Int {
        st.hasMultipleCmds = true
        if (wasCmdPos) st.hasNonReadonlyCmd = true
        val len = s.length
        var btEnd = openTickIdx + 1
        while (btEnd < len && s[btEnd] != '`') {
            btEnd += if (s[btEnd] == '\\' && btEnd + 1 < len) 2 else 1
        }
        if (depth >= MAX_SHELL_DEPTH) {
            st.immediateBlock = true
            return len
        }
        val inner = StringBuilder(btEnd - (openTickIdx + 1))
        var j = openTickIdx + 1
        while (j < btEnd) {
            val ch = s[j]
            if (ch == '\\' && j + 1 < btEnd) {
                val nx = s[j + 1]
                if (nx == '$' || nx == '`' || nx == '\\') {
                    inner.append(nx)
                    j += 2
                    continue
                }
            }
            inner.append(ch)
            j++
        }
        scanShellString(inner.toString(), startInCmdPos, normalizedOwnRoots, st, depth + 1)
        return if (btEnd < len) btEnd + 1 else len
    }

    private fun finalizePendingCp(st: HostScanState) {
        if (!st.inCpCmd) return
        st.inCpCmd = false
        if (st.sawCd || st.cpExpectTargetDir || st.cpTargetUnsafe ||
            st.cpPosCount < 2 || !st.cpLastPosSafe
        ) {
            st.hasNonReadonlyCmd = true
        }
        st.cpExpectTargetDir = false
        st.cpTargetUnsafe = false
        st.cpEndOfOpts = false
        st.cpPosCount = 0
        st.cpLastPosSafe = false
    }

    private fun isSafeCpDestToken(tok: String, normalizedOwnRoots: List<String>): Boolean {
        if (!tok.startsWith("/") || tok.contains('$')) return false
        val norm = normalizeAbsPath(tok) ?: return false
        if (pathMatchesRoot(norm, "/dev")) return false
        if (normalizedOwnRoots.any { own -> pathMatchesRoot(norm, own) }) return true
        if (PROTECTED_PARTITIONS.any { root -> pathMatchesRoot(norm, root) }) return false
        return true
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
            finalizePendingCp(st)
            if (st.sawBoundary && st.sawAnyCmd) {
                st.hasMultipleCmds = true
            }
            st.sawBoundary = false
            st.inFindCmd = false
            st.inLnCmd = false
            st.expectFindExecCmd = false
            st.sawShell = false

            if (base.startsWith("mkfs") || base in UNCONDITIONAL_BLOCK_CMDS) {
                st.immediateBlock = true
                return
            }

            if (isEnvAssignment(tok)) {
                val eq = tok.indexOf('=')
                val name = tok.substring(0, eq)
                val v = tok.substring(eq + 1)
                setScanVar(st, name, v, normalizedOwnRoots)
                if (v.startsWith("/")) {
                    inspectPathToken(v, false, normalizedOwnRoots, st)
                }
            }

            if (base == "eval") {
                st.inEvalCmd = true
                st.evalCmdPos = true
                st.sawAnyCmd = true
                st.expectSubcmd = false
                cmdPos[0] = false
                return
            }

            val isDeclWord = tok == "export" || tok == "local" || tok == "readonly" || tok == "declare"
            val keepCmdPos = base in WRAPPER_BINS ||
                tok in SHELL_CMD_PREFIX_WORDS ||
                isEnvAssignment(tok) ||
                (st.expectSubcmd && (tok.startsWith("-") || tok.all { it in '0'..'9' }))

            if (!keepCmdPos) {
                st.sawAnyCmd = true
                when {
                    base == "dd" -> {
                        st.sawDd = true
                        st.hasNonReadonlyCmd = true
                    }
                    base == "mount" -> {
                        st.sawMount = true
                        st.sawLnOrMount = true
                        st.hasNonReadonlyCmd = true
                    }
                    base == "cd" -> {
                        st.sawCd = true
                        st.hasNonReadonlyCmd = true
                    }
                    base == "ln" -> {
                        st.inLnCmd = true
                        st.sawLnOrMount = true
                        st.hasNonReadonlyCmd = true
                    }
                    base == "cp" -> {
                        st.inCpCmd = true
                        st.cpExpectTargetDir = false
                        st.cpTargetUnsafe = false
                        st.cpEndOfOpts = false
                        st.cpPosCount = 0
                        st.cpLastPosSafe = false
                    }
                    base == "find" -> st.inFindCmd = true
                    base in SHELL_BINS -> st.sawShell = true
                    base !in READONLY_CMDS && tok !in SHELL_BENIGN_BUILTINS -> st.hasNonReadonlyCmd = true
                }
            }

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

        if (st.sawShell) {
            if (tok.startsWith("-") && tok.length >= 2 && tok.indexOf('c', 1) >= 0) {
                st.expectShellScript = true
                st.sawShell = false
            } else if (!tok.startsWith("-")) {
                st.hasNonReadonlyCmd = true
            }
        }
        if (st.inFindCmd) {
            when {
                tok == "-delete" || tok == "-fls" || tok.startsWith("-fprint") -> st.hasNonReadonlyCmd = true
                tok == "-exec" || tok == "-execdir" || tok == "-ok" || tok == "-okdir" -> {
                    st.hasNonReadonlyCmd = true
                    st.expectFindExecCmd = true
                    cmdPos[0] = true
                    return
                }
            }
        }
        if (st.inCpCmd) {
            when {
                st.cpExpectTargetDir -> {
                    st.cpExpectTargetDir = false
                    if (!isSafeCpDestToken(tok, normalizedOwnRoots)) st.cpTargetUnsafe = true
                }
                !st.cpEndOfOpts && tok == "--" -> st.cpEndOfOpts = true
                !st.cpEndOfOpts && tok.startsWith("-") -> {
                    when {
                        tok == "-t" || tok == "--target-directory" -> st.cpExpectTargetDir = true
                        tok.startsWith("--target-directory=") -> {
                            if (!isSafeCpDestToken(tok.removePrefix("--target-directory="), normalizedOwnRoots)) {
                                st.cpTargetUnsafe = true
                            }
                        }
                        tok.startsWith("-t") && tok.length > 2 -> {
                            if (!isSafeCpDestToken(tok.substring(2), normalizedOwnRoots)) {
                                st.cpTargetUnsafe = true
                            }
                        }
                    }
                }
                else -> {
                    st.cpPosCount++
                    st.cpLastPosSafe = isSafeCpDestToken(tok, normalizedOwnRoots)
                }
            }
        }
        if (st.inLnCmd) {
            if (containsDotDotSegment(tok)) {
                st.immediateBlock = true
            }
            if (tok.startsWith("/")) {
                val probe = HostScanState()
                inspectPathToken(tok, false, normalizedOwnRoots, probe)
                if (probe.immediateBlock || probe.hasProtectedRef) {
                    st.immediateBlock = true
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
        if (st.expectShellScript) {
            st.expectShellScript = false
            st.sawShell = false
            if (depth >= MAX_SHELL_DEPTH) {
                st.immediateBlock = true
                return
            }
            val savedEval = st.inEvalCmd
            st.inEvalCmd = false
            scanShellString(tok, true, normalizedOwnRoots, st, depth + 1)
            st.inEvalCmd = savedEval
            if (savedEval) st.evalCmdPos = false
            cmdPos[0] = false
            return
        }
        if (st.inEvalCmd) {
            if (depth >= MAX_SHELL_DEPTH) {
                st.immediateBlock = true
                return
            }
            val startPos = st.evalCmdPos
            val savedEval = st.inEvalCmd
            st.inEvalCmd = false
            val nextPos = scanShellString(tok, startPos, normalizedOwnRoots, st, depth + 1)
            st.inEvalCmd = savedEval
            st.evalCmdPos = nextPos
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
    ): Boolean {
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
                if (!appendTok(tokBuf, s.substring(start, i), st)) return cmdPos[0]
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
                            if (!appendTok(tokBuf, nc.toString(), st)) return cmdPos[0]
                        } else {
                            if (!appendTok(tokBuf, s.substring(i, i + 2), st)) return cmdPos[0]
                        }
                        i += 2
                        continue
                    }
                    if (dc == '$' && i + 1 < len && s[i + 1] == '(') {
                        st.hasMultipleCmds = true
                        if (cmdPos[0] && !isEnvAssignmentPrefix(tokBuf)) {
                            st.hasNonReadonlyCmd = true
                        }
                        if (depth >= MAX_SHELL_DEPTH) {
                            st.immediateBlock = true
                            return cmdPos[0]
                        }
                        val subEnd = findMatchingParen(s, i + 2)
                        scanShellString(s.substring(i + 2, subEnd), true, normalizedOwnRoots, st, depth + 1)
                        i = if (subEnd < len) subEnd + 1 else len
                        continue
                    }
                    if (dc == '`') {
                        val wasCmdPos = cmdPos[0] && !isEnvAssignmentPrefix(tokBuf)
                        i = scanBacktickSubshell(s, i, true, wasCmdPos, normalizedOwnRoots, st, depth)
                        continue
                    }
                    if (dc == '$') {
                        i = consumeVarExpansion(s, i, tokBuf, st)
                        continue
                    }
                    if (!appendTok(tokBuf, dc.toString(), st)) return cmdPos[0]
                    i++
                }
                if (i < len && s[i] == '"') i++
                continue
            }
            if (c == '\\' && i + 1 < len) {
                if (!appendTok(tokBuf, s[i + 1].toString(), st)) return cmdPos[0]
                i += 2
                continue
            }
            if (c == '$' && i + 1 < len && s[i + 1] == '(') {
                val wasCmdPos = cmdPos[0] && !isEnvAssignmentPrefix(tokBuf)
                flushShellToken(tokBuf, sawQuote, cmdPos, normalizedOwnRoots, st, depth)
                sawQuote = false
                finalizePendingCp(st)
                st.sawBoundary = true
                st.hasMultipleCmds = true
                if (wasCmdPos) st.hasNonReadonlyCmd = true
                cmdPos[0] = true
                st.expectRedirTarget = false
                i += 2
                continue
            }
            if (c == '$') {
                i = consumeVarExpansion(s, i, tokBuf, st)
                continue
            }
            if (c == '`') {
                val wasCmdPos = cmdPos[0] && !isEnvAssignmentPrefix(tokBuf)
                flushShellToken(tokBuf, sawQuote, cmdPos, normalizedOwnRoots, st, depth)
                sawQuote = false
                finalizePendingCp(st)
                st.sawBoundary = true
                i = scanBacktickSubshell(s, i, true, wasCmdPos, normalizedOwnRoots, st, depth)
                cmdPos[0] = false
                st.expectRedirTarget = false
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
                val wasCmdPos = cmdPos[0] && !isEnvAssignmentPrefix(tokBuf)
                flushShellToken(tokBuf, sawQuote, cmdPos, normalizedOwnRoots, st, depth)
                sawQuote = false
                if (isCmdBoundaryChar(c)) {
                    if (c == '`' && wasCmdPos) st.hasNonReadonlyCmd = true
                    finalizePendingCp(st)
                    if (st.sawAnyCmd) st.sawBoundary = true
                    cmdPos[0] = true
                    st.expectRedirTarget = false
                    st.expectShellScript = false
                    st.sawShell = false
                    st.inEvalCmd = false
                    st.evalCmdPos = false
                }
                i++
                continue
            }
            if (!appendTok(tokBuf, c.toString(), st)) return cmdPos[0]
            i++
        }
        if (!st.immediateBlock) {
            flushShellToken(tokBuf, sawQuote, cmdPos, normalizedOwnRoots, st, depth)
        }
        return cmdPos[0]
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
                st.sawShell = false
                val savedEval = st.inEvalCmd
                st.inEvalCmd = false
                scanShellString(arg, startInCmdPos = true, normalizedOwnRoots = normalizedOwnRoots, st = st, depth = 0)
                st.inEvalCmd = savedEval
                if (savedEval) st.evalCmdPos = false
                nextArgCmdPos = false
                continue
            }
            if (st.inEvalCmd) {
                val savedEval = st.inEvalCmd
                st.inEvalCmd = false
                st.evalCmdPos = scanShellString(arg, startInCmdPos = st.evalCmdPos, normalizedOwnRoots = normalizedOwnRoots, st = st, depth = 0)
                st.inEvalCmd = savedEval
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

        finalizePendingCp(st)
        if (st.immediateBlock) return true
        if (st.sawDd && st.sawOfDangerous) return true
        if (st.sawMount && st.sawRemount && st.sawRw) st.hasNonReadonlyCmd = true
        if (st.sawLnOrMount && st.hasMultipleCmds) return true
        return st.hasNonReadonlyCmd && st.hasProtectedRef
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
        out = AUTH_HEADER_REGEX.replace(out) { "${it.groupValues[1]}[REDACTED]" }
        out = BEARER_REGEX.replace(out) { "${it.groupValues[1]}[REDACTED]" }
        out = PROXY_CRED_REGEX.replace(out) { "${it.groupValues[1]}***@" }
        out = HEADER_SECRET_REGEX.replace(out) { "${it.groupValues[1]}${it.groupValues[2]} [REDACTED]".replace("  ", " ") }
        out = SECRET_ASSIGN_REGEX.replace(out) { "${it.groupValues[1]}${it.groupValues[2]}[REDACTED]" }
        out = SCHEMELESS_USERINFO_REGEX.replace(out) { "***@${it.groupValues[3]}" }
        return out
    }

    @Synchronized
    fun recordAudit(auditFile: File, event: String, detail: String, maxBytes: Long = 512L * 1024L) {
        auditFile.parentFile?.mkdirs()
        if (auditFile.isFile && auditFile.length() >= maxBytes) {
            val rotated = File(auditFile.parentFile, "${auditFile.name}.1")
            runCatching {
                try {
                    Files.move(
                        auditFile.toPath(),
                        rotated.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(
                        auditFile.toPath(),
                        rotated.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
                runCatching { Os.chmod(rotated.absolutePath, 384) } // 0600
            }
        }
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val safeEvent = event.replace(Regex("[\\r\\n\\t]+"), "_")
        val safeDetail = redactSensitive(detail).replace(Regex("[\\r\\n]+"), " ")
        auditFile.appendText("$ts [$safeEvent] $safeDetail\n")
        runCatching { Os.chmod(auditFile.absolutePath, 384) } // 0600
    }

    @Synchronized
    fun readRecentAudit(auditFile: File, limit: Int = 50): List<String> {
        if (!auditFile.isFile || limit <= 0) return emptyList()
        val lines = runCatching { auditFile.readLines() }.getOrElse { emptyList() }
        return if (lines.size <= limit) lines else lines.takeLast(limit)
    }
}
