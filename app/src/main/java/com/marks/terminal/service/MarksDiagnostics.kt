package com.marks.terminal.service

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.StrictMode
import android.system.Os
import android.util.Log
import com.marks.terminal.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Snapshot of per-session PTY I/O counters sampled from `libmarks_vt.so`.
 */
data class PtyIoSnapshot(
    val sessionId: Int,
    val rxBytes: Long,
    val txBytes: Long,
    val rxChunks: Long,
    val txChunks: Long,
    val readErrors: Long,
    val writeErrors: Long,
    val slowWrites: Long,
    val maxWriteUs: Long,
    val lastErrno: Int,
)

/**
 * Aggregated diagnostics summary surfaced by `marks-logs status` and `marks-doctor`.
 */
data class LogsSummary(
    val crashCount: Int,
    val stallCount: Int,
    val appLogBytes: Long,
    val ioLogBytes: Long,
    val auditLogBytes: Long,
    val ptyLogBytes: Long,
    val rawPtyRecording: Boolean,
    val ptyRxBytes: Long,
    val ptyTxBytes: Long,
    val ptyErrors: Long,
    val ptySlowWrites: Long,
    val droppedLogLines: Long,
) {
    fun toDoctorLine(): String =
        "crash=$crashCount stall=$stallCount app=${appLogBytes}B io=${ioLogBytes}B audit=${auditLogBytes}B " +
            "pty_raw=${if (rawPtyRecording) "on" else "off"}(${ptyLogBytes}B) " +
            "pty_rx=${ptyRxBytes}B pty_tx=${ptyTxBytes}B pty_err=$ptyErrors pty_slow=$ptySlowWrites dropped=$droppedLogLines"
}

enum class StrictModeOrigin { APP, FRAMEWORK }

internal fun applyPrivateFilePermissions(file: File) {
    val chmodOk = runCatching {
        Os.chmod(file.absolutePath, 384) // 0600
        true
    }.getOrDefault(false)
    if (!chmodOk) {
        runCatching {
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
        }
    }
}

internal fun pruneMatchingFiles(dir: File, prefix: String, suffix: String, maxFiles: Int) {
    if (maxFiles <= 0 || !dir.isDirectory) return
    val files = dir.listFiles { _, name ->
        name.startsWith(prefix) && name.endsWith(suffix)
    } ?: return
    if (files.size <= maxFiles) return
    files.sortWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
    val removeCount = files.size - maxFiles
    for (i in 0 until removeCount) {
        runCatching { files[i].delete() }
    }
}

internal fun createUniqueStampedFile(dir: File, prefix: String, suffix: String, timestampMs: Long): File {
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(timestampMs))
    val primary = File(dir, "$prefix$stamp$suffix")
    if (!primary.exists()) return primary
    var idx = 1
    while (idx < 1000) {
        val candidate = File(dir, "$prefix$stamp-$idx$suffix")
        if (!candidate.exists()) return candidate
        idx++
    }
    return File(dir, "$prefix$stamp-$timestampMs$suffix")
}

internal fun formatThrowableStack(throwable: Throwable): String {
    val sw = StringWriter()
    PrintWriter(sw).use { pw -> throwable.printStackTrace(pw) }
    return sw.toString().trimEnd()
}

internal fun formatTimestamp(ms: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(ms))

/**
 * Bounded rolling file sink (`0600` private permissions, optional secret redaction).
 */
