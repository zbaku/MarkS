package com.marks.terminal.service

import android.content.Context
import android.os.StatFs
import com.marks.terminal.ui.ContainerBackupItemUi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

enum class BackupScope { FULL_PERSIST, CONFIG_ONLY }

@Serializable
data class BackupManifest(
    val id: String,
    val createdAtMs: Long,
    val scope: BackupScope,
    val archiveName: String,
    val archiveBytes: Long,
    val sha256: String,
    val fileCount: Int,
)

data class VerifyResult(val ok: Boolean, val reason: String, val manifest: BackupManifest? = null)
data class RestoreResult(val ok: Boolean, val rolledBack: Boolean, val message: String)

interface BackupArchiveEngine {
    fun estimateBytes(persistDir: File, subPaths: List<String>): Long
    fun packTarGz(persistDir: File, subPaths: List<String>, outTarGz: File): Int
    fun unpackTarGz(inTarGz: File, destDir: File): Int
    fun copyOverlay(srcDir: File, dstDir: File): Boolean
    fun moveDir(srcDir: File, dstDir: File): Boolean
    fun deleteDir(dir: File): Boolean
    fun beforeLiveSwap() {}
    fun afterLiveSwap(restoredOk: Boolean): String? = null
}

/**
 * Real Android `su` engine operating safely on `0700 root:root` persistent trees.
 */
class AndroidRootBackupEngine(private val context: Context) : BackupArchiveEngine {
    private fun su(cmd: String): Pair<Int, String> {
        val ownRoots = listOf(
            context.filesDir.absolutePath,
            runCatching { context.filesDir.canonicalPath }.getOrDefault(context.filesDir.absolutePath),
        ).distinct()
        RootSecurityManager.guardHostSuCommand(cmd, ownRoots, File(context.filesDir, "logs/security-audit.log"))
        val proc = ProcessBuilder(RootfsInstaller.findSuBinary(), "-c", cmd).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        return proc.waitFor() to out.trim()
    }

    override fun estimateBytes(persistDir: File, subPaths: List<String>): Long {
        if (!persistDir.exists()) return 0L
        val rels = existingArgs(persistDir, subPaths)
        if (rels.isBlank()) return 0L
        val (rc, out) = su("cd '${persistDir.absolutePath}' && du -sb $rels | awk '{s+=\$1} END {print s+0}'")
        return if (rc == 0) out.lines().lastOrNull()?.toLongOrNull() ?: 0L else 0L
    }

    override fun packTarGz(persistDir: File, subPaths: List<String>, outTarGz: File): Int {
        outTarGz.parentFile?.mkdirs()
        val rels = existingArgs(persistDir, subPaths)
        check(rels.isNotBlank()) { "没有可备份的持久化配置或目录" }
        val tmp = File(outTarGz.parentFile, "${outTarGz.name}.tmp")
        val cmd = "cd '${persistDir.absolutePath}' && tar -czf '${tmp.absolutePath}' $rels && tar -tzf '${tmp.absolutePath}' | wc -l && chmod 0644 '${tmp.absolutePath}'"
        val (rc, out) = su(cmd)
        if (rc != 0) {
            tmp.delete()
            error("tar pack failed (rc=$rc): $out")
        }
        check(tmp.renameTo(outTarGz)) { "atomic rename of ${outTarGz.name} failed" }
        return out.lines().lastOrNull()?.trim()?.toIntOrNull() ?: 1
    }

    override fun unpackTarGz(inTarGz: File, destDir: File): Int {
        val cmd = "rm -rf '${destDir.absolutePath}' && mkdir -p '${destDir.absolutePath}' && tar -xzf '${inTarGz.absolutePath}' -C '${destDir.absolutePath}' && find '${destDir.absolutePath}' | wc -l"
        val (rc, out) = su(cmd)
        check(rc == 0) { "tar extract failed (rc=$rc): $out" }
        return out.lines().lastOrNull()?.trim()?.toIntOrNull() ?: 0
    }

    override fun copyOverlay(srcDir: File, dstDir: File): Boolean =
        su("mkdir -p '${dstDir.absolutePath}' && cp -a '${srcDir.absolutePath}/.' '${dstDir.absolutePath}/'").first == 0

    override fun moveDir(srcDir: File, dstDir: File): Boolean =
        su("rm -rf '${dstDir.absolutePath}' && mv '${srcDir.absolutePath}' '${dstDir.absolutePath}'").first == 0

