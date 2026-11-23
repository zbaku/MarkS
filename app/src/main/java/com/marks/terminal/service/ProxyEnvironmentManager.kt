package com.marks.terminal.service

import android.content.Context
import android.system.Os
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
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

    @Volatile
    private var temporaryConfig: ProxyConfig? = null
    private val sessionConfigs = ConcurrentHashMap<String, ProxyConfig>()

    fun effectiveConfig(sessionId: String? = null): Pair<ProxyScope?, ProxyConfig> {
        val persistent = store.loadPersistent()
        val session = if (!sessionId.isNullOrBlank()) sessionConfigs[sessionId] else null
        return resolveEffective(temporaryConfig, session, persistent)
    }

    fun setProxy(scope: ProxyScope, config: ProxyConfig, sessionId: String? = null) {
        when (scope) {
            ProxyScope.TEMPORARY -> temporaryConfig = if (config.isEmpty) null else config
            ProxyScope.SESSION -> {
                val sid = sessionId?.ifBlank { "default" } ?: "default"
                if (config.isEmpty) sessionConfigs.remove(sid) else sessionConfigs[sid] = config
            }
            ProxyScope.PERSISTENT -> {
                store.savePersistent(config)
                syncEnvFile(config)
            }
        }
    }

    fun clearScope(scope: ProxyScope?, sessionId: String? = null) {
        when (scope) {
            ProxyScope.TEMPORARY -> temporaryConfig = null
            ProxyScope.SESSION -> sessionConfigs.remove(sessionId?.ifBlank { "default" } ?: "default")
            ProxyScope.PERSISTENT -> {
                store.savePersistent(ProxyConfig())
                syncEnvFile(ProxyConfig())
            }
            null -> {
                temporaryConfig = null
                sessionConfigs.clear()
                store.savePersistent(ProxyConfig())
                syncEnvFile(ProxyConfig())
            }
        }
    }

    fun handleCli(args: List<String>, sessionId: String? = null): String {
        val first = args.firstOrNull() ?: "status"
        if (first == "status" || first == "--status") return formatRedactedStatus(sessionId)
        if (first == "--export") return formatShellExports(effectiveConfig(sessionId).second)
        if (first == "--unset" || first == "unset") {
            val sc = parseScope(args)
            clearScope(if (args.contains("all") || args.contains("--all")) null else sc, sessionId)
            return formatRedactedStatus(sessionId)
        }
        val scope = parseScope(args) ?: ProxyScope.PERSISTENT
        val current = when (scope) {
            ProxyScope.TEMPORARY -> temporaryConfig ?: ProxyConfig()
            ProxyScope.SESSION -> sessionConfigs[sessionId?.ifBlank { "default" } ?: "default"] ?: ProxyConfig()
            ProxyScope.PERSISTENT -> store.loadPersistent()
        }
        val updated = parseSetArgs(args, current)
        setProxy(scope, updated, sessionId)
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

    private fun parseScope(args: List<String>): ProxyScope? {
        val idx = args.indexOfFirst { it == "--scope" || it == "-s" }
        val raw = if (idx >= 0 && idx + 1 < args.size) args[idx + 1].lowercase() else return null
        return when (raw) {
            "temp", "temporary" -> ProxyScope.TEMPORARY
            "session" -> ProxyScope.SESSION
            "persist", "persistent" -> ProxyScope.PERSISTENT
            else -> null
        }
    }

    private fun parseSetArgs(args: List<String>, base: ProxyConfig): ProxyConfig {
        var http = base.httpProxy; var https = base.httpsProxy; var all = base.allProxy; var noP = base.noProxy
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--set" -> if (i + 1 < args.size) { val u = args[++i]; http = u; https = u; all = u }
                "--http" -> if (i + 1 < args.size) http = args[++i]
                "--https" -> if (i + 1 < args.size) https = args[++i]
                "--all" -> if (i + 1 < args.size) all = args[++i]
                "--no-proxy" -> if (i + 1 < args.size) noP = args[++i]
            }
            i++
        }
        return ProxyConfig(http, https, all, noP)
    }

    private fun syncEnvFile(config: ProxyConfig) {
        val target = envOutputFile ?: return
        target.parentFile?.mkdirs()
        val body = formatShellExports(config)
        val tmp = File(target.parentFile, "${target.name}.tmp")
        runCatching {
            tmp.writeText(body)
            runCatching { Os.chmod(tmp.absolutePath, 384) } // 0600
            if (!tmp.renameTo(target)) { target.writeText(body); tmp.delete() }
        }
    }

    companion object {
        private val CRED_REGEX = Regex("([a-zA-Z0-9+.-]+://)([^/@\\s]+)@")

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
