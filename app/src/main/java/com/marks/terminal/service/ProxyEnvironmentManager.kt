package com.marks.terminal.service

import android.content.Context
import android.system.Os
import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class ProxyScope { TEMPORARY, SESSION, PERSISTENT }

@Serializable
data class ProxyConfig(
    val httpProxy: String = "",
    val httpsProxy: String = "",
    val allProxy: String = "",
    val noProxy: String = "localhost,127.0.0.1,::1",
) {
    val isEmpty: Boolean
        get() = httpProxy.isBlank() && httpsProxy.isBlank() && allProxy.isBlank()
}

interface ProxyConfigStore {
    fun loadPersistent(): ProxyConfig
    fun savePersistent(config: ProxyConfig)
}

class PrefsProxyConfigStore(private val context: Context) : ProxyConfigStore {
    private val prefs = context.getSharedPreferences("marks_proxy_prefs", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    override fun loadPersistent(): ProxyConfig {
        val raw = prefs.getString("persistent_proxy_v1", null) ?: return ProxyConfig()
        return runCatching { json.decodeFromString<ProxyConfig>(raw) }.getOrElse { ProxyConfig() }
    }

    override fun savePersistent(config: ProxyConfig) {
        prefs.edit().putString("persistent_proxy_v1", json.encodeToString(config)).apply()
    }
}

/**
 * Decoupled 3-scope HTTP/HTTPS/SOCKS proxy coordinator (`TEMPORARY > SESSION > PERSISTENT`)
 * with credential redaction across all status views and logs.
 */
class ProxyEnvironmentManager(
    private val store: ProxyConfigStore,
    private val envOutputFile: File? = null,
) {
    constructor(context: Context) : this(
        store = PrefsProxyConfigStore(context),
        envOutputFile = File(context.filesDir, "run/net/proxy.env"),
    )

    private val stateLock = Any()

    @Volatile
    private var temporaryConfig: ProxyConfig? = null
    private val sessionConfigs = ConcurrentHashMap<String, ProxyConfig>()

    private fun normalizeSessionId(sessionId: String?): String =
        sessionId?.trim()?.takeIf { it.isNotEmpty() } ?: "default"

    fun effectiveConfig(sessionId: String? = null): Pair<ProxyScope?, ProxyConfig> = synchronized(stateLock) {
        effectiveConfigLocked(sessionId)
    }

    private fun effectiveConfigLocked(sessionId: String?): Pair<ProxyScope?, ProxyConfig> {
        val persistent = store.loadPersistent()
        val session = sessionConfigs[normalizeSessionId(sessionId)]
        return resolveEffective(temporaryConfig, session, persistent)
    }

    fun syncEffectiveEnv(sessionId: String? = null): Boolean = synchronized(stateLock) {
        syncEnvFileLocked(effectiveConfigLocked(sessionId).second)
    }

    @Volatile
    var lastEnvSyncOk: Boolean = true
        private set

    @Volatile
    var lastEnvSyncError: String? = null
        private set

    fun setProxy(scope: ProxyScope, config: ProxyConfig, sessionId: String? = null) {
        synchronized(stateLock) {
            val sid = normalizeSessionId(sessionId)
            val prevPersistent = store.loadPersistent()
            val prevTemp = temporaryConfig
            val prevSession = sessionConfigs[sid]

            val nextTemp = if (scope == ProxyScope.TEMPORARY) {
                if (config.isEmpty) null else config
            } else {
                prevTemp
            }
            val nextSession = if (scope == ProxyScope.SESSION) {
                if (config.isEmpty) null else config
            } else {
                prevSession
            }
            val nextPersistent = if (scope == ProxyScope.PERSISTENT) config else prevPersistent

            val nextEffective = resolveEffective(nextTemp, nextSession, nextPersistent).second
            if (!syncEnvFileLocked(nextEffective)) {
                throw IllegalStateException("Failed to sync proxy env file: ${lastEnvSyncError ?: "unknown error"}")
            }

            if (scope == ProxyScope.PERSISTENT) {
                store.savePersistent(config)
            }
            temporaryConfig = nextTemp
            if (scope == ProxyScope.SESSION) {
                if (nextSession == null) sessionConfigs.remove(sid) else sessionConfigs[sid] = nextSession
            }
        }
    }

    fun clearScope(scope: ProxyScope?, sessionId: String? = null) {
        synchronized(stateLock) {
            val sid = normalizeSessionId(sessionId)
            val empty = ProxyConfig()
            val nextTemp = if (scope == ProxyScope.TEMPORARY || scope == null) null else temporaryConfig
            val nextSession = if (scope == ProxyScope.SESSION || scope == null) null else sessionConfigs[sid]
            val nextPersistent = if (scope == ProxyScope.PERSISTENT || scope == null) empty else store.loadPersistent()
            val nextEffective = resolveEffective(nextTemp, nextSession, nextPersistent).second
            if (!syncEnvFileLocked(nextEffective)) {
                throw IllegalStateException("Failed to clear proxy env file: ${lastEnvSyncError ?: "unknown error"}")
            }
            when (scope) {
                ProxyScope.TEMPORARY -> temporaryConfig = null
                ProxyScope.SESSION -> sessionConfigs.remove(sid)
                ProxyScope.PERSISTENT -> store.savePersistent(empty)
                null -> {
                    temporaryConfig = null
                    sessionConfigs.clear()
                    store.savePersistent(empty)
                }
            }
        }
    }

    fun handleCli(args: List<String>, sessionId: String? = null): String = synchronized(stateLock) {
        val sid = normalizeSessionId(sessionId)
        val first = args.firstOrNull() ?: "status"
        if (first == "status" || first == "--status") {
            require(args.size <= 1) { "unexpected argument: ${args[1]}" }
            return@synchronized formatRedactedStatus(sid)
        }
        if (first == "--export") {
            require(args.size <= 1) { "unexpected argument: ${args[1]}" }
            return@synchronized formatShellExports(effectiveConfigLocked(sid).second)
        }
        if (first == "--unset" || first == "unset") {
            return@synchronized handleUnsetCli(args.drop(1), sid)
        }
        val setArgs = when {
            first == "set" -> args.drop(1)
            first.startsWith("-") -> args
            else -> throw IllegalArgumentException("unknown argument: $first")
        }
        val parsedScope = extractScopeArg(setArgs, allowAll = false)
        val scope = parsedScope ?: ProxyScope.PERSISTENT
        val current = when (scope) {
            ProxyScope.TEMPORARY -> temporaryConfig ?: ProxyConfig()
            ProxyScope.SESSION -> sessionConfigs[sid] ?: ProxyConfig()
            ProxyScope.PERSISTENT -> store.loadPersistent()
        }
        val updated = parseSetArgs(setArgs, current)
        setProxy(scope, updated, sid)
        formatRedactedStatus(sid)
    }

    private fun handleUnsetCli(rest: List<String>, sessionId: String?): String {
        var sawAll = false
        var explicitScope: ProxyScope? = null
        var i = 0
        while (i < rest.size) {
            when (val tok = rest[i]) {
                "all", "--all" -> sawAll = true
                "--scope", "-s" -> {
                    val raw = rest.getOrNull(i + 1)
                        ?: throw IllegalArgumentException("missing value for $tok")
                    val sc = parseScopeValue(raw, allowAll = true)
                    if (sc == null) sawAll = true else explicitScope = sc
                    i++
                }
                else -> throw IllegalArgumentException("unknown argument for unset: $tok")
            }
            i++
        }
        clearScope(if (sawAll) null else explicitScope, sessionId)
        return formatRedactedStatus(sessionId)
    }

    fun formatRedactedStatus(sessionId: String? = null): String {
        val (scope, cfg) = effectiveConfig(sessionId)
        if (cfg.isEmpty) return "proxy: disabled (no active configuration)"
        return buildString {
            appendLine("scope=${scope?.name?.lowercase() ?: "none"}")
            if (cfg.httpProxy.isNotBlank()) appendLine("HTTP_PROXY=${redactUrl(cfg.httpProxy)}")
            if (cfg.httpsProxy.isNotBlank()) appendLine("HTTPS_PROXY=${redactUrl(cfg.httpsProxy)}")
            if (cfg.allProxy.isNotBlank()) appendLine("ALL_PROXY=${redactUrl(cfg.allProxy)}")
            if (cfg.noProxy.isNotBlank()) append("NO_PROXY=${cfg.noProxy}")
        }.trimEnd()
    }

    private fun extractScopeArg(args: List<String>, allowAll: Boolean): ProxyScope? {
        var resolved: ProxyScope? = null
        var i = 0
        while (i < args.size) {
            val tok = args[i]
            if (tok == "--scope" || tok == "-s") {
                val raw = args.getOrNull(i + 1) ?: throw IllegalArgumentException("missing value for $tok")
                resolved = parseScopeValue(raw, allowAll)
                i += 2
                continue
            }
            i++
        }
        return resolved
    }

    private fun parseScopeValue(raw: String, allowAll: Boolean): ProxyScope? = when (raw.lowercase()) {
        "temp", "temporary" -> ProxyScope.TEMPORARY
        "session" -> ProxyScope.SESSION
        "persist", "persistent" -> ProxyScope.PERSISTENT
        "all" -> if (allowAll) null else throw IllegalArgumentException("scope 'all' is only valid for unset")
        else -> throw IllegalArgumentException("unknown scope: $raw")
    }

    private fun parseSetArgs(args: List<String>, base: ProxyConfig): ProxyConfig {
        var http = base.httpProxy; var https = base.httpsProxy; var all = base.allProxy; var noP = base.noProxy
        var hasMutation = false
        var i = 0
        while (i < args.size) {
            when (val tok = args[i]) {
                "--scope", "-s" -> {
                    val raw = args.getOrNull(i + 1) ?: throw IllegalArgumentException("missing value for $tok")
                    parseScopeValue(raw, allowAll = false)
                    i++
                }
                "--set" -> {
                    val raw = args.getOrNull(i + 1) ?: throw IllegalArgumentException("missing URL for --set")
                    val u = validateProxyUrl(raw, tok)
                    http = u; https = u; all = u
                    hasMutation = true
                    i++
                }
                "--http" -> {
                    val raw = args.getOrNull(i + 1) ?: throw IllegalArgumentException("missing URL for --http")
                    http = validateProxyUrl(raw, tok)
                    hasMutation = true
                    i++
                }
                "--https" -> {
                    val raw = args.getOrNull(i + 1) ?: throw IllegalArgumentException("missing URL for --https")
                    https = validateProxyUrl(raw, tok)
                    hasMutation = true
                    i++
                }
                "--all" -> {
                    val raw = args.getOrNull(i + 1) ?: throw IllegalArgumentException("missing URL for --all")
                    all = validateProxyUrl(raw, tok)
                    hasMutation = true
                    i++
                }
                "--no-proxy" -> {
                    val raw = args.getOrNull(i + 1) ?: throw IllegalArgumentException("missing value for --no-proxy")
                    require(!raw.contains('\n') && !raw.contains('\r')) { "invalid --no-proxy value" }
                    noP = raw.trim()
                    hasMutation = true
                    i++
                }
                else -> throw IllegalArgumentException("unknown argument: $tok")
            }
            i++
        }
        require(hasMutation) { "no proxy setting specified (use --set, --http, --https, --all, or --no-proxy)" }
        return ProxyConfig(http, https, all, noP)
    }

    private fun validateProxyUrl(raw: String, flag: String): String {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty() && !trimmed.contains('\n') && !trimmed.contains('\r')) {
            "invalid proxy URL for $flag"
        }
        val m = PROXY_URL_REGEX.matchEntire(trimmed)
            ?: throw IllegalArgumentException("invalid proxy URL for $flag: $raw (expected scheme://host:port)")
        val hostPart = m.groupValues[2].substringAfterLast('@')
        require(hostPart.isNotEmpty() && !hostPart.startsWith(":")) {
            "invalid proxy host for $flag: $raw"
        }
        return trimmed
    }

