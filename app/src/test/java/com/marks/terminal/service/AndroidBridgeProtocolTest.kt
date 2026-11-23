package com.marks.terminal.service

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AndroidBridgeProtocolTest {

    private fun packRequest(
        magic: Int = AndroidBridgeProtocol.MAGIC,
        headerVersion: Short = AndroidBridgeProtocol.VERSION.toShort(),
        req: BridgeRequest = BridgeRequest(operation = "ping"),
        bin: ByteArray = ByteArray(0),
        overrideBinLen: Int? = null,
    ): ByteArray {
        val jsonBytes = AndroidBridgeProtocol.json.encodeToString(BridgeRequest.serializer(), req).toByteArray()
        val blen = overrideBinLen ?: bin.size
        val hdr = ByteBuffer.allocate(AndroidBridgeProtocol.HEADER_BYTES).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(magic)
            putShort(headerVersion)
            putShort(0)
            putInt(jsonBytes.size)
            putInt(blen)
        }.array()
        return hdr + jsonBytes + bin
    }

    @Test
    fun validFrameRoundtripsAndResponseSerializesWithOkFlag() {
        val req = BridgeRequest(
            request_id = "req-42",
            operation = "clip_set",
            payload_type = "text/plain",
            args = listOf("-i"),
        )
        val payload = "hello-中文".toByteArray()
        val parsed = AndroidBridgeProtocol.readRequestFrame(ByteArrayInputStream(packRequest(req = req, bin = payload)))
        assertEquals("clip_set", parsed.request.operation)
        assertEquals("req-42", parsed.request.request_id)
        assertArrayEquals(payload, parsed.binaryPayload)

        val out = ByteArrayOutputStream()
        AndroidBridgeProtocol.writeResponseFrame(
            out,
            BridgeHandlerOutcome(BridgeResponse(request_id = "req-42", ok = true), payload),
        )
        val respBytes = out.toByteArray()
        val respHdr = ByteBuffer.wrap(respBytes, 0, AndroidBridgeProtocol.HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
        assertEquals(AndroidBridgeProtocol.MAGIC, respHdr.getInt())
        assertEquals(AndroidBridgeProtocol.VERSION.toShort(), respHdr.getShort())
        assertEquals(AndroidBridgeProtocol.FLAG_OK.toShort(), respHdr.getShort())
    }

    @Test
    fun rejectsBadMagicMismatchedVersionAndOversizedPayloads() {
        val badMagic = runCatching {
            AndroidBridgeProtocol.readRequestFrame(ByteArrayInputStream(packRequest(magic = 0x12345678)))
        }.exceptionOrNull() as BridgeProtocolException
        assertEquals("ERR_BAD_MAGIC", badMagic.errorCode)

        val badVer = runCatching {
            AndroidBridgeProtocol.readRequestFrame(ByteArrayInputStream(packRequest(headerVersion = 1)))
        }.exceptionOrNull() as BridgeProtocolException
        assertEquals("ERR_VERSION", badVer.errorCode)

        val hugeText = runCatching {
            AndroidBridgeProtocol.readRequestFrame(
                ByteArrayInputStream(
                    packRequest(
                        req = BridgeRequest(operation = "clip_set", payload_type = "text/plain"),
                        overrideBinLen = AndroidBridgeProtocol.MAX_TEXT_BYTES + 1,
                    ),
                ),
            )
        }.exceptionOrNull() as BridgeProtocolException
        assertEquals("ERR_PAYLOAD_TOO_LARGE", hugeText.errorCode)

        val hugeBin = runCatching {
            AndroidBridgeProtocol.readRequestFrame(
                ByteArrayInputStream(
                    packRequest(
                        req = BridgeRequest(operation = "clip_set", payload_type = "image/png"),
                        overrideBinLen = AndroidBridgeProtocol.MAX_BINARY_BYTES + 1,
                    ),
                ),
            )
        }.exceptionOrNull() as BridgeProtocolException
        assertEquals("ERR_PAYLOAD_TOO_LARGE", hugeBin.errorCode)
    }

    @Test
    fun idempotencyCacheDeduplicatesWithinTtlAndEnforcesMaxSize() {
        var now = 1_000L
        val cache = BridgeIdempotencyCache(maxEntries = 3, ttlMs = 5_000L, clockMs = { now })
        val out1 = BridgeHandlerOutcome(BridgeResponse(request_id = "r1", ok = true, message = "first"))
        cache.put("r1", out1)
        assertEquals("first", cache.get("r1")?.response?.message)

        cache.put("r2", BridgeHandlerOutcome(BridgeResponse(request_id = "r2", ok = true)))
        cache.put("r3", BridgeHandlerOutcome(BridgeResponse(request_id = "r3", ok = true)))
        cache.put("r4", BridgeHandlerOutcome(BridgeResponse(request_id = "r4", ok = true)))
        assertNull(cache.get("r1"))
        assertTrue(cache.get("r4")?.response?.ok == true)

        now += 6_000L
        assertNull(cache.get("r4"))
    }
}
