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
        "/data/system", "/data/data", "/data/user", "/data/misc", "/data/app",
    )

    private val DESTRUCTIVE_VERBS = setOf("rm", "mv", "rmdir", "chmod", "chown", "truncate", "shred")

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

    fun isDestructiveHostCommand(argv: List<String>): Boolean {
        if (argv.isEmpty()) return true
        val joined = argv.joinToString(" ")
        if (joined.contains("/dev/block")) return true
        if (joined.contains("mkfs") || joined.contains("mke2fs")) return true
        if (Regex("(^|\\s)dd\\s+.*of=/dev/").containsMatchIn(joined)) return true

        val verb = File(argv[0]).name
        val hasDestructiveVerb = verb in DESTRUCTIVE_VERBS ||
            Regex("(^|[\\s;|&])(rm|mv|rmdir|chmod|chown|truncate|shred)\\s").containsMatchIn(joined) ||
            (joined.contains("mount") && joined.contains("remount") && joined.contains("rw"))
        if (!hasDestructiveVerb) return false

        return PROTECTED_PARTITIONS.any { root ->
            Regex("(^|[\\s'\"=;])${Regex.escape(root)}([/\\s'\";]|$)").containsMatchIn(joined)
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