    private fun syncEnvFileLocked(config: ProxyConfig): Boolean {
        val target = envOutputFile ?: return true
        val body = formatShellExports(config)
        val tmp = File(target.parentFile, ".${target.name}.${UUID.randomUUID()}.tmp")
        return runCatching {
            target.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
                    throw IllegalStateException("Failed to create proxy env directory: ${parent.absolutePath}")
                }
            }
            FileOutputStream(tmp).use { fos ->
                fos.write(body.toByteArray(Charsets.UTF_8))
                fos.flush()
                fos.fd.sync()
            }
            runCatching { Os.chmod(tmp.absolutePath, 384) } // 0600
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            runCatching { Os.chmod(target.absolutePath, 384) } // 0600
            lastEnvSyncOk = true
            lastEnvSyncError = null
            true
        }.getOrElse { err ->
            runCatching { tmp.delete() }
            lastEnvSyncOk = false
            lastEnvSyncError = err.message ?: err.javaClass.simpleName
            MarksLog.w(TAG, "Failed to sync proxy env to ${target.absolutePath}", err)
            MarksDiagnostics.recordIoEvent("PROXY", "sync_failed path=${target.absolutePath} err=$lastEnvSyncError")
            false
        }
    }

    companion object {
        private const val TAG = "ProxyEnvManager"
        private val CRED_REGEX = Regex("([a-zA-Z0-9+.-]+://)([^/@\\s]+)@")
        private val PROXY_URL_REGEX = Regex("^(?i)(https?|socks4a?|socks5h?)://([^/\\s]+)(?:/.*)?$")

        fun redactUrl(url: String): String = RootSecurityManager.redactSensitive(CRED_REGEX.replace(url) { mr -> "${mr.groupValues[1]}***@" })

        fun resolveEffective(
            temp: ProxyConfig?,
            session: ProxyConfig?,
            persistent: ProxyConfig,
        ): Pair<ProxyScope?, ProxyConfig> {
            if (temp != null && !temp.isEmpty) return ProxyScope.TEMPORARY to temp
            if (session != null && !session.isEmpty) return ProxyScope.SESSION to session
            return (if (!persistent.isEmpty) ProxyScope.PERSISTENT else null) to persistent
        }

        fun formatShellExports(cfg: ProxyConfig): String = buildString {
            if (cfg.httpProxy.isNotBlank()) appendLine("export HTTP_PROXY='${cfg.httpProxy.replace("'", "'\"'\"'")}' http_proxy='${cfg.httpProxy.replace("'", "'\"'\"'")}'")
            else appendLine("unset HTTP_PROXY http_proxy")
            if (cfg.httpsProxy.isNotBlank()) appendLine("export HTTPS_PROXY='${cfg.httpsProxy.replace("'", "'\"'\"'")}' https_proxy='${cfg.httpsProxy.replace("'", "'\"'\"'")}'")
            else appendLine("unset HTTPS_PROXY https_proxy")
            if (cfg.allProxy.isNotBlank()) appendLine("export ALL_PROXY='${cfg.allProxy.replace("'", "'\"'\"'")}' all_proxy='${cfg.allProxy.replace("'", "'\"'\"'")}'")
            else appendLine("unset ALL_PROXY all_proxy")
            if (!cfg.isEmpty && cfg.noProxy.isNotBlank()) appendLine("export NO_PROXY='${cfg.noProxy.replace("'", "'\"'\"'")}' no_proxy='${cfg.noProxy.replace("'", "'\"'\"'")}'")
        }
    }
}
