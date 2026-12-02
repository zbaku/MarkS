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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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

        val hugeTextUpper = runCatching {
            AndroidBridgeProtocol.readRequestFrame(
                ByteArrayInputStream(
                    packRequest(
                        req = BridgeRequest(operation = "clip_set", payload_type = "TEXT/plain"),
                        overrideBinLen = AndroidBridgeProtocol.MAX_TEXT_BYTES + 1,
                    ),
                ),
            )
        }.exceptionOrNull() as BridgeProtocolException
        assertEquals("ERR_PAYLOAD_TOO_LARGE", hugeTextUpper.errorCode)

        val hugeTextMixed = runCatching {
            AndroidBridgeProtocol.readRequestFrame(
                ByteArrayInputStream(
                    packRequest(
                        req = BridgeRequest(operation = "clip_set", payload_type = " Text/HTML "),
                        overrideBinLen = AndroidBridgeProtocol.MAX_TEXT_BYTES + 1,
                    ),
                ),
            )
        }.exceptionOrNull() as BridgeProtocolException
        assertEquals("ERR_PAYLOAD_TOO_LARGE", hugeTextMixed.errorCode)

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

    @Test
    fun idempotencyCacheExpiresTtlEvenWhenAccessedFrequentlyBehindNewerEntries() {
        var now = 0L
        val ttl = 5 * 60_000L
        val cache = BridgeIdempotencyCache(maxEntries = 16, ttlMs = ttl, clockMs = { now })
        cache.put("x", BridgeHandlerOutcome(BridgeResponse(request_id = "x", ok = true, message = "stale-x")))

        // Frequent gets move "x" behind "y" in access-order LinkedHashMap without refreshing savedAtMs.
        now = 2 * 60_000L
        assertEquals("stale-x", cache.get("x")?.response?.message)
        now = 4 * 60_000L
        assertEquals("stale-x", cache.get("x")?.response?.message)
        now = 4 * 60_000L + 30_000L
        cache.put("y", BridgeHandlerOutcome(BridgeResponse(request_id = "y", ok = true, message = "fresh-y")))
        assertEquals("stale-x", cache.get("x")?.response?.message)

        // At t=6m, "x" (>5m old) MUST expire even though "y" (<5m old) sits ahead of it in iterator order.
        now = 6 * 60_000L
        assertNull(cache.get("x"))
        assertEquals("fresh-y", cache.get("y")?.response?.message)

        val recomputed = AtomicInteger(0)
        val freshX = cache.getOrExecute("x") {
            recomputed.incrementAndGet()
            BridgeHandlerOutcome(BridgeResponse(request_id = "x", ok = true, message = "fresh-x"))
        }
        assertEquals(1, recomputed.get())
        assertEquals("fresh-x", freshX.response.message)
    }

    @Test
    fun idempotencyCacheGetOrExecuteDeduplicatesConcurrentCallsAndSkipsFailures() {
        val cache = BridgeIdempotencyCache()
        val execCount = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(4)
        val gate = CountDownLatch(1)

        val futures = (0 until 4).map {
            pool.submit<BridgeHandlerOutcome> {
                gate.await()
                cache.getOrExecute("dup-1") {
                    execCount.incrementAndGet()
                    Thread.sleep(40L)
                    BridgeHandlerOutcome(BridgeResponse(request_id = "dup-1", ok = true, message = "once"))
                }
            }
        }
        gate.countDown()
        val outcomes = futures.map { it.get(5, TimeUnit.SECONDS) }
        assertEquals(1, execCount.get())
        outcomes.forEach { assertEquals("once", it.response.message) }

        // Failed response must not be cached.
        val failCount = AtomicInteger(0)
        val rFail1 = cache.getOrExecute("fail-1") {
            failCount.incrementAndGet()
            BridgeHandlerOutcome(BridgeResponse(request_id = "fail-1", ok = false, message = "err"))
        }
        val rFail2 = cache.getOrExecute("fail-1") {
            failCount.incrementAndGet()
            BridgeHandlerOutcome(BridgeResponse(request_id = "fail-1", ok = true, message = "ok"))
        }
        assertEquals(2, failCount.get())
        assertEquals("err", rFail1.response.message)
        assertEquals("ok", rFail2.response.message)

        // Distinct request_ids execute concurrently without blocking each other.
        val barrier = CyclicBarrier(2)
        val fA = pool.submit<String> {
            cache.getOrExecute("id-a") {
                barrier.await(2, TimeUnit.SECONDS)
                BridgeHandlerOutcome(BridgeResponse(request_id = "id-a", ok = true, message = "A"))
            }.response.message
        }
        val fB = pool.submit<String> {
            cache.getOrExecute("id-b") {
                barrier.await(2, TimeUnit.SECONDS)
                BridgeHandlerOutcome(BridgeResponse(request_id = "id-b", ok = true, message = "B"))
            }.response.message
        }
        assertEquals("A", fA.get(3, TimeUnit.SECONDS))
        assertEquals("B", fB.get(3, TimeUnit.SECONDS))
        pool.shutdownNow()
    }

    @Test
    fun idempotencyCacheSeparatesSameRequestIdByOperationAndTimesOutSlowFollowers() {
        val cache = BridgeIdempotencyCache(defaultWaitTimeoutMs = 50L)

        // Same request_id under different operations MUST NOT collide.
        val clipOut = cache.getOrExecute("clip_set", "shared-id-1") {
            BridgeHandlerOutcome(BridgeResponse(request_id = "shared-id-1", ok = true, message = "clip-ok"))
        }
        val openCalls = AtomicInteger(0)
        val openOut = cache.getOrExecute("open", "shared-id-1") {
            openCalls.incrementAndGet()
            BridgeHandlerOutcome(BridgeResponse(request_id = "shared-id-1", ok = true, message = "open-ok"))
        }
        assertEquals("clip-ok", clipOut.response.message)
        assertEquals("open-ok", openOut.response.message)
        assertEquals(1, openCalls.get())

        // Follower waiting on a stalled leader times out cleanly instead of hanging indefinitely.
        val leaderStarted = CountDownLatch(1)
        val releaseLeader = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val leader = pool.submit<BridgeHandlerOutcome> {
            cache.getOrExecute("file_copy", "slow-1", waitTimeoutMs = 5_000L) {
                leaderStarted.countDown()
                releaseLeader.await(5, TimeUnit.SECONDS)
                BridgeHandlerOutcome(BridgeResponse(request_id = "slow-1", ok = true, message = "done"))
            }
        }
        assertTrue(leaderStarted.await(2, TimeUnit.SECONDS))
        val followerErr = runCatching {
            cache.getOrExecute("file_copy", "slow-1", waitTimeoutMs = 40L) {
                BridgeHandlerOutcome(BridgeResponse(request_id = "slow-1", ok = true))
            }
        }.exceptionOrNull()
        assertTrue(followerErr is BridgeProtocolException)
        assertEquals("ERR_TIMEOUT", (followerErr as BridgeProtocolException).errorCode)
        releaseLeader.countDown()
        assertEquals("done", leader.get(3, TimeUnit.SECONDS).response.message)
        pool.shutdownNow()

        // Oversized response binary payload is rejected by writeResponseFrame.
        val oversized = ByteArray(AndroidBridgeProtocol.MAX_BINARY_BYTES + 1)
        val writeErr = runCatching {
            AndroidBridgeProtocol.writeResponseFrame(
                ByteArrayOutputStream(),
                BridgeHandlerOutcome(BridgeResponse(ok = true), oversized),
            )
        }.exceptionOrNull()
        assertTrue(writeErr is BridgeProtocolException)
        assertEquals("ERR_PAYLOAD_TOO_LARGE", (writeErr as BridgeProtocolException).errorCode)
    }
}
