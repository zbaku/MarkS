package com.marks.terminal.service

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException

@Serializable
data class BridgeRequest(
    val protocol_version: Int = AndroidBridgeProtocol.VERSION,
    val request_id: String = "",
    val operation: String,
    val payload_type: String = "none",
    val timeout_ms: Int = 10_000,
    val args: List<String> = emptyList(),
    val meta: Map<String, String> = emptyMap(),
)

@Serializable
data class BridgeResponse(
    val protocol_version: Int = AndroidBridgeProtocol.VERSION,
    val request_id: String = "",
    val ok: Boolean,
    val error_code: String = "",
    val message: String = "",
    val payload_type: String = "none",
    val meta: Map<String, String> = emptyMap(),
)

data class BridgeFrame(
    val flags: Int,
    val request: BridgeRequest,
    val binaryPayload: ByteArray,
)

data class BridgeHandlerOutcome(
    val response: BridgeResponse,
    val binaryPayload: ByteArray = ByteArray(0),
)

class BridgeProtocolException(
    val errorCode: String,
    message: String,
) : Exception(message)

/**
 * Framed binary+JSON RPC codec matching `marks_bridge_hdr_t` in `marks_proto.h`.
 */
object AndroidBridgeProtocol {
    const val MAGIC = 0x4D4B4232 // "MKB2"
    const val VERSION = 2
    const val HEADER_BYTES = 16
    const val FLAG_OK = 0x0001
    const val MAX_JSON_BYTES = 256 * 1024
    const val MAX_TEXT_BYTES = 4 * 1024 * 1024
    const val MAX_BINARY_BYTES = 16 * 1024 * 1024

    val NON_IDEMPOTENT_OPS = setOf("clip_set", "notify", "open", "share", "vibrate", "file_copy", "backup")

    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun readRequestFrame(inp: InputStream): BridgeFrame {
        val hdr = ByteBuffer.wrap(readExact(inp, HEADER_BYTES)).order(ByteOrder.BIG_ENDIAN)
        val magic = hdr.getInt()
        if (magic != MAGIC) throw BridgeProtocolException("ERR_BAD_MAGIC", "Invalid magic: 0x${magic.toString(16)}")
        val version = hdr.getShort().toInt() and 0xFFFF
        if (version != VERSION) throw BridgeProtocolException("ERR_VERSION", "Unsupported protocol version: $version")
        val flags = hdr.getShort().toInt() and 0xFFFF
        val jsonLen = hdr.getInt()
        val binLen = hdr.getInt()
        if (jsonLen <= 0 || jsonLen > MAX_JSON_BYTES) {
            throw BridgeProtocolException("ERR_PAYLOAD_TOO_LARGE", "Invalid JSON metadata length: $jsonLen")
        }
        if (binLen < 0 || binLen > MAX_BINARY_BYTES) {
            throw BridgeProtocolException("ERR_PAYLOAD_TOO_LARGE", "Binary payload exceeds 16 MiB cap: $binLen")
        }
        val reqJson = String(readExact(inp, jsonLen), Charsets.UTF_8)
        val req = runCatching { json.decodeFromString<BridgeRequest>(reqJson) }
            .getOrElse { throw BridgeProtocolException("ERR_BAD_REQUEST", "Malformed request JSON") }
        if (req.protocol_version != VERSION) {
            throw BridgeProtocolException("ERR_VERSION", "JSON protocol_version mismatch: ${req.protocol_version}")
        }
        if (req.payload_type.trim().startsWith("text/", ignoreCase = true) && binLen > MAX_TEXT_BYTES) {
            throw BridgeProtocolException("ERR_PAYLOAD_TOO_LARGE", "Text payload exceeds 4 MiB cap: $binLen")
        }
        val bin = if (binLen > 0) readExact(inp, binLen) else ByteArray(0)
        return BridgeFrame(flags = flags, request = req, binaryPayload = bin)
    }

    fun writeResponseFrame(out: OutputStream, outcome: BridgeHandlerOutcome) {
        val jsonBytes = json.encodeToString(outcome.response).toByteArray(Charsets.UTF_8)
        val bin = outcome.binaryPayload
        val hdr = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(MAGIC)
            putShort(VERSION.toShort())
            putShort(if (outcome.response.ok) FLAG_OK.toShort() else 0)
            putInt(jsonBytes.size)
            putInt(bin.size)
        }.array()
        out.write(hdr)
        out.write(jsonBytes)
        if (bin.isNotEmpty()) out.write(bin)
        out.flush()
    }

    private fun readExact(inp: InputStream, len: Int): ByteArray {
        val out = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = inp.read(out, off, len - off)
            if (n < 0) throw EOFException("Unexpected EOF after $off/$len bytes")
            off += n
        }
        return out
    }
}

/**
 * Bounded LRU+TTL deduplication cache for non-idempotent bridge operations.
 */
class BridgeIdempotencyCache(
    private val maxEntries: Int = 512,
    private val ttlMs: Long = 5 * 60_000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private data class Entry(val savedAtMs: Long, val outcome: BridgeHandlerOutcome)

    private val entries = LinkedHashMap<String, Entry>(64, 0.75f, true)
    private val inFlight = HashMap<String, CompletableFuture<BridgeHandlerOutcome>>()

    @Synchronized
    fun get(requestId: String): BridgeHandlerOutcome? {
        if (requestId.isBlank()) return null
        val now = clockMs()
        pruneExpired(now)
        return entries[requestId]?.outcome
    }

    @Synchronized
    fun put(requestId: String, outcome: BridgeHandlerOutcome) {
        if (requestId.isBlank()) return
        putLocked(requestId, outcome)
    }

    fun getOrExecute(requestId: String, compute: () -> BridgeHandlerOutcome): BridgeHandlerOutcome {
        if (requestId.isBlank()) return compute()
        var future: CompletableFuture<BridgeHandlerOutcome>? = null
        var isOwner = false
        synchronized(this) {
            pruneExpired(clockMs())
            entries[requestId]?.outcome?.let { return it }
            val existing = inFlight[requestId]
            if (existing != null) {
                future = existing
            } else {
                future = CompletableFuture()
                inFlight[requestId] = future!!
                isOwner = true
            }
        }
        if (!isOwner) {
            return try {
                future!!.get()
            } catch (e: ExecutionException) {
                throw (e.cause ?: e)
            }
        }
        return try {
            val outcome = compute()
            synchronized(this) {
                inFlight.remove(requestId)
                if (outcome.response.ok) {
                    putLocked(requestId, outcome)
                }
            }
            future!!.complete(outcome)
            outcome
        } catch (t: Throwable) {
            synchronized(this) {
                inFlight.remove(requestId)
            }
            future!!.completeExceptionally(t)
            throw t
        }
    }

    private fun putLocked(requestId: String, outcome: BridgeHandlerOutcome) {
        val now = clockMs()
        pruneExpired(now)
        entries[requestId] = Entry(now, outcome)
        while (entries.size > maxEntries) {
            val eldestKey = entries.entries.iterator().next().key
            entries.remove(eldestKey)
        }
    }

    private fun pruneExpired(nowMs: Long) {
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            if (nowMs - it.next().value.savedAtMs > ttlMs) {
                it.remove()
            }
        }
    }
}
