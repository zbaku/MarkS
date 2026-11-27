package com.marks.terminal.service

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets

data class RootdSessionInfo(
    val id: Int,
    val uuid: String,
    val pid: Int,
    val cols: Int,
    val rows: Int,
    val alive: Boolean,
    val exitCode: Int,
    val exitSig: Int,
    val byteSeq: Long,
    val title: String,
)

data class NewSessionResult(val id: Int, val uuid: String)

data class ForegroundInfo(val cwd: String, val cmdline: String, val processName: String)

data class DaemonHealth(
    val protoVersion: Int,
    val pid: Int,
    val holderPid: Int,
    val sessions: Int,
    val aliveSessions: Int,
    val nsOk: Boolean,
)

/**
 * Manages lifecycle and control-plane v2 RPCs to the persistent marks-rootd daemon
 * over <filesDir>/run/rootd.sock.
 */
object RootDaemonManager {
    const val PROTO_VERSION = 2

    fun socketPath(context: Context): String {
        return File(context.filesDir, "run/rootd.sock").absolutePath
    }

    fun parseSessionLine(line: String): RootdSessionInfo? {
        if (!line.startsWith("SESSION ")) return null
        val parts = line.split(' ', limit = 11)
        if (parts.size < 11) return null
        val id = parts[1].toIntOrNull() ?: return null
        val uuid = parts[2]
        val pid = parts[3].toIntOrNull() ?: return null
        val cols = parts[4].toIntOrNull() ?: return null
        val rows = parts[5].toIntOrNull() ?: return null
        val aliveFlag = parts[6].toIntOrNull() ?: return null
        val exitCode = parts[7].toIntOrNull() ?: return null
        val exitSig = parts[8].toIntOrNull() ?: return null
        val byteSeq = parts[9].toLongOrNull() ?: return null
        return RootdSessionInfo(
            id = id,
            uuid = uuid,
            pid = pid,
            cols = cols,
            rows = rows,
            alive = aliveFlag == 1,
            exitCode = exitCode,
            exitSig = exitSig,
            byteSeq = byteSeq,
            title = parts[10],
        )
    }

    fun parseVersionResponse(line: String?): Int {
        val trimmed = line?.trim().orEmpty()
        if (trimmed.isEmpty()) return 0
        if (trimmed.startsWith("VERSION ")) {
            return trimmed.removePrefix("VERSION ").trim().toIntOrNull() ?: 0
        }
        if (trimmed.startsWith("ERR")) return 1
        return 0
    }

    fun needsDaemonUpgrade(protoVersion: Int): Boolean {
        return protoVersion in 1 until PROTO_VERSION
    }

    fun parseNewSessionResponse(line: String?): NewSessionResult? {
        val trimmed = line?.trim().orEmpty()
        if (!trimmed.startsWith("OK ")) return null
        val parts = trimmed.removePrefix("OK ").trim().split(Regex("\\s+"), limit = 2)
        val id = parts.getOrNull(0)?.toIntOrNull() ?: return null
        val uuid = parts.getOrNull(1)?.trim().orEmpty()
        return NewSessionResult(id = id, uuid = uuid)
    }

    fun parseForegroundInfo(line: String?): ForegroundInfo? {
        if (line == null || !line.startsWith("OK ")) return null
        val body = line.removePrefix("OK ")
        val tabIdx = body.indexOf('\t')
        if (tabIdx <= 0) return null
        val cwd = body.substring(0, tabIdx)
        val cmdline = body.substring(tabIdx + 1)
        val firstToken = cmdline.trim().split(Regex("\\s+"), limit = 2).firstOrNull().orEmpty()
        val unprefixed = firstToken.trimStart('-')
        val procName = unprefixed.substringAfterLast('/').ifBlank { "bash" }
        return ForegroundInfo(cwd = cwd, cmdline = cmdline, processName = procName)
    }