    override fun deleteDir(dir: File): Boolean = su("rm -rf '${dir.absolutePath}'").first == 0

    override fun beforeLiveSwap() = RootfsInstaller.gracefulStopDaemon(context, killSessions = true)

    override fun afterLiveSwap(restoredOk: Boolean): String? {
        val errors = mutableListOf<String>()
        val daemonRes = runCatching { RootDaemonManager.ensureDaemonRunning(context) }
        if (daemonRes.isFailure) {
            errors += "守护进程重启失败: ${daemonRes.exceptionOrNull()?.message ?: "unknown"}"
        } else if (daemonRes.getOrNull() != true) {
            errors += "守护进程重启失败: 启动后未响应"
        }
        val bridgeRes = runCatching { TerminalForegroundService.rebindBridgeAndDns(context) }
        if (bridgeRes.isFailure) {
            errors += "桥接重绑失败: ${bridgeRes.exceptionOrNull()?.message ?: "unknown"}"
        }
        return errors.takeIf { it.isNotEmpty() }?.joinToString("；")
    }

    private fun existingArgs(persistDir: File, subPaths: List<String>): String {
        val (rc, out) = su("cd '${persistDir.absolutePath}' && for p in ${subPaths.joinToString(" ") { "'$it'" }}; do [ -e \"\$p\" ] && printf '%s ' \"\$p\"; done")
        return if (rc == 0) out.trim() else ""
    }
}

/**
 * Container backup manager with pre-flight disk budget check, independent SHA-256 verification,
 * staged extraction, and atomic directory swap with automatic rollback on failure.
 */
