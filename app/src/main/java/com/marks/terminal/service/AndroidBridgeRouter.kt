package com.marks.terminal.service

import android.content.Context
import java.io.File

/**
 * Dispatches validated `app-bridge.sock` RPC operations into Android subsystem handlers.
 */
class AndroidBridgeRouter(
    private val context: Context,
    private val proxyManager: ProxyEnvironmentManager,
) : BridgeOperationHandler {

    override fun handle(request: BridgeRequest, binaryPayload: ByteArray): BridgeHandlerOutcome {
        val sid = request.meta["session_id"]
        return runCatching {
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
                "doctor" -> okText(request, runQuickDoctor(sid))
                "backup" -> okText(request, "Container backup CLI lands in Stage 5; use UI「管理容器」for resets now")
                else -> err(request, "ERR_UNSUPPORTED", "Unknown operation: ${request.operation}")
            }
        }.getOrElse { t ->
            err(request, "ERR_BAD_REQUEST", t.message ?: t.javaClass.simpleName)
        }
    }

    private fun runQuickDoctor(sid: String?): String {
        val sockPath = RootDaemonManager.socketPath(context)
        val health = RootDaemonManager.queryHealth(sockPath)
        val resolv = File(context.filesDir, "run/net/resolv.conf")
        val dnsLines = if (resolv.isFile) resolv.readLines().filter { it.startsWith("nameserver") }.size else 0
        return buildString {
            appendLine("marks-doctor:")
            appendLine("  rootd_pid=${health?.pid ?: -1} alive_sessions=${health?.aliveSessions ?: 0} ns_ok=${health?.nsOk ?: false}")
            appendLine("  bridge_sock=${File(AndroidBridgeServer.socketPath(context)).exists()}")
            appendLine("  resolv_conf_servers=$dnsLines")
            appendLine("  vibrate=${BridgeClipboardAndInfo.isVibrateEnabled(context)}")
            append("  proxy=${proxyManager.formatRedactedStatus(sid).replace('\n', ' ')}")
        }
    }

    private fun okText(req: BridgeRequest, text: String, ptype: String = "text/plain"): BridgeHandlerOutcome =
        BridgeHandlerOutcome(
            BridgeResponse(request_id = req.request_id, ok = true, payload_type = ptype),
            text.toByteArray(Charsets.UTF_8),
        )

    private fun err(req: BridgeRequest, code: String, msg: String): BridgeHandlerOutcome =
        BridgeHandlerOutcome(BridgeResponse(request_id = req.request_id, ok = false, error_code = code, message = msg))
}