class RollingFileSink(
    val file: File,
    val maxBytes: Long = 512L * 1024L,
    val redact: Boolean = true,
    val enforcePrivatePerm: Boolean = true,
) {
    @Synchronized
    fun appendLineSync(line: String) {
        runCatching {
            file.parentFile?.mkdirs()
            val cleaned = (if (redact) RootSecurityManager.redactSensitive(line) else line)
                .replace(Regex("[\\r\\n]+"), " ")
                .trimEnd()
            val payload = "$cleaned\n".toByteArray(Charsets.UTF_8)
            if (file.isFile && file.length() > 0L && file.length() + payload.size > maxBytes) {
                val rotated = File(file.parentFile, "${file.name}.1")
                rotated.delete()
                file.renameTo(rotated)
                if (enforcePrivatePerm && rotated.isFile) applyPrivateFilePermissions(rotated)
            }
            val newlyCreated = !file.exists()
            FileOutputStream(file, true).use { fos -> fos.write(payload) }
            if (enforcePrivatePerm && newlyCreated) applyPrivateFilePermissions(file)
        }
    }

    @Synchronized
    fun readTail(maxLines: Int): List<String> {
        if (maxLines <= 0) return emptyList()
        val deque = ArrayDeque<String>(maxLines)
        fun pushLines(source: File) {
            if (!source.isFile) return
            runCatching {
                source.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        val outLine = if (redact) RootSecurityManager.redactSensitive(line) else line
                        if (deque.size >= maxLines) deque.removeFirst()
                        deque.addLast(outLine)
                    }
                }
            }
        }
        val activeLines = ArrayDeque<String>(maxLines)
        if (file.isFile) {
            runCatching {
                file.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        val outLine = if (redact) RootSecurityManager.redactSensitive(line) else line
                        if (activeLines.size >= maxLines) activeLines.removeFirst()
                        activeLines.addLast(outLine)
                    }
                }
            }
        }
        if (activeLines.size < maxLines) {
            val rotated = File(file.parentFile, "${file.name}.1")
            if (rotated.isFile) {
                pushLines(rotated)
            }
        }
        for (line in activeLines) {
            if (deque.size >= maxLines) deque.removeFirst()
            deque.addLast(line)
        }
        return deque.toList()
    }
}

/**
 * Synchronous uncaught exception handler writing redacted `crash-YYYYMMDD-HHMMSS.log` files.
 */
