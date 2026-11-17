package com.marks.terminal.service

import android.content.Context
import android.util.Log
import com.marks.terminal.BuildConfig
import java.io.File
import java.io.IOException
import java.util.zip.GZIPInputStream

/**
 * Extracts the bundled Ubuntu 26.04.1 LTS base archive into <filesDir>/rootfs
 * and runs bootstrap-marks.sh via system root (Magisk su).
 */
object RootfsInstaller {
    private const val TAG = "RootfsInstaller"
    private const val ASSET_TAR_GZ = "ubuntu-base-26.04.1-base-arm64.tar.gz"
    private const val ASSET_TAR = "ubuntu-base-26.04.1-base-arm64.tar"

    fun findSuBinary(): String {
        val candidates = listOf(
            "/debug_ramdisk/su",
            "/sbin/su",
            "/system/bin/su",
            "/system/xbin/su",
            "/su/bin/su",
        )
        return candidates.firstOrNull { File(it).canExecute() } ?: "su"
    }

    fun isInstalled(filesDir: File): Boolean {
        return File(filesDir, ".marks-installed-version").exists()
    }

    fun ensureInstalled(
        context: Context,
        onProgress: (String) -> Unit,
    ) {
        val filesDir = context.filesDir
        val rootfs = File(filesDir, "rootfs")
        val marker = File(filesDir, ".marks-installed-version")
        val suBin = findSuBinary()
        val currentVersion = "${BuildConfig.VERSION_CODE}"
        val installedVersion = if (marker.exists()) runCatching { marker.readText().trim() }.getOrNull() else null

        if (installedVersion == currentVersion && RootDaemonManager.ping(RootDaemonManager.socketPath(context))) {
            return
        }

        if (!marker.exists()) {
            onProgress("正在请求 Root 权限（请在 Magisk 弹窗中点击允许）...")
            val (suRc, suOut) = runSuCommand(suBin, "id -u")
            if (suRc != 0 || !suOut.trim().endsWith("0")) {
                throw IOException("未获得 Magisk Root 授权，请在 Magisk 中允许 MarkS 后点重试")
            }

            onProgress("正在准备 Ubuntu 26.04.1 LTS 根文件系统...")
            val assetList = context.assets.list("")?.toSet() ?: emptySet()
            val (assetName, isGzip) = when {
                ASSET_TAR_GZ in assetList -> ASSET_TAR_GZ to true
                ASSET_TAR in assetList -> ASSET_TAR to false
                else -> throw IOException("Missing Ubuntu rootfs asset in APK")
            }

            val rootfsPath = rootfs.absolutePath
            val pidFile = File(filesDir, "run/rootd.pid").absolutePath
            val rootdBin = File(context.applicationInfo.nativeLibraryDir, "libmarks_rootd.so").absolutePath
            val tarCmd = "if [ -f '$pidFile' ]; then kill -9 \$(cat '$pidFile') 2>/dev/null || true; fi; rm -rf '$rootfsPath' '${filesDir.absolutePath}/run' && mkdir -p '$rootfsPath' && '$rootdBin' --extract-tar - '$rootfsPath'"

            val proc = ProcessBuilder(suBin, "-c", tarCmd)
                .redirectErrorStream(true)
                .start()

            val errOutput = StringBuilder()
            val readerThread = Thread {
                proc.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (errOutput.length < 4096) errOutput.appendLine(line)
                    }
                }
            }.apply { start() }

            var totalBytes = 0L
            val rawStream = context.assets.open(assetName)
            val tarStream = if (isGzip) GZIPInputStream(rawStream, 65536) else rawStream
            tarStream.use { inp ->
                proc.outputStream.use { out ->
                    val buf = ByteArray(65536)
                    var lastMb = -1L
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        totalBytes += n
                        val mb = totalBytes / (1024 * 1024)
                        if (mb != lastMb) {
                            lastMb = mb
                            onProgress("正在解压 Ubuntu 26.04.1 LTS... $mb MB")
                        }
                    }
                    out.flush()
                }
            }

            val rc = proc.waitFor()
            readerThread.join(2000)
            if (rc != 0) {
                throw IOException("tar extraction failed (rc=$rc): $errOutput")
            }
        }

        if (installedVersion != currentVersion) {
            onProgress("正在配置 MarkS 底层兼容层...")
            runBootstrap(context, suBin, rootfs, currentVersion)
            marker.writeText(currentVersion)
        }
    }

    fun resetContainer(
        context: Context,
        onProgress: (String) -> Unit,
    ) {
        val suBin = findSuBinary()
        val filesDir = context.filesDir
        val rootfsPath = File(filesDir, "rootfs").absolutePath
        val pidFile = File(filesDir, "run/rootd.pid").absolutePath
        File(filesDir, ".marks-installed-version").delete()
        onProgress("正在停止 marks-rootd 并重置容器...")
        runSuCommand(
            suBin,
            "if [ -f '$pidFile' ]; then kill -9 \$(cat '$pidFile') 2>/dev/null || true; fi; rm -rf '$rootfsPath' '${filesDir.absolutePath}/run'",
        )
        ensureInstalled(context, onProgress)
    }

    private fun runBootstrap(
        context: Context,
        suBin: String,
        rootfs: File,
        versionTag: String,
    ) {
        val filesDir = context.filesDir
        val bootstrapFile = File(filesDir, "bootstrap-marks.sh")
        val terminfoFile = File(filesDir, "xterm-ghostty.terminfo")

        context.assets.open("bootstrap-marks.sh").use { inp ->
            bootstrapFile.outputStream().use { out -> inp.copyTo(out) }
        }
        context.assets.open("xterm-ghostty.terminfo").use { inp ->
            terminfoFile.outputStream().use { out -> inp.copyTo(out) }
        }

        val nativeDir = context.applicationInfo.nativeLibraryDir
        val rootfsPath = rootfs.absolutePath
        val cmd = buildString {
            append("mkdir -p '$rootfsPath/usr/share/terminfo' && ")
            append("cp -f '${terminfoFile.absolutePath}' '$rootfsPath/usr/share/terminfo/xterm-ghostty.terminfo' && ")
            append("sh '${bootstrapFile.absolutePath}' '$rootfsPath' '$nativeDir' && ")
            append("printf '%s\\n' '$versionTag' > '$rootfsPath/.marks-provisioned'")
        }
        val (rc, output) = runSuCommand(suBin, cmd)
        if (rc != 0) {
            Log.e(TAG, "bootstrap-marks.sh failed rc=$rc: $output")
            throw IOException("bootstrap-marks.sh failed (rc=$rc): $output")
        }
    }

    fun runSuCommand(suBin: String, command: String): Pair<Int, String> {
        val proc = ProcessBuilder(suBin, "-c", command)
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader().readText()
        val rc = proc.waitFor()
        return rc to output
    }
}