    fun parseHealthResponse(line: String?): DaemonHealth? {
        if (line == null || !line.startsWith("OK ")) return null
        val jsonText = line.removePrefix("OK ").trim()
        if (jsonText.isEmpty()) return null
        return runCatching {
            val obj = Json.parseToJsonElement(jsonText).jsonObject
            DaemonHealth(
                protoVersion = obj["proto"]?.jsonPrimitive?.intOrNull ?: 0,
                pid = obj["pid"]?.jsonPrimitive?.intOrNull ?: 0,
                holderPid = obj["holderPid"]?.jsonPrimitive?.intOrNull ?: -1,
                sessions = obj["sessions"]?.jsonPrimitive?.intOrNull ?: 0,
                aliveSessions = obj["alive"]?.jsonPrimitive?.intOrNull ?: 0,
                nsOk = obj["nsOk"]?.jsonPrimitive?.booleanOrNull ?: false,
            )
        }.getOrNull()
    }

    private fun sendSingleLineRpc(sockPath: String, command: String, timeoutMs: Int = 2000): String? {
        if (!File(sockPath).exists()) return null
        return runCatching {
            LocalSocket(LocalSocket.SOCKET_STREAM).use { sock ->
                sock.connect(LocalSocketAddress(sockPath, LocalSocketAddress.Namespace.FILESYSTEM))
                sock.soTimeout = timeoutMs
                sock.outputStream.write("$command\n".toByteArray(StandardCharsets.UTF_8))
                sock.outputStream.flush()
                sock.inputStream.bufferedReader().readLine()
            }
        }.getOrNull()
    }

    fun ping(sockPath: String): Boolean = sendSingleLineRpc(sockPath, "PING", 1000) == "PONG"

    fun queryVersion(sockPath: String): Int =
        parseVersionResponse(sendSingleLineRpc(sockPath, "VERSION", 1000))

    fun queryHealth(sockPath: String): DaemonHealth? =
        parseHealthResponse(sendSingleLineRpc(sockPath, "HEALTH", 1500))

    fun queryForegroundInfo(sockPath: String, id: Int): ForegroundInfo? =
        parseForegroundInfo(sendSingleLineRpc(sockPath, "FGINFO $id", 1500))

    fun shutdownDaemon(sockPath: String): Boolean =
        sendSingleLineRpc(sockPath, "SHUTDOWN", 2000)?.startsWith("OK") == true

    fun killAllSessions(sockPath: String): Boolean =
        sendSingleLineRpc(sockPath, "KILL_ALL", 3000)?.startsWith("OK") == true

    fun ensureDaemonRunning(context: Context): Boolean {
        val sockPath = socketPath(context)
        val suBin = RootfsInstaller.findSuBinary()
        if (ping(sockPath)) {
            val ver = queryVersion(sockPath)
            if (!needsDaemonUpgrade(ver)) {
                ensureTerminfoCompiled(sockPath)
                return true
            }
            // One-time graceful upgrade from legacy v1 daemon.
            if (!shutdownDaemon(sockPath)) {
                val pidFile = File(context.filesDir, "run/rootd.pid").absolutePath
                RootfsInstaller.runSuCommand(
                    suBin,
                    "if [ -f '$pidFile' ]; then kill -TERM \$(cat '$pidFile') 2>/dev/null || true; fi",
                )
            }
            val stopDeadline = System.currentTimeMillis() + 2000L
            while (System.currentTimeMillis() < stopDeadline && ping(sockPath)) {
                Thread.sleep(50L)
            }
        }

        val rootdBin = File(context.applicationInfo.nativeLibraryDir, "libmarks_rootd.so").absolutePath
        val filesDir = context.filesDir.absolutePath
        val uid = Process.myUid()
        val cmd = "'$rootdBin' --files-dir '$filesDir' --app-uid $uid"
        val (rc, out) = RootfsInstaller.runSuCommand(suBin, cmd)
        if (rc != 0) {
            throw IOException("Failed to start marks-rootd (rc=$rc): $out")
        }

        val deadline = System.currentTimeMillis() + 5000L
        while (System.currentTimeMillis() < deadline) {
            if (ping(sockPath)) {
                ensureTerminfoCompiled(sockPath)
                return true
            }
            Thread.sleep(50L)
        }
        return false
    }