class AppCrashHandler(
    private val logsDir: File,
    private val maxFiles: Int = 10,
    private val previous: Thread.UncaughtExceptionHandler? = null,
    private val metadataProvider: () -> String = { "" },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : Thread.UncaughtExceptionHandler {

    @Synchronized
    fun writeCrashReport(thread: Thread, throwable: Throwable): File? = runCatching {
        logsDir.mkdirs()
        val now = clockMs()
        val target = createUniqueStampedFile(logsDir, "crash-", ".log", now)
        val meta = runCatching { metadataProvider() }.getOrDefault("")
        val body = buildString {
            appendLine("=== MarkS Crash Report ===")
            appendLine("time=${formatTimestamp(now)}")
            @Suppress("DEPRECATION")
            appendLine("thread=${thread.name} id=${thread.id}")
            if (meta.isNotBlank()) appendLine("meta=$meta")
            appendLine("--- Exception ---")
            appendLine(formatThrowableStack(throwable))
            appendLine("--- Active Threads ---")
            val allStacks = runCatching { Thread.getAllStackTraces() }.getOrDefault(emptyMap())
            allStacks.entries.take(24).forEach { (th, frames) ->
                appendLine("${th.name} [${th.state}]")
                frames.take(12).forEach { fr -> appendLine("  at $fr") }
            }
        }
        val redacted = RootSecurityManager.redactSensitive(body)
        target.writeText(redacted, Charsets.UTF_8)
        applyPrivateFilePermissions(target)
        pruneMatchingFiles(logsDir, "crash-", ".log", maxFiles)
        target
    }.getOrNull()

    override fun uncaughtException(t: Thread, e: Throwable) {
        try {
            runCatching { writeCrashReport(t, e) }
        } finally {
            previous?.uncaughtException(t, e)
        }
    }
}

/**
 * Watchdog polling main-thread Looper responsiveness while app is in foreground.
 */
class MainThreadStallWatchdog(
    private val logsDir: File,
    private val probeIntervalMs: Long = 250L,
    private val stallThresholdMs: Long = 1000L,
    private val cooldownMs: Long = 5000L,
    private val maxFiles: Int = 10,
    private val postProbe: (Runnable) -> Boolean,
    private val stackProvider: () -> String,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val running = AtomicBoolean(false)
    private val probePending = AtomicBoolean(false)
    private val probePostedAtMs = AtomicLong(0L)
    private val lastReportAtMs = AtomicLong(0L)
    @Volatile
    private var foreground = false
    @Volatile
    private var workerThread: Thread? = null

    private val probeRunnable = Runnable {
        probePending.set(false)
    }

    fun setForeground(inForeground: Boolean) {
        foreground = inForeground
        if (!inForeground) {
            probePending.set(false)
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val th = Thread({ loop() }, "MarksStallWatchdog").apply {
            isDaemon = true
            start()
        }
        workerThread = th
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        val th = workerThread
        workerThread = null
        th?.interrupt()
        runCatching { th?.join(500L) }
        probePending.set(false)
    }

    @Synchronized
    fun writeStallReport(blockedMs: Long, stackDump: String): File? = runCatching {
        logsDir.mkdirs()
        val now = clockMs()
        val target = createUniqueStampedFile(logsDir, "stall-", ".log", now)
        val content = buildString {
            appendLine("=== MarkS Main-Thread Stall ===")
            appendLine("time=${formatTimestamp(now)} blocked_ms=$blockedMs threshold_ms=$stallThresholdMs")
            appendLine("--- Main Thread Stack ---")
            appendLine(stackDump)
        }
        target.writeText(RootSecurityManager.redactSensitive(content), Charsets.UTF_8)
        applyPrivateFilePermissions(target)
        pruneMatchingFiles(logsDir, "stall-", ".log", maxFiles)
        target
    }.getOrNull()

    private fun loop() {
        while (running.get()) {
            try {
                Thread.sleep(probeIntervalMs.coerceAtLeast(5L))
            } catch (_: InterruptedException) {
                if (!running.get()) break
            }
            if (!running.get()) break
            if (!foreground) {
                probePending.set(false)
                continue
            }
            val now = clockMs()
            if (probePending.get()) {
                val blockedMs = (now - probePostedAtMs.get()).coerceAtLeast(0L)
                val lastAt = lastReportAtMs.get()
                if (blockedMs >= stallThresholdMs && (lastAt == 0L || now - lastAt >= cooldownMs)) {
                    lastReportAtMs.set(now)
                    val dump = runCatching { stackProvider() }.getOrDefault("<unavailable>")
                    writeStallReport(blockedMs, dump)
                    MarksLog.w("StallWatchdog", "Main thread blocked for ${blockedMs}ms")
                }
            } else {
                probePostedAtMs.set(now)
                probePending.set(true)
                val posted = runCatching { postProbe(probeRunnable) }.getOrDefault(false)
                if (!posted) {
                    probePending.set(false)
                }
            }
        }
    }
}

/**
 * Debug-only StrictMode policy installer attributing violations to APP vs FRAMEWORK.
 */
object StrictModeGuard {
    private const val APP_PREFIX = "com.marks.terminal."
    private val OEM_FRAMEWORK_PREFIXES = listOf("miui.", "com.miui.", "com.xiaomi.", "com.mediatek.")

    fun classifyStackTrace(frames: Array<StackTraceElement>): StrictModeOrigin {
        val firstAppIdx = frames.indexOfFirst { it.className.startsWith(APP_PREFIX) }
        if (firstAppIdx < 0) return StrictModeOrigin.FRAMEWORK
        val hasCloserOemFrame = frames.take(firstAppIdx).any { frame ->
            OEM_FRAMEWORK_PREFIXES.any { prefix -> frame.className.startsWith(prefix) }
        }
        return if (hasCloserOemFrame) StrictModeOrigin.FRAMEWORK else StrictModeOrigin.APP
    }

    fun formatViolation(
        kind: String,
        origin: StrictModeOrigin,
        message: String,
        frames: Array<StackTraceElement>,
    ): String {
        val stackSnippet = frames.take(12).joinToString(" <- ") { "${it.className}.${it.methodName}:${it.lineNumber}" }
        val cleanMsg = RootSecurityManager.redactSensitive(message).replace(Regex("[\\r\\n]+"), " ")
        return "kind=$kind origin=${origin.name} msg=$cleanMsg stack=$stackSnippet"
    }

    fun installIfDebug(
        isDebug: Boolean,
        ioExecutor: Executor,
        onViolation: (origin: StrictModeOrigin, summary: String) -> Unit,
    ) {
        if (!isDebug) return
        val threadPolicy = StrictMode.ThreadPolicy.Builder()
            .detectDiskReads()
            .detectDiskWrites()
            .detectNetwork()
            .detectCustomSlowCalls()
            .penaltyListener(ioExecutor) { violation ->
                val frames = violation.stackTrace ?: emptyArray()
                val origin = classifyStackTrace(frames)
                val summary = formatViolation("THREAD", origin, violation.message ?: violation.javaClass.simpleName, frames)
                if (origin == StrictModeOrigin.APP) {
                    runCatching { Log.w("StrictMode", summary) }
                }
                onViolation(origin, summary)
            }
            .build()
        StrictMode.setThreadPolicy(threadPolicy)

        val vmPolicy = StrictMode.VmPolicy.Builder()
            .detectLeakedClosableObjects()
            .detectLeakedRegistrationObjects()
            .detectActivityLeaks()
            .detectFileUriExposure()
            .penaltyListener(ioExecutor) { violation ->
                val frames = violation.stackTrace ?: emptyArray()
                val origin = classifyStackTrace(frames)
                val summary = formatViolation("VM", origin, violation.message ?: violation.javaClass.simpleName, frames)
                if (origin == StrictModeOrigin.APP) {
                    runCatching { Log.w("StrictMode", summary) }
                }
                onViolation(origin, summary)
            }
            .build()
        StrictMode.setVmPolicy(vmPolicy)
    }
}

/**
 * Unified application logger writing both to Android logcat and `logs/app.log`.
 */
object MarksLog {
    fun i(tag: String, msg: String) {
        val safe = RootSecurityManager.redactSensitive(msg)
        runCatching { Log.i(tag, safe) }
        MarksDiagnostics.recordAppLog("I", tag, safe, null)
    }

    fun w(tag: String, msg: String, tr: Throwable? = null) {
        val safe = RootSecurityManager.redactSensitive(msg)
        runCatching { if (tr != null) Log.w(tag, safe, tr) else Log.w(tag, safe) }
        MarksDiagnostics.recordAppLog("W", tag, safe, tr)
    }

    fun e(tag: String, msg: String, tr: Throwable? = null) {
        val safe = RootSecurityManager.redactSensitive(msg)
        runCatching { if (tr != null) Log.e(tag, safe, tr) else Log.e(tag, safe) }
        MarksDiagnostics.recordAppLog("E", tag, safe, tr)
    }
}

/**
 * Process-wide diagnostics coordinator owning crash/stall handlers, rolling `app.log`/`io.log`,
 * Debug StrictMode monitoring, and toggleable native PTY raw I/O recording.
 */
object MarksDiagnostics {
    const val PREF_IO_RAW_RECORDING = "io_raw_recording_enabled"
    const val PTY_IO_LOG_MAX_BYTES = 2L * 1024L * 1024L
    const val SLOW_RPC_THRESHOLD_MS = 200L

    @Volatile
    var cachedFilesDir: File? = null

    @Volatile
    private var configuredLogsDir: File? = null

    @Volatile
    private var appSink: RollingFileSink? = null

    @Volatile
    private var ioSink: RollingFileSink? = null

    @Volatile
    private var stallWatchdog: MainThreadStallWatchdog? = null

    @Volatile
    private var rawPtyRecording: Boolean = false

    @Volatile
    private var rawRecordingUserOverridden: Boolean = false

    @Volatile
    private var ptyStatsProvider: () -> List<PtyIoSnapshot> = { emptyList() }

    private val initialized = AtomicBoolean(false)
    private val droppedLogLines = AtomicLong(0L)
    private val rawRecordingListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    @Volatile
    private var logExecutor: ThreadPoolExecutor = buildAsyncExecutor()

    private fun buildAsyncExecutor(): ThreadPoolExecutor {
        val tf = ThreadFactory { r ->
            Thread(r, "MarksDiagLog").apply { isDaemon = true }
        }
        val rejected = RejectedExecutionHandler { _, _ ->
            droppedLogLines.incrementAndGet()
        }
        return ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(512),
            tf,
            rejected,
        )
    }

    @Synchronized
    fun init(application: Application) {
        if (!initialized.compareAndSet(false, true)) return
        val filesDir = application.filesDir
        cachedFilesDir = filesDir
        val logs = File(filesDir, "logs").apply { mkdirs() }
        configuredLogsDir = logs
        appSink = RollingFileSink(File(logs, "app.log"))
        ioSink = RollingFileSink(File(logs, "io.log"))

        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        val crashHandler = AppCrashHandler(
            logsDir = logs,
            previous = prevHandler,
            metadataProvider = {
                "version=${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE}) model=${Build.MODEL} sdk=${Build.VERSION.SDK_INT} abi=${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}"
            },
        )
        Thread.setDefaultUncaughtExceptionHandler(crashHandler)

        val mainHandler = Handler(Looper.getMainLooper())
        val mainThread = Looper.getMainLooper().thread
        stallWatchdog = MainThreadStallWatchdog(
            logsDir = logs,
            postProbe = { r -> mainHandler.post(r) },
            stackProvider = {
                mainThread.stackTrace.joinToString("\n") { "  at $it" }
            },
        ).apply { start() }

        StrictModeGuard.installIfDebug(BuildConfig.DEBUG, logExecutor) { origin, summary ->
            recordIoEvent("STRICT_${origin.name}", summary)
        }

        // Pre-warm SharedPreferences and load persisted PTY recording toggle off the main thread.
        submitAsync {
            runCatching {
                val prefs = application.getSharedPreferences("marks_prefs", Context.MODE_PRIVATE)
                application.getSharedPreferences("marks_proxy_prefs", Context.MODE_PRIVATE)
                val saved = prefs.getBoolean(PREF_IO_RAW_RECORDING, false)
                if (!rawRecordingUserOverridden && saved != rawPtyRecording) {
                    rawPtyRecording = saved
                    rawRecordingListeners.forEach { listener -> runCatching { listener(saved) } }
                }
            }
        }
        MarksLog.i("MarksDiag", "Diagnostics initialized debug=${BuildConfig.DEBUG}")
    }

    @Synchronized
    fun initForTest(logsDir: File) {
        stallWatchdog?.stop()
        stallWatchdog = null
        logsDir.mkdirs()
        configuredLogsDir = logsDir
        cachedFilesDir = logsDir.parentFile
        appSink = RollingFileSink(File(logsDir, "app.log"), enforcePrivatePerm = false)
        ioSink = RollingFileSink(File(logsDir, "io.log"), enforcePrivatePerm = false)
        rawPtyRecording = false
        rawRecordingUserOverridden = false
        droppedLogLines.set(0L)
        if (logExecutor.isShutdown) {
            logExecutor = buildAsyncExecutor()
        }
        initialized.set(true)
    }

    @Synchronized
    fun resetForTest() {
        stallWatchdog?.stop()
        stallWatchdog = null
        rawRecordingListeners.clear()
        ptyStatsProvider = { emptyList() }
        rawPtyRecording = false
        rawRecordingUserOverridden = false
        configuredLogsDir = null
        cachedFilesDir = null
        appSink = null
        ioSink = null
        droppedLogLines.set(0L)
        initialized.set(false)
    }

    fun setForeground(inForeground: Boolean) {
        stallWatchdog?.setForeground(inForeground)
    }

    fun logsDir(): File? = configuredLogsDir ?: cachedFilesDir?.let { File(it, "logs") }

    fun ptyIoLogFile(sessionId: Int): File? {
        val dir = logsDir() ?: return null
        return File(dir, "pty-io-s$sessionId.log")
    }

    fun recordAppLog(level: String, tag: String, msg: String, tr: Throwable? = null) {
        val sink = appSink ?: return
        val ts = formatTimestamp(System.currentTimeMillis())
        val errText = if (tr != null) " | ${tr.javaClass.simpleName}: ${tr.message.orEmpty()}" else ""
        val line = "$ts [$level] [$tag] $msg$errText"
        submitAsync { sink.appendLineSync(line) }
    }

    fun recordIoEvent(category: String, detail: String) {
        val sink = ioSink ?: return
        val ts = formatTimestamp(System.currentTimeMillis())
        val line = "$ts [$category] $detail"
        submitAsync { sink.appendLineSync(line) }
    }

    fun flushSync(timeoutMs: Long = 1_000L) {
        val latch = CountDownLatch(1)
        val queued = runCatching {
            logExecutor.execute { latch.countDown() }
            true
        }.getOrDefault(false)
        if (queued) {
            runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
        }
    }

    fun isRawPtyRecordingEnabled(): Boolean = rawPtyRecording

    fun setRawPtyRecordingEnabled(context: Context?, enabled: Boolean) {
        rawRecordingUserOverridden = true
        rawPtyRecording = enabled
        rawRecordingListeners.forEach { listener -> runCatching { listener(enabled) } }
        recordIoEvent("PTY_RAW", "recording=${if (enabled) "on" else "off"}")
        if (context != null) {
            submitAsync {
                runCatching {
                    context.getSharedPreferences("marks_prefs", Context.MODE_PRIVATE)
                        .edit()
                        .putBoolean(PREF_IO_RAW_RECORDING, enabled)
                        .apply()
                }
            }
        }
    }

    fun registerRawRecordingListener(listener: (Boolean) -> Unit): () -> Unit {
        rawRecordingListeners.add(listener)
        return { rawRecordingListeners.remove(listener) }
    }

    fun registerPtyStatsProvider(provider: () -> List<PtyIoSnapshot>) {
        ptyStatsProvider = provider
    }

    fun collectPtyStats(): List<PtyIoSnapshot> = runCatching { ptyStatsProvider() }.getOrElse { emptyList() }

    fun buildLogsSummary(logsDir: File? = this.logsDir()): LogsSummary {
        val dir = logsDir
        val files = dir?.listFiles()?.toList().orEmpty()
        val crashCount = files.count { it.isFile && it.name.startsWith("crash-") && it.name.endsWith(".log") }
        val stallCount = files.count { it.isFile && it.name.startsWith("stall-") && it.name.endsWith(".log") }
        val appBytes = files.filter { it.isFile && (it.name == "app.log" || it.name == "app.log.1") }.sumOf { it.length() }
        val ioBytes = files.filter { it.isFile && (it.name == "io.log" || it.name == "io.log.1") }.sumOf { it.length() }
        val auditBytes = files.filter { it.isFile && (it.name == "security-audit.log" || it.name == "security-audit.log.1") }.sumOf { it.length() }
        val ptyBytes = files.filter { it.isFile && it.name.startsWith("pty-io-") }.sumOf { it.length() }
        val stats = collectPtyStats()
        return LogsSummary(
            crashCount = crashCount,
            stallCount = stallCount,
            appLogBytes = appBytes,
            ioLogBytes = ioBytes,
            auditLogBytes = auditBytes,
            ptyLogBytes = ptyBytes,
            rawPtyRecording = rawPtyRecording,
            ptyRxBytes = stats.sumOf { it.rxBytes },
            ptyTxBytes = stats.sumOf { it.txBytes },
            ptyErrors = stats.sumOf { it.readErrors + it.writeErrors },
            ptySlowWrites = stats.sumOf { it.slowWrites },
            droppedLogLines = droppedLogLines.get(),
        )
    }

    private fun submitAsync(task: () -> Unit) {
        runCatching { logExecutor.execute(task) }
    }
}
