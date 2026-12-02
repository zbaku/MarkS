package com.marks.terminal.service

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

class BridgeClipboardAndInfoTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun fallbackPngStagingCreatesExpectedContainerPathAndEvictsOldestByLru() {
        val dir = tempFolder.newFolder("shared")
        val payload = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)

        val containerPath = BridgeClipboardAndInfo.stageClipboardPngFallback(dir, payload, nowMs = 123456L)
        assertEquals("/tmp/marks-shared/clip-123456.png", containerPath)
        assertTrue(File(dir, "clip-123456.png").isFile)

        // Seed 4 additional files with staggered timestamps and enforce maxFiles = 3.
        for (i in 1..4) {
            val f = File(dir, "clip-000$i.png").apply {
                writeBytes(payload)
                setLastModified(1000L * i)
            }
            assertTrue(f.exists())
        }
        File(dir, "clip-123456.png").setLastModified(9000L)
        BridgeClipboardAndInfo.evictSharedCacheLru(dir, maxFiles = 3, maxBytes = 1024L * 1024L)

        val remaining = dir.listFiles()?.map { it.name }?.toSet().orEmpty()
        assertEquals(setOf("clip-0003.png", "clip-0004.png", "clip-123456.png"), remaining)
    }

    @Test
    fun restrictedDeviceInfoSchemaExcludesSensitiveHardwareIdentifiers() {
        val info = RestrictedDeviceInfo(
            androidVersion = "15",
            sdkInt = 35,
            model = "Pixel Test",
            abi = "arm64-v8a",
            freeStorageBytes = 1024L * 1024L * 1024L,
            batteryPct = 85,
            charging = false,
            networkType = "wifi",
            connected = true,
        )
        val encoded = Json.encodeToString(info)
        assertFalse(encoded.contains("imei", ignoreCase = true))
        assertFalse(encoded.contains("mac", ignoreCase = true))
        assertFalse(encoded.contains("ssaid", ignoreCase = true))
        assertFalse(encoded.contains("serial", ignoreCase = true))
        assertTrue(encoded.contains("\"model\":\"Pixel Test\""))
    }

    @Test
    fun imageDecodeGuards_enforceBoundedReadStrictPngHeaderAndPixelCap() {
        val validPngPrefix = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00)
        val spoofedPrefix = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x00, 0x00, 0x00, 0x00, 0x00)
        assertTrue(BridgeClipboardAndInfo.isStrictPngHeader(validPngPrefix))
        assertFalse(BridgeClipboardAndInfo.isStrictPngHeader(spoofedPrefix))
        assertFalse(BridgeClipboardAndInfo.isStrictPngHeader(byteArrayOf(0x89.toByte(), 0x50, 0x4E)))

        assertTrue(BridgeClipboardAndInfo.isImageDimensionsWithinCap(4000, 4000))
        assertFalse(BridgeClipboardAndInfo.isImageDimensionsWithinCap(4001, 4000))
        assertFalse(BridgeClipboardAndInfo.isImageDimensionsWithinCap(100_000, 100_000))
        assertFalse(BridgeClipboardAndInfo.isImageDimensionsWithinCap(0, 100))

        val payload = ByteArray(1024) { (it and 0x7F).toByte() }
        assertArrayEquals(payload, BridgeClipboardAndInfo.readBoundedBytes(ByteArrayInputStream(payload), 1024))
        assertNull(BridgeClipboardAndInfo.readBoundedBytes(ByteArrayInputStream(payload), 1023))
    }
}
