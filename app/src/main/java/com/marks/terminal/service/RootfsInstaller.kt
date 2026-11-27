package com.marks.terminal.service

import android.content.Context
import android.util.Log
import com.marks.terminal.BuildConfig
import java.io.File
import java.io.IOException
import java.util.zip.GZIPInputStream

/**
 * Extracts the bundled Ubuntu 26.04 LTS full archive into <filesDir>/rootfs,
 * seeds layered persistence directories (<filesDir>/persist), and runs bootstrap-marks.sh.
 */
object RootfsInstaller {
    private const val TAG = "RootfsInstaller"
    private const val ASSET_TAR_GZ = "ubuntu-26.04-lts-full-arm64.tar.gz"
    private const val ASSET_TAR = "ubuntu-26.04-lts-full-arm64.tar"
    private val installLock = Any()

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

    fun gracefulStopDaemon(
        context: Context,
        suBin: String = findSuBinary(),
        killSessions: Boolean = true,
    ) {
        val sockPath = RootDaemonManager.socketPath(context)
        if (RootDaemonManager.ping(sockPath)) {
            if (killSessions) {
                RootDaemonManager.killAllSessions(sockPath)
            }
            RootDaemonManager.shutdownDaemon(sockPath)
            val deadline = System.currentTimeMillis() + 2000L
            while (System.currentTimeMillis() < deadline && RootDaemonManager.ping(sockPath)) {
                Thread.sleep(50L)
            }
        }

        val runDirFile = File(context.filesDir, "run")
        if (!runDirFile.exists() && !killSessions) return
        val runDir = runDirFile.absolutePath
        val filesDirPath = context.filesDir.absolutePath
        val stopWorkers = if (killSessions) {
            """
            for f in '$runDir'/sessions/sess-*.json; do
                [ -f "${'$'}f" ] || continue
                wpid=$(sed -n 's/.*"workerPid":\([0-9]*\).*/\1/p' "${'$'}f" | head -n1)
                if [ -n "${'$'}wpid" ]; then
                    kill -TERM "${'$'}wpid" 2>/dev/null || true
                    i=0; while [ "${'$'}i" -lt 10 ] && kill -0 "${'$'}wpid" 2>/dev/null; do sleep 0.05; i=$((i+1)); done
                    kill -0 "${'$'}wpid" 2>/dev/null && kill -KILL "${'$'}wpid" 2>/dev/null || true
                fi
            done
            """.trimIndent()
        } else {
            ""
        }

        val killOrphanRootd = if (killSessions) {
            """
            for p in /proc/[0-9]*/cmdline; do
                [ -r "${'$'}p" ] || continue
                cmd=$(tr '\0' ' ' < "${'$'}p" 2>/dev/null || true)
                first=${'$'}{cmd%% *}
                case "${'$'}first" in
                    */libmarks_rootd.so|libmarks_rootd.so)
                        case "${'$'}cmd" in
                            *"$filesDirPath"*)
                                opid=${'$'}{p#/proc/}; opid=${'$'}{opid%/cmdline}
                                kill -TERM "${'$'}opid" 2>/dev/null || true
                                i=0; while [ "${'$'}i" -lt 10 ] && kill -0 "${'$'}opid" 2>/dev/null; do sleep 0.05; i=$((i+1)); done
                                kill -0 "${'$'}opid" 2>/dev/null && kill -KILL "${'$'}opid" 2>/dev/null || true
                                ;;
                        esac
                        ;;
                esac
            done
            """.trimIndent()
        } else {
            ""
        }

        val pidFile = "$runDir/rootd.pid"
        val cleanupCmd = """
            $stopWorkers
            if [ -f '$pidFile' ]; then
                rpid=$(cat '$pidFile' 2>/dev/null || true)
                if [ -n "${'$'}rpid" ]; then
                    kill -TERM "${'$'}rpid" 2>/dev/null || true
                    i=0; while [ "${'$'}i" -lt 10 ] && kill -0 "${'$'}rpid" 2>/dev/null; do sleep 0.05; i=$((i+1)); done
                    kill -0 "${'$'}rpid" 2>/dev/null && kill -KILL "${'$'}rpid" 2>/dev/null || true
                fi
            fi
            $killOrphanRootd
        """.trimIndent()
        runSuCommand(
            suBin,
            cleanupCmd,
            allowedOwnRoots = ownAllowedRoots(context.filesDir),
            auditFile = auditLogFile(context.filesDir),
        )
    }

