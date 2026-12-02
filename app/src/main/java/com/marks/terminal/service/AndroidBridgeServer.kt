package com.marks.terminal.service

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.system.StructTimeval
import android.util.Log
import com.marks.terminal.vt.GhosttyNative
import java.io.File
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

fun interface BridgeOperationHandler {
    fun handle(request: BridgeRequest, binaryPayload: ByteArray): BridgeHandlerOutcome
}

/**
 * Threaded Unix domain server listening on `<filesDir>/run/bridge/app-bridge.sock`
 * with `SO_PEERCRED` UID validation, bounded concurrency, bounded write timeouts,
 * and `(operation, request_id)` request deduplication.
 */
class AndroidBridgeServer(
    private val sockPath: String,
    private val handler: BridgeOperationHandler,
    private val maxConcurrent: Int = DEFAULT_MAX_CONCURRENT,
) {
    private val running = AtomicBoolean(false)
    private val idempotencyCache = BridgeIdempotencyCache()
    private val concurrencyLimit = Semaphore(maxConcurrent)
    private val pool: ExecutorService = Executors.newFixedThreadPool(maxConcurrent)
    private val writeWatchdog: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "MarksBridgeWriteWatchdog").apply { isDaemon = true }
    }

    private var serverPfd: ParcelFileDescriptor? = null
    private var serverSock: LocalServerSocket? = null
    private var acceptThread: Thread? = null

    fun inFlightCount(): Int = (maxConcurrent - concurrencyLimit.availablePermits()).coerceAtLeast(0)

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        return runCatching {
            val sockFile = File(sockPath)
            sockFile.parentFile?.mkdirs()
            sockFile.delete()
            GhosttyNative.ensureLoaded()
            val fd = GhosttyNative.nativeBindUnixServerSocket(sockPath, 0x180)
            check(fd >= 0) { "Failed to bind Unix server socket at $sockPath" }
            val pfd = ParcelFileDescriptor.adoptFd(fd)
            serverPfd = pfd
            serverSock = LocalServerSocket(pfd.fileDescriptor)
            acceptThread = Thread({ acceptLoop() }, "MarksBridgeAccept").apply {
                isDaemon = true
                start()
            }
            true
        }.getOrElse { t ->
            MarksLog.e(TAG, "Bridge server start failed", t)
            MarksDiagnostics.recordIoEvent("BRIDGE", "start_failed err=${t.javaClass.simpleName}:${t.message}")
            stop()
            false
        }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSock?.close() }
        runCatching { serverPfd?.close() }
        serverSock = null
        serverPfd = null
        acceptThread?.interrupt()
        acceptThread = null
        pool.shutdownNow()
        writeWatchdog.shutdownNow()
        File(sockPath).delete()
    }

    private fun acceptLoop() {
        val srv = serverSock ?: return
        val myUid = Process.myUid()
        while (running.get()) {
            val client = try {
                srv.accept()
            } catch (_: Throwable) {
                if (!running.get()) break
                continue
            }
            val peerUid = runCatching { client.peerCredentials.uid }.getOrElse { -1 }
            if (peerUid != 0 && peerUid != myUid) {
                runCatching { client.close() }
                continue
            }
            val acquired = try {
                concurrencyLimit.tryAcquire(250L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                runCatching { client.close() }
                if (!running.get()) break
                continue
            }
            if (!acquired) {
                MarksDiagnostics.recordIoEvent("BRIDGE", "pool_busy max=$maxConcurrent")
                sendQuickError(client, "", "ERR_BUSY", "Bridge worker pool busy", QUICK_ERROR_WRITE_TIMEOUT_MS)
                runCatching { client.close() }
                continue
            }
            try {
                pool.execute {
                    try {
                        handleClient(client)
                    } finally {
                        concurrencyLimit.release()
                        runCatching { client.close() }
                    }
                }
            } catch (_: RejectedExecutionException) {
                concurrencyLimit.release()
                runCatching { client.close() }
                if (!running.get()) break
            } catch (t: Throwable) {
                concurrencyLimit.release()
                runCatching { client.close() }
                if (!running.get()) break
                MarksLog.e(TAG, "Bridge dispatch error", t)
            }
        }
    }

    private fun handleClient(client: LocalSocket) {
        var reqId = ""
        var op = "unknown"
        val startNs = System.nanoTime()
        try {
            client.soTimeout = INITIAL_SO_TIMEOUT_MS
            val frame = AndroidBridgeProtocol.readRequestFrame(client.inputStream)
            val req = frame.request
            reqId = req.request_id
            op = req.operation
            val timeoutLimit = if (req.operation in LONG_OPS) MAX_LONG_TIMEOUT_MS else MAX_SHORT_TIMEOUT_MS
            val effectiveTimeoutMs = req.timeout_ms.coerceIn(MIN_TIMEOUT_MS, timeoutLimit)
            client.soTimeout = effectiveTimeoutMs

            val outcome = if (req.operation in AndroidBridgeProtocol.NON_IDEMPOTENT_OPS && reqId.isNotBlank()) {
                idempotencyCache.getOrExecute(req.operation, reqId, effectiveTimeoutMs.toLong()) {
                    handler.handle(req, frame.binaryPayload)
                }
            } else {
                handler.handle(req, frame.binaryPayload)
            }
            val safeOutcome = if (outcome.binaryPayload.size > AndroidBridgeProtocol.MAX_BINARY_BYTES) {
                BridgeHandlerOutcome(
                    BridgeResponse(
                        request_id = reqId,
                        ok = false,
                        error_code = "ERR_PAYLOAD_TOO_LARGE",
                        message = "Response binary exceeds 16 MiB cap: ${outcome.binaryPayload.size}",
                    ),
                )
            } else {
                outcome
            }
            writeWithWatchdog(client, WRITE_TIMEOUT_MS) {
                AndroidBridgeProtocol.writeResponseFrame(client.outputStream, safeOutcome)
            }
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            if (elapsedMs >= MarksDiagnostics.SLOW_RPC_THRESHOLD_MS || !safeOutcome.response.ok) {
                MarksDiagnostics.recordIoEvent(
                    "BRIDGE",
                    "op=$op ok=${safeOutcome.response.ok} elapsed_ms=$elapsedMs code=${safeOutcome.response.error_code}",
                )
            }
        } catch (e: BridgeProtocolException) {
            MarksDiagnostics.recordIoEvent("BRIDGE", "protocol_err op=$op req=$reqId code=${e.errorCode} msg=${e.message}")
            sendQuickError(client, reqId, e.errorCode, e.message ?: e.errorCode)
        } catch (_: SocketTimeoutException) {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            MarksDiagnostics.recordIoEvent("BRIDGE", "timeout op=$op req=$reqId elapsed_ms=$elapsedMs")
            sendQuickError(client, reqId, "ERR_TIMEOUT", "Bridge request timed out")
        } catch (_: InterruptedIOException) {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            MarksDiagnostics.recordIoEvent("BRIDGE", "timeout op=$op req=$reqId elapsed_ms=$elapsedMs")
            sendQuickError(client, reqId, "ERR_TIMEOUT", "Bridge request timed out")
        } catch (t: Throwable) {
            MarksLog.e(TAG, "Bridge client error", t)
            MarksDiagnostics.recordIoEvent("BRIDGE", "internal_err op=$op req=$reqId err=${t.javaClass.simpleName}:${t.message}")
            sendQuickError(client, reqId, "ERR_INTERNAL", t.message ?: "Internal bridge error")
        }
    }

    private fun applySocketSendTimeout(client: LocalSocket, timeoutMs: Long) {
        runCatching {
            val fd = client.fileDescriptor ?: return
            Os.setsockoptTimeval(
                fd,
                OsConstants.SOL_SOCKET,
                OsConstants.SO_SNDTIMEO,
                StructTimeval.fromMillis(timeoutMs.coerceAtLeast(1L)),
            )
        }
    }

    private inline fun writeWithWatchdog(client: LocalSocket, timeoutMs: Long, block: () -> Unit) {
        applySocketSendTimeout(client, timeoutMs)
        val timedOut = AtomicBoolean(false)
        val future = runCatching {
            writeWatchdog.schedule({
                timedOut.set(true)
                runCatching { client.shutdownOutput() }
                runCatching { client.close() }
            }, timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        }.getOrNull()
        try {
            block()
        } finally {
            future?.cancel(false)
        }
        if (timedOut.get()) {
            throw SocketTimeoutException("Bridge response write timed out after ${timeoutMs}ms")
        }
    }

    private fun sendQuickError(
        client: LocalSocket,
        reqId: String,
        code: String,
        msg: String,
        timeoutMs: Long = WRITE_TIMEOUT_MS,
    ) {
        runCatching {
            val errResp = BridgeResponse(
                request_id = reqId,
                ok = false,
                error_code = code,
                message = msg,
            )
            writeWithWatchdog(client, timeoutMs) {
                AndroidBridgeProtocol.writeResponseFrame(client.outputStream, BridgeHandlerOutcome(errResp))
            }
        }
    }

    companion object {
        private const val TAG = "AndroidBridgeServer"
        const val DEFAULT_MAX_CONCURRENT = 8
        private const val MIN_TIMEOUT_MS = 250
        private const val INITIAL_SO_TIMEOUT_MS = 10_000
        private const val MAX_SHORT_TIMEOUT_MS = 30_000
        private const val MAX_LONG_TIMEOUT_MS = 120_000
        private const val WRITE_TIMEOUT_MS = 10_000L
        private const val QUICK_ERROR_WRITE_TIMEOUT_MS = 500L
        private val LONG_OPS = setOf("file_pick", "file_copy", "media_scan")

        fun socketPath(context: Context): String = File(context.filesDir, "run/bridge/app-bridge.sock").absolutePath
    }
}