    private fun ensureTerminfoCompiled(sockPath: String) {
        runCatching {
            execCommand(
                sockPath,
                "if [ -f /usr/share/terminfo/xterm-ghostty.terminfo ] && [ ! -f /usr/share/terminfo/x/xterm-ghostty ] && [ -x /usr/bin/tic ]; then /usr/bin/tic -x -o /usr/share/terminfo /usr/share/terminfo/xterm-ghostty.terminfo; fi; " +
                    "if [ -f /etc/profile.d/marks-compat.sh ] && ! grep -q 'COLORFGBG' /etc/profile.d/marks-compat.sh; then printf 'export COLORFGBG=\"\${COLORFGBG:-15;0}\"\\n' >> /etc/profile.d/marks-compat.sh; fi",
            )
        }
    }

    fun listSessions(sockPath: String): List<RootdSessionInfo> {
        val out = ArrayList<RootdSessionInfo>()
        if (!File(sockPath).exists()) return out
        runCatching {
            LocalSocket(LocalSocket.SOCKET_STREAM).use { sock ->
                sock.connect(LocalSocketAddress(sockPath, LocalSocketAddress.Namespace.FILESYSTEM))
                sock.soTimeout = 2000
                sock.outputStream.write("LIST\n".toByteArray(StandardCharsets.UTF_8))
                sock.outputStream.flush()
                val reader = sock.inputStream.bufferedReader()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line == "END") break
                    parseSessionLine(line)?.let(out::add)
                }
            }
        }
        return out
    }

    fun createSessionV2(sockPath: String, cols: Int, rows: Int, title: String = "bash"): NewSessionResult {
        LocalSocket(LocalSocket.SOCKET_STREAM).use { sock ->
            sock.connect(LocalSocketAddress(sockPath, LocalSocketAddress.Namespace.FILESYSTEM))
            sock.soTimeout = 3000
            val cleanTitle = title.replace('\n', ' ').replace('\r', ' ').ifBlank { "bash" }
            sock.outputStream.write("NEW $cols $rows $cleanTitle\n".toByteArray(StandardCharsets.UTF_8))
            sock.outputStream.flush()
            val line = sock.inputStream.bufferedReader().readLine() ?: throw IOException("EOF from rootd")
            return parseNewSessionResponse(line) ?: throw IOException("rootd NEW error: $line")
        }
    }

    fun createSession(sockPath: String, cols: Int, rows: Int, title: String = "bash"): Int =
        createSessionV2(sockPath, cols, rows, title).id

    fun resizeSession(sockPath: String, id: Int, cols: Int, rows: Int, wPx: Int, hPx: Int): Boolean {
        return sendSingleLineRpc(sockPath, "RESIZE $id $cols $rows $wPx $hPx", 1000)?.startsWith("OK") == true
    }

    fun killSession(sockPath: String, id: Int) {
        sendSingleLineRpc(sockPath, "KILL $id", 2000)
    }

    fun execCommand(sockPath: String, cmd: String, timeoutMs: Int = 15000): String {
        LocalSocket(LocalSocket.SOCKET_STREAM).use { sock ->
            sock.connect(LocalSocketAddress(sockPath, LocalSocketAddress.Namespace.FILESYSTEM))
            sock.soTimeout = timeoutMs
            val clean = cmd.replace('\n', ';')
            sock.outputStream.write("EXEC $clean\n".toByteArray(StandardCharsets.UTF_8))
            sock.outputStream.flush()
            return sock.inputStream.bufferedReader().readText()
        }
    }

    // Legacy no-op retained until Stage 4 AndroidBridgeServer (app-bridge.sock) lands.
    @Suppress("UNUSED_PARAMETER")
    fun syncClipboardToDaemon(sockPath: String, text: String) {
        // Intentional no-op: v2 rootd does not handle CLIP_SET on rootd.sock.
    }
}