    fun ensureInstalled(
        context: Context,
        onProgress: (String) -> Unit,
    ) = synchronized(installLock) {
        val filesDir = context.filesDir
        val rootfs = File(filesDir, "rootfs")
        val persistDir = File(filesDir, "persist")
        if (File(filesDir, "persist.prev").exists() &&
            (!persistDir.exists() || File(filesDir, ContainerBackupManager.RESTORE_JOURNAL_NAME).exists())
        ) {
            ContainerBackupManager(context).recoverInterruptedRestore()
        }
        val marker = File(filesDir, ".marks-installed-version")
        val bootstrapMarker = File(filesDir, ".marks-bootstrap-version")
        val suBin = findSuBinary()
        val rootfsVersion = "${BuildConfig.VERSION_CODE}-r6"
        val bootstrapVersion = "${BuildConfig.VERSION_CODE}-r6-b3"
        val installedVersion = if (marker.exists()) runCatching { marker.readText().trim() }.getOrNull() else null
        val installedBootstrap = if (bootstrapMarker.exists()) runCatching { bootstrapMarker.readText().trim() }.getOrNull() else null

        if (installedVersion == rootfsVersion &&
            installedBootstrap == bootstrapVersion &&
            RootDaemonManager.ping(RootDaemonManager.socketPath(context))
        ) {
            return@synchronized
        }

        val needExtract = !marker.exists() || installedVersion != rootfsVersion
        if (needExtract) {
            onProgress("正在请求 Root 权限（请在 Magisk 弹窗中点击允许）...")
            val (suRc, suOut) = runSuCommand(suBin, "id -u")
            if (suRc != 0 || !suOut.trim().endsWith("0")) {
                throw IOException("未获得 Magisk Root 授权，请在 Magisk 中允许 MarkS 后点重试")
            }

            onProgress("正在准备 Ubuntu 26.04 LTS 根文件系统...")
            val assetList = context.assets.list("")?.toSet() ?: emptySet()
            val (assetName, isGzip) = when {
                ASSET_TAR_GZ in assetList -> ASSET_TAR_GZ to true
                ASSET_TAR in assetList -> ASSET_TAR to false
                else -> throw IOException("Missing Ubuntu rootfs asset in APK")
            }

            gracefulStopDaemon(context, suBin, killSessions = true)
            val rootfsPath = rootfs.absolutePath
            val runPath = File(filesDir, "run").absolutePath
            val resetRunTargets = "'$runPath/host' '$runPath/sessions' '$runPath/rootd.sock' '$runPath/rootd.pid' '$runPath/audit.log'"
            val rootdBin = File(context.applicationInfo.nativeLibraryDir, "libmarks_rootd.so").absolutePath
            val cleanCmd = "rm -rf '$rootfsPath' $resetRunTargets && mkdir -p '$rootfsPath'"
            val (cleanRc, cleanOut) = runSuCommand(
                suBin,
                cleanCmd,
                allowedOwnRoots = ownAllowedRoots(filesDir),
                auditFile = auditLogFile(filesDir),
            )
            if (cleanRc != 0) {
                throw IOException("Failed to prepare rootfs directory (rc=$cleanRc): $cleanOut")
            }
            val tarCmd = "'$rootdBin' --extract-tar - '$rootfsPath'"
            RootSecurityManager.guardHostSuCommand(
                tarCmd,
                allowedOwnRoots = ownAllowedRoots(filesDir),
                auditFile = auditLogFile(filesDir),
            )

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
                            onProgress("正在解压 Ubuntu 26.04 LTS... $mb MB")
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

        if (needExtract || installedBootstrap != bootstrapVersion) {
            onProgress("正在配置 MarkS 底层兼容层...")
            if (!needExtract) {
                gracefulStopDaemon(context, suBin, killSessions = true)
            }
            ensurePersistSeeded(suBin, filesDir, rootfs)
            runBootstrap(context, suBin, rootfs, persistDir, bootstrapVersion)
            grantAllFilesAccess(suBin)
            bootstrapMarker.writeText(bootstrapVersion)
            marker.writeText(rootfsVersion)
            TerminalForegroundService.rebindBridgeAndDns(context)
        }
    }

    fun resetContainer(
        context: Context,
        onProgress: (String) -> Unit,
    ) {
        resetContainer(context, clearPersist = false, onProgress = onProgress)
    }

    fun resetContainer(
        context: Context,
        clearPersist: Boolean = false,
        onProgress: (String) -> Unit,
    ) = synchronized(installLock) {
        val suBin = findSuBinary()
        val filesDir = context.filesDir
        val rootfsPath = File(filesDir, "rootfs").absolutePath
        val runPath = File(filesDir, "run").absolutePath
        val persistPath = File(filesDir, "persist").absolutePath
        File(filesDir, ".marks-installed-version").delete()
        File(filesDir, ".marks-bootstrap-version").delete()
        onProgress(
            if (clearPersist) "正在停止守护并清除容器与持久化数据..."
            else "正在优雅停止守护并重建基础系统（保留持久化数据）...",
        )
        gracefulStopDaemon(context, suBin, killSessions = true)
        val resetRunTargets = "'$runPath/host' '$runPath/sessions' '$runPath/rootd.sock' '$runPath/rootd.pid' '$runPath/audit.log'"
        val rmTargets = if (clearPersist) "'$rootfsPath' $resetRunTargets '$persistPath'" else "'$rootfsPath' $resetRunTargets"
        runSuCommand(
            suBin,
            "rm -rf $rmTargets",
            allowedOwnRoots = ownAllowedRoots(filesDir),
            auditFile = auditLogFile(filesDir),
        )
        ensureInstalled(context, onProgress)
        TerminalForegroundService.rebindBridgeAndDns(context)
    }

    private fun ensurePersistSeeded(suBin: String, filesDir: File, rootfs: File) {
        val persistPath = File(filesDir, "persist").absolutePath
        val rootfsPath = rootfs.absolutePath
        val cmd = """
            set -e
            mkdir -p '$persistPath'
            seed_layer() {
                src="$rootfsPath/${'$'}1"; dst="$persistPath/${'$'}2"; mode="${'$'}3"
                mkdir -p "${'$'}dst" && chmod "${'$'}mode" "${'$'}dst"
                if [ ! -f "${'$'}dst/.marks-seeded" ]; then
                    if [ -d "${'$'}src" ] && [ -n "${'$'}(ls -A "${'$'}src" 2>/dev/null)" ]; then
                        cp -a "${'$'}src/." "${'$'}dst/" 2>/dev/null || cp -rpf "${'$'}src/." "${'$'}dst/"
                    fi
                    : > "${'$'}dst/.marks-seeded"
                fi
            }
            seed_layer root root 0700
            seed_layer home home 0755
            seed_layer usr/local usr_local 0755
        """.trimIndent()
        val (rc, out) = runSuCommand(
            suBin,
            cmd,
            allowedOwnRoots = ownAllowedRoots(filesDir),
            auditFile = auditLogFile(filesDir),
        )
        if (rc != 0) {
            Log.e(TAG, "ensurePersistSeeded failed rc=$rc: $out")
            throw IOException("ensurePersistSeeded failed (rc=$rc): $out")
        }
    }

    private fun grantAllFilesAccess(suBin: String) {
        val (rc, out) = runSuCommand(
            suBin,
            "appops set ${BuildConfig.APPLICATION_ID} MANAGE_EXTERNAL_STORAGE allow 2>&1 || true",
        )
        if (rc != 0) {
            Log.w(TAG, "appops MANAGE_EXTERNAL_STORAGE warning rc=$rc: $out")
        }
    }

    private fun runBootstrap(
        context: Context,
        suBin: String,
        rootfs: File,
        persistDir: File,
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
            append("sh '${bootstrapFile.absolutePath}' '$rootfsPath' '$nativeDir' '${persistDir.absolutePath}' && ")
            append("printf '%s\\n' '$versionTag' > '$rootfsPath/.marks-provisioned'")
        }
        val (rc, output) = runSuCommand(
            suBin,
            cmd,
            allowedOwnRoots = ownAllowedRoots(filesDir),
            auditFile = auditLogFile(filesDir),
        )
        if (rc != 0) {
            Log.e(TAG, "bootstrap-marks.sh failed rc=$rc: $output")
            throw IOException("bootstrap-marks.sh failed (rc=$rc): $output")
        }
    }

    private fun ownAllowedRoots(filesDir: File): List<String> = listOf(
        filesDir.absolutePath,
        runCatching { filesDir.canonicalPath }.getOrDefault(filesDir.absolutePath),
    ).distinct()

    private fun auditLogFile(filesDir: File): File = File(filesDir, "logs/security-audit.log")

    fun runSuCommand(
        suBin: String,
        command: String,
        allowedOwnRoots: List<String> = emptyList(),
        auditFile: File? = null,
    ): Pair<Int, String> {
        RootSecurityManager.guardHostSuCommand(command, allowedOwnRoots, auditFile)
        val proc = ProcessBuilder(suBin, "-c", command)
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader().readText()
        val rc = proc.waitFor()
        return rc to output
    }
}
