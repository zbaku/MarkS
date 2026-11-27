package com.marks.terminal.service

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import com.marks.terminal.vt.GhosttyNative
import java.io.File
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

fun interface BridgeOperationHandler {
    fun handle(request: BridgeRequest, binaryPayload: ByteArray): BridgeHandlerOutcome
}

/**
 * Threaded Unix domain server listening on `<filesDir>/run/bridge/app-bridge.sock`
 * with `SO_PEERCRED` UID validation, bounded concurrency, and request deduplication.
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
            Log.e(TAG, "Bridge server start failed", t)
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
                sendQuickError(client, "", "ERR_BUSY", "Bridge worker pool busy")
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
                Log.e(TAG, "Bridge dispatch error", t)
            }
        }
    }

    private fun handleClient(client: LocalSocket) {
        var reqId = ""
        try {
            client.soTimeout = INITIAL_SO_TIMEOUT_MS
            val frame = AndroidBridgeProtocol.readRequestFrame(client.inputStream)
            val req = frame.request
            reqId = req.request_id
            val timeoutLimit = if (req.operation in LONG_OPS) MAX_LONG_TIMEOUT_MS else MAX_SHORT_TIMEOUT_MS
            client.soTimeout = req.timeout_ms.coerceIn(MIN_TIMEOUT_MS, timeoutLimit)

            val outcome = if (req.operation in AndroidBridgeProtocol.NON_IDEMPOTENT_OPS && reqId.isNotBlank()) {
                idempotencyCache.getOrExecute(reqId) { handler.handle(req, frame.binaryPayload) }
            } else {
                handler.handle(req, frame.binaryPayload)
            }
            AndroidBridgeProtocol.writeResponseFrame(client.outputStream, outcome)
        } catch (e: BridgeProtocolException) {
            sendQuickError(client, reqId, e.errorCode, e.message ?: e.errorCode)
        } catch (_: SocketTimeoutException) {
            sendQuickError(client, reqId, "ERR_TIMEOUT", "Bridge request timed out")
        } catch (_: InterruptedIOException) {
            sendQuickError(client, reqId, "ERR_TIMEOUT", "Bridge request timed out")
        } catch (t: Throwable) {
            Log.e(TAG, "Bridge client error", t)
            sendQuickError(client, reqId, "ERR_INTERNAL", t.message ?: "Internal bridge error")
        }
    }

    private fun sendQuickError(client: LocalSocket, reqId: String, code: String, msg: String) {
        runCatching {
            val errResp = BridgeResponse(
                request_id = reqId,
                ok = false,
                error_code = code,
                message = msg,
            )
            AndroidBridgeProtocol.writeResponseFrame(client.outputStream, BridgeHandlerOutcome(errResp))
        }
    }

    companion object {
        private const val TAG = "AndroidBridgeServer"
        const val DEFAULT_MAX_CONCURRENT = 8
        private const val MIN_TIMEOUT_MS = 250
        private const val INITIAL_SO_TIMEOUT_MS = 10_000
        private const val MAX_SHORT_TIMEOUT_MS = 30_000
        private const val MAX_LONG_TIMEOUT_MS = 120_000
        private val LONG_OPS = setOf("file_pick", "file_copy", "backup", "media_scan")

        fun socketPath(context: Context): String = File(context.filesDir, "run/bridge/app-bridge.sock").absolutePath
    }
}