class ContainerBackupManager(
    private val filesDir: File,
    private val engine: BackupArchiveEngine,
    private val minFreeMarginBytes: Long = DEFAULT_FREE_MARGIN_BYTES,
    private val freeSpaceProvider: (File) -> Long = { dir -> runCatching { StatFs(dir.absolutePath).availableBytes }.getOrDefault(0L) },
) {
    constructor(context: Context) : this(context.filesDir, AndroidRootBackupEngine(context))

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
    private val backupsRoot = File(filesDir, "backups")
    private val persistDir = File(filesDir, "persist")

    fun createBackup(scope: BackupScope, exportDir: File? = null): BackupManifest = backupLock.withLock {
        val subPaths = scopeSubPaths(scope)
        val estimated = engine.estimateBytes(persistDir, subPaths).coerceAtLeast(1024L)
        val required = estimated * 2 + minFreeMarginBytes
        val avail = freeSpaceProvider(filesDir)
        require(avail >= required) { "磁盘可用空间不足：需要 ${formatMb(required)}，当前剩余 ${formatMb(avail)}" }

        val id = buildBackupId(scope)
        val bundleDir = File(backupsRoot, id).apply { mkdirs() }
        val archiveName = "archive.tar.gz"
        val archiveFile = File(bundleDir, archiveName)
        val fileCount = engine.packTarGz(persistDir, subPaths, archiveFile)
        val sha = sha256Hex(archiveFile)
        val manifest = BackupManifest(
            id = id,
            createdAtMs = System.currentTimeMillis(),
            scope = scope,
            archiveName = archiveName,
            archiveBytes = archiveFile.length(),
            sha256 = sha,
            fileCount = fileCount,
        )
        File(bundleDir, "$archiveName.sha256").writeText("$sha  $archiveName\n")
        writeAtomicText(File(bundleDir, "manifest.json"), json.encodeToString(manifest))

        if (exportDir != null) {
            val outDir = File(exportDir, id).apply { mkdirs() }
            archiveFile.copyTo(File(outDir, archiveName), overwrite = true)
            File(bundleDir, "$archiveName.sha256").copyTo(File(outDir, "$archiveName.sha256"), overwrite = true)
            File(bundleDir, "manifest.json").copyTo(File(outDir, "manifest.json"), overwrite = true)
        }
        manifest
    }

    fun listBackups(): List<BackupManifest> {
        if (!backupsRoot.isDirectory) return emptyList()
        return backupsRoot.listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { dir -> runCatching { json.decodeFromString<BackupManifest>(File(dir, "manifest.json").readText()) }.getOrNull() }
            ?.sortedByDescending { it.createdAtMs }
            .orEmpty()
    }

    fun verifyBackup(id: String): VerifyResult {
        val bundleDir = File(backupsRoot, sanitizeId(id))
        val mFile = File(bundleDir, "manifest.json")
        if (!mFile.isFile) return VerifyResult(false, "找不到备份清单: $id")
        val manifest = runCatching { json.decodeFromString<BackupManifest>(mFile.readText()) }.getOrNull()
            ?: return VerifyResult(false, "备份清单损坏: $id")
        val archiveFile = File(bundleDir, manifest.archiveName)
        val shaFile = File(bundleDir, "${manifest.archiveName}.sha256")
        if (!archiveFile.isFile || !shaFile.isFile) return VerifyResult(false, "备份归档或校验文件缺失")
        val recordedSha = shaFile.readText().trim().split(Regex("\\s+")).firstOrNull().orEmpty()
        if (recordedSha != manifest.sha256) return VerifyResult(false, "SHA-256 校验文件与清单不一致")
        val actualSha = sha256Hex(archiveFile)
        if (actualSha != manifest.sha256) return VerifyResult(false, "SHA-256 校验失败：归档已被篡改或损坏")
        return VerifyResult(true, "SHA-256 校验通过 (${manifest.fileCount} 项)", manifest)
    }

    fun restoreBackup(id: String, failHookForTest: (() -> Unit)? = null): RestoreResult = backupLock.withLock {
        val v = verifyBackup(id)
        val manifest = v.manifest
        if (!v.ok || manifest == null) return@withLock RestoreResult(ok = false, rolledBack = false, message = v.reason)

        val required = manifest.archiveBytes * 2 + minFreeMarginBytes
        val avail = freeSpaceProvider(filesDir)
        if (avail < required) return@withLock RestoreResult(ok = false, rolledBack = false, message = "磁盘空间不足以安全恢复：需要 ${formatMb(required)}")

        val bundleDir = File(backupsRoot, sanitizeId(id))
        val archiveFile = File(bundleDir, manifest.archiveName)
        val stagingDir = File(filesDir, "persist.staging")
        val prevDir = File(filesDir, "persist.prev")
        engine.deleteDir(stagingDir)

        val extracted = runCatching { engine.unpackTarGz(archiveFile, stagingDir) }.getOrElse { t ->
            engine.deleteDir(stagingDir)
            return@withLock RestoreResult(ok = false, rolledBack = false, message = "解包暂存区失败: ${t.message}")
        }
        if (extracted <= 0) {
            engine.deleteDir(stagingDir)
            return@withLock RestoreResult(ok = false, rolledBack = false, message = "备份解包内容为空")
        }

        engine.beforeLiveSwap()
        var restoredOk = false
        var postErr: String? = null
        val journalFile = File(filesDir, RESTORE_JOURNAL_NAME)
        val swapResult = try {
            recoverInterruptedRestoreLocked()
            engine.deleteDir(prevDir)
            val hadPersist = persistDir.exists()
            var rollbackOk = true
            try {
                journalFile.writeText(manifest.id)
                if (hadPersist) check(engine.moveDir(persistDir, prevDir)) { "备份旧 persist 到 persist.prev 失败" }
                failHookForTest?.invoke()
                if (manifest.scope == BackupScope.CONFIG_ONLY && prevDir.exists()) {
                    check(engine.copyOverlay(prevDir, persistDir)) { "还原基础 persist 失败" }
                    check(engine.copyOverlay(stagingDir, persistDir)) { "覆盖配置备份失败" }
                    engine.deleteDir(stagingDir)
                } else {
                    check(engine.moveDir(stagingDir, persistDir)) { "切换 staging 为 persist 失败" }
                }
                journalFile.delete()
                engine.deleteDir(prevDir)
                restoredOk = true
                RestoreResult(ok = true, rolledBack = false, message = "恢复成功 (${manifest.id})")
            } catch (t: Throwable) {
                if (hadPersist && prevDir.exists()) {
                    engine.deleteDir(persistDir)
                    rollbackOk = engine.moveDir(prevDir, persistDir)
                }
                if (rollbackOk || !prevDir.exists()) {
                    journalFile.delete()
                }
                engine.deleteDir(stagingDir)
                RestoreResult(
                    ok = false,
                    rolledBack = rollbackOk,
                    message = if (rollbackOk) "恢复失败并已完整回滚: ${t.message}" else "恢复失败且回滚未完成: ${t.message}",
                )
            }
        } finally {
            engine.deleteDir(stagingDir)
            postErr = runCatching { engine.afterLiveSwap(restoredOk) }
                .getOrElse { it.message ?: it.javaClass.simpleName }
                ?.takeIf { it.isNotBlank() }
        }
        return when {
            postErr == null -> swapResult
            swapResult.ok -> RestoreResult(
                ok = false,
                rolledBack = false,
                message = "数据已恢复 (${manifest.id})，但守护重启异常：$postErr",
            )
            else -> swapResult.copy(message = "${swapResult.message}；且$postErr")
        }
    }

    fun recoverInterruptedRestore(): Boolean = backupLock.withLock {
        recoverInterruptedRestoreLocked()
    }

    private fun recoverInterruptedRestoreLocked(): Boolean {
        val prevDir = File(filesDir, "persist.prev")
        val stagingDir = File(filesDir, "persist.staging")
        val journalFile = File(filesDir, RESTORE_JOURNAL_NAME)
        if (prevDir.exists() && (!persistDir.exists() || journalFile.exists())) {
            if (persistDir.exists()) {
                engine.deleteDir(persistDir)
            }
            val restored = engine.moveDir(prevDir, persistDir)
            if (restored) {
                journalFile.delete()
                engine.deleteDir(stagingDir)
                return true
            }
            return false
        }
        if (journalFile.exists()) {
            journalFile.delete()
            engine.deleteDir(stagingDir)
        }
        return false
    }

    fun deleteBackup(id: String): Boolean = backupLock.withLock {
        engine.deleteDir(File(backupsRoot, sanitizeId(id)))
    }

    fun handleCli(args: List<String>): String {
        return when (val cmd = args.firstOrNull() ?: "list") {
            "list" -> listBackups().joinToString("\n") { "${it.id} ${it.scope} ${it.archiveBytes}B ${it.sha256.take(12)}" }.ifBlank { "no backups" }
            "create" -> {
                val scope = if (args.contains("--config-only")) BackupScope.CONFIG_ONLY else BackupScope.FULL_PERSIST
                val m = createBackup(scope)
                "created id=${m.id} bytes=${m.archiveBytes} sha256=${m.sha256}"
            }
            "verify" -> {
                val id = args.getOrNull(1) ?: error("usage: marks-backup verify <id>")
                val r = verifyBackup(id)
                check(r.ok) { r.reason }
                r.reason
            }
            "restore" -> {
                val id = args.getOrNull(1) ?: error("usage: marks-backup restore <id>")
                val r = restoreBackup(id)
                check(r.ok) { r.message }
                r.message
            }
            else -> error("usage: marks-backup create [--config-only] | list | verify <id> | restore <id> (got $cmd)")
        }
    }

    private fun scopeSubPaths(scope: BackupScope): List<String> = when (scope) {
        BackupScope.FULL_PERSIST -> listOf("root", "home", "usr_local")
        BackupScope.CONFIG_ONLY -> listOf("root/.bashrc", "root/.profile", "root/.gitconfig", "root/.ssh", "root/.tmux.conf", "usr_local/bin")
    }

    private fun buildBackupId(scope: BackupScope): String {
        val tag = if (scope == BackupScope.CONFIG_ONLY) "cfg" else "full"
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
        return "$ts-$tag"
    }

    private fun writeAtomicText(target: File, text: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) { target.writeText(text); tmp.delete() }
    }

    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { inp ->
            val buf = ByteArray(65536)
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sanitizeId(id: String): String = id.replace(Regex("[^a-zA-Z0-9._-]"), "_")
    private fun formatMb(bytes: Long): String = "${bytes / (1024L * 1024L)} MiB"

    companion object {
        const val DEFAULT_FREE_MARGIN_BYTES = 128L * 1024L * 1024L
        const val RESTORE_JOURNAL_NAME = "persist.restore-in-progress"
        private val backupLock = ReentrantLock()

        fun toUiItems(manifests: List<BackupManifest>): List<ContainerBackupItemUi> = manifests.map { m ->
            ContainerBackupItemUi(
                id = m.id,
                label = m.id,
                scopeLabel = if (m.scope == BackupScope.CONFIG_ONLY) "仅配置" else "完整持久化",
                sizeLabel = if (m.archiveBytes >= 1024 * 1024) "${m.archiveBytes / (1024 * 1024)} MB" else "${(m.archiveBytes / 1024).coerceAtLeast(1)} KB",
            )
        }
    }
}
