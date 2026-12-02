package com.marks.terminal.service

import android.content.Context
import java.io.File

/**
 * Dispatches validated `app-bridge.sock` RPC operations into Android subsystem handlers.
 */
class AndroidBridgeRouter(
    private val context: Context,
    private val proxyManager: ProxyEnvironmentManager,
    private val inFlightProvider: () -> Int = { 0 },
) : BridgeOperationHandler {
    private val auditFile by lazy { File(context.filesDir, "logs/security-audit.log") }
    private val logsHandler by lazy {
        LogsBridgeHandler(
            logsDirProvider = { MarksDiagnostics.logsDir() ?: File(context.filesDir, "logs") },
            isRawIoEnabled = { MarksDiagnostics.isRawPtyRecordingEnabled() },
            setRawIoEnabled = { enabled -> MarksDiagnostics.setRawPtyRecordingEnabled(context, enabled) },
            ptyStatsProvider = { MarksDiagnostics.collectPtyStats() },
            flushLogs = { MarksDiagnostics.flushSync() },
        )
    }

    override fun handle(request: BridgeRequest, binaryPayload: ByteArray): BridgeHandlerOutcome {
        val sid = request.meta["session_id"]
        return runCatching {
            if (shouldAuditBridgeOp(request.operation, request.args)) {
                RootSecurityManager.recordAudit(
                    auditFile,
                    "BRIDGE_OP",
                    "${request.operation} ${request.args.joinToString(" ")}",
                )
            }
            when (request.operation) {
                "ping" -> okText(request, "pong proto=${AndroidBridgeProtocol.VERSION}")
                "clip_get" -> {
                    val wantImg = request.args.contains("--image")
                    val (mime, bytes) = BridgeClipboardAndInfo.readClipboard(context, wantImg)
                    BridgeHandlerOutcome(
                        BridgeResponse(request_id = request.request_id, ok = true, payload_type = mime),
                        bytes,
                    )
                }
                "clip_set" -> {
                    val ok = BridgeClipboardAndInfo.writeClipboard(context, request.payload_type, binaryPayload)
                    if (ok) okText(request, "") else err(request, "ERR_CLIPBOARD", "Failed to update Android clipboard")
                }
                "open" -> okText(request, BridgeFileHandlers.openOrShare(context, false, request.args, binaryPayload, request.meta))
                "share" -> okText(request, BridgeFileHandlers.openOrShare(context, true, request.args, binaryPayload, request.meta))
                "media_scan" -> okText(request, BridgeFileHandlers.scanMedia(context, request.args))
                "notify" -> okText(request, BridgeFileHandlers.postNotification(context, request.args, request.meta))
                "file_pick" -> okText(request, BridgeFileHandlers.pickViaSaf(request.args))
                "file_copy" -> okText(request, BridgeFileHandlers.copyFileOrUri(context, request.args))
                "file_info" -> okText(request, BridgeFileHandlers.fileInfo(context, request.args))
                "device_info" -> okText(request, BridgeClipboardAndInfo.deviceInfoJson(context), "application/json")
                "net_diag" -> okText(request, BridgeClipboardAndInfo.runNetworkDiagnostics(context, proxyManager, sid), "application/json")
                "vibrate" -> okText(request, BridgeClipboardAndInfo.handleVibrate(context, request.args))
                "proxy" -> okText(request, proxyManager.handleCli(request.args, sid))
                "doctor" -> okText(request, TerminalHealthMonitor.probe(context, proxyManager, sid, inFlightProvider()).second)
                "logs" -> okText(request, logsHandler.handleCli(request.args))
                else -> {
                    RootSecurityManager.recordAudit(
                        auditFile,
                        "BRIDGE_REJECTED",
                        "unsupported ${request.operation} ${request.args}",
                    )
                    err(request, "ERR_UNSUPPORTED", "Unknown operation: ${request.operation}")
                }
            }
        }.getOrElse { t ->
            val msg = t.message ?: t.javaClass.simpleName
            if (msg.contains("unauthorized") || msg.contains("traversal") || msg.contains("escapes")) {
                RootSecurityManager.recordAudit(auditFile, "BRIDGE_REJECTED", "${request.operation} ${request.args}: $msg")
            }
            val code = when {
                msg.startsWith("ERR_BUSY") -> "ERR_BUSY"
                msg.startsWith("ERR_UI_BACKGROUND") -> "ERR_UI_BACKGROUND"
                msg.startsWith("ERR_UI_UNAVAILABLE") -> "ERR_UI_UNAVAILABLE"
                msg.startsWith("ERR_TIMEOUT") -> "ERR_TIMEOUT"
                else -> "ERR_BAD_REQUEST"
            }
            err(request, code, msg)
        }
    }

    private fun okText(req: BridgeRequest, text: String, ptype: String = "text/plain"): BridgeHandlerOutcome =
        BridgeHandlerOutcome(
            BridgeResponse(request_id = req.request_id, ok = true, payload_type = ptype),
            text.toByteArray(Charsets.UTF_8),
        )

    private fun err(req: BridgeRequest, code: String, msg: String): BridgeHandlerOutcome =
        BridgeHandlerOutcome(BridgeResponse(request_id = req.request_id, ok = false, error_code = code, message = msg))

    private fun shouldAuditBridgeOp(op: String, args: List<String>): Boolean = when (op) {
        "proxy", "file_copy", "clip_get" -> true
        "logs" -> {
            val sub = args.firstOrNull()?.trim()
            sub == "io" || sub == "clear"
        }
        else -> false
    }
}
