package com.marks.terminal.service

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets

data class RootdSessionInfo(
    val id: Int,
    val pid: Int,
    val cols: Int,
    val rows: Int,
    val alive: Boolean,
    val exitCode: Int,
    val title: String,
)

/**
 * Manages lifecycle and control-plane RPCs to the persistent marks-rootd daemon
 * over <filesDir>/run/rootd.sock.
 */
object RootDaemonManager {
    fun socketPath(context: Context): String {
        return File(context.filesDir, "run/rootd.sock").absolutePath
    }

    fun ping(sockPath: String): Boolean {
        if (!File(sockPath).exists()) return false
        return try {
            LocalSocket(LocalSocket.SOCKET_STREAM).use { sock ->
                sock.connect(LocalSocketAddress(sockPath, LocalSocketAddress.Namespace.FILESYSTEM))
                sock.soTimeout = 1000
                sock.outputStream.write("PING\n".toByteArray(StandardCharsets.UTF_8))
                sock.outputStream.flush()
                val resp = sock.inputStream.bufferedReader().readLine()
                resp == "PONG"
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun ensureDaemonRunning(context: Context): Boolean {
        val sockPath = socketPath(context)
        if (ping(sockPath)) {
            ensureTerminfoCompiled(sockPath)
            return true
        }

        val suBin = RootfsInstaller.findSuBinary()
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
                "if [ -f /usr/share/terminfo/xterm-ghostty.terminfo ] && [ ! -f /usr/share/terminfo/x/xterm-ghostty ] && [ -x /usr/bin/tic ]; then /usr/bin/tic -x -o /usr/share/terminfo /usr/share/terminfo/xterm-ghostty.terminfo; fi",
            )
        }
    }

    fun listSessions(sockPath: String): List<RootdSessionInfo> {
        val out = ArrayList<RootdSessionInfo>()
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
                    if (line.startsWith("SESSION ")) {
                        val parts = line.split(' ', limit = 8)
                        if (parts.size >= 8) {
                            out.add(
                                RootdSessionInfo(
                                    id = parts[1].toIntOrNull() ?: continue,
                                    pid = parts[2].toIntOrNull() ?: 0,
                                    cols = parts[3].toIntOrNull() ?: 80,
                                    rows = parts[4].toIntOrNull() ?: 24,
                                    alive = parts[5] == "1",
                                    exitCode = parts[6].toIntOrNull() ?: 0,
                                    title = parts[7],
                                ),
                            )
                        }
                    }
                }
            }
        }
        return out
    }

    fun createSession(sockPath: String, cols: Int, rows: Int, title: String = "bash"): Int {
        LocalSocket(LocalSocket.SOCKET_STREAM).use { sock ->
            sock.connect(LocalSocketAddress(sockPath, LocalSocketAddress.Namespace.FILESYSTEM))
            sock.soTimeout = 3000
            val cleanTitle = title.replace('\n', ' ').replace('\r', ' ').ifBlank { "bash" }
            sock.outputStream.write("NEW $cols $rows $cleanTitle\n".toByteArray(StandardCharsets.UTF_8))
            sock.outputStream.flush()
            val line = sock.inputStream.bufferedReader().readLine() ?: throw IOException("EOF from rootd")
            if (!line.startsWith("OK ")) throw IOException("rootd NEW error: $line")
            return line.removePrefix("OK ").trim().toInt()
        }
    }

    fun resizeSession(sockPath: String, id: Int, cols: Int, rows: Int, wPx: Int, hPx: Int) {
        runCatching {
            LocalSocket(LocalSocket.SOCKET_STREAM).use { sock ->
                sock.connect(LocalSocketAddress(sockPath, LocalSocketAddress.Namespace.FILESYSTEM))
                sock.soTimeout = 1000
                sock.outputStream.write("RESIZE $id $cols $rows $wPx $hPx\n".toByteArray(StandardCharsets.UTF_8))
                sock.outputStream.flush()
                sock.inputStream.bufferedReader().readLine()
            }
        }
    }

    fun killSession(sockPath: String, id: Int) {
        runCatching {
            LocalSocket(LocalSocket.SOCKET_STREAM).use { sock ->
                sock.connect(LocalSocketAddress(sockPath, LocalSocketAddress.Namespace.FILESYSTEM))
                sock.soTimeout = 2000
                sock.outputStream.write("KILL $id\n".toByteArray(StandardCharsets.UTF_8))
                sock.outputStream.flush()
                sock.inputStream.bufferedReader().readLine()
            }
        }
    }

    fun execCommand(sockPath: String, cmd: String): String {
        LocalSocket(LocalSocket.SOCKET_STREAM).use { sock ->
            sock.connect(LocalSocketAddress(sockPath, LocalSocketAddress.Namespace.FILESYSTEM))
            sock.soTimeout = 15000
            val clean = cmd.replace('\n', ';')
            sock.outputStream.write("EXEC $clean\n".toByteArray(StandardCharsets.UTF_8))
            sock.outputStream.flush()
            return sock.inputStream.bufferedReader().readText()
        }
    }

    fun syncClipboardToDaemon(sockPath: String, text: String) {
        runCatching {
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            LocalSocket(LocalSocket.SOCKET_STREAM).use { sock ->
                sock.connect(LocalSocketAddress(sockPath, LocalSocketAddress.Namespace.FILESYSTEM))
                sock.soTimeout = 1000
                sock.outputStream.write("CLIP_SET ${bytes.size}\n".toByteArray(StandardCharsets.UTF_8))
                sock.outputStream.write(bytes)
                sock.outputStream.flush()
                sock.inputStream.bufferedReader().readLine()
            }
        }
    }
}
