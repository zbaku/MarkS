package com.marks.terminal.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

class RootfsInstallerTest {
    @Test
    fun verifySha256_acceptsMatchingStreamAndRejectsTamperedBytes() {
        val sample = "ubuntu-rootfs-stream-check".toByteArray()
        val expected = MessageDigest.getInstance("SHA-256")
            .digest(sample)
            .joinToString("") { "%02x".format(it) }

        assertEquals(expected, RootfsInstaller.computeSha256Hex(ByteArrayInputStream(sample)))
        assertTrue(RootfsInstaller.verifySha256(ByteArrayInputStream(sample), expected))

        val tampered = sample.copyOf().apply { this[0] = (this[0].toInt() xor 0xFF).toByte() }
        assertFalse(RootfsInstaller.verifySha256(ByteArrayInputStream(tampered), expected))
        assertEquals(64, RootfsInstaller.EXPECTED_ROOTFS_TAR_GZ_SHA256.length)
        assertEquals(64, RootfsInstaller.EXPECTED_ROOTFS_TAR_SHA256.length)
    }

    @Test
    fun resolveRootfsAsset_supportsTarGzAndAapt2UncompressedTar() {
        val gz = RootfsInstaller.resolveRootfsAsset(setOf("ubuntu-26.04-lts-full-arm64.tar.gz", "bootstrap-marks.sh"))
        assertEquals(
            RootfsInstaller.ResolvedRootfsAsset(
                assetName = "ubuntu-26.04-lts-full-arm64.tar.gz",
                isGzipped = true,
                expectedSha256 = RootfsInstaller.EXPECTED_ROOTFS_TAR_GZ_SHA256,
            ),
            gz,
        )

        val plainTar = RootfsInstaller.resolveRootfsAsset(setOf("ubuntu-26.04-lts-full-arm64.tar", "bootstrap-marks.sh"))
        assertEquals(
            RootfsInstaller.ResolvedRootfsAsset(
                assetName = "ubuntu-26.04-lts-full-arm64.tar",
                isGzipped = false,
                expectedSha256 = RootfsInstaller.EXPECTED_ROOTFS_TAR_SHA256,
            ),
            plainTar,
        )

        assertNull(RootfsInstaller.resolveRootfsAsset(emptySet()))
        assertNull(RootfsInstaller.resolveRootfsAsset(setOf("bootstrap-marks.sh")))
    }

    @Test
    fun sanitizeHostTimezone_acceptsValidZoneAndRejectsUnsafeInputs() {
        assertEquals("Asia/Shanghai", RootfsInstaller.sanitizeHostTimezone("Asia/Shanghai"))
        assertEquals("America/New_York", RootfsInstaller.sanitizeHostTimezone(" America/New_York "))
        assertEquals("Etc/GMT+8", RootfsInstaller.sanitizeHostTimezone("Etc/GMT+8"))
        assertEquals("", RootfsInstaller.sanitizeHostTimezone(null))
        assertEquals("", RootfsInstaller.sanitizeHostTimezone(""))
        assertEquals("", RootfsInstaller.sanitizeHostTimezone("../etc/passwd"))
        assertEquals("", RootfsInstaller.sanitizeHostTimezone("/Asia/Shanghai"))
        assertEquals("", RootfsInstaller.sanitizeHostTimezone("Asia/Shanghai;rm -rf /"))
    }

    @Test
    fun needsInstallOrBootstrap_checksBothRootfsAndBootstrapMarkers() {
        val dir = Files.createTempDirectory("marks-rootfs-test").toFile()
        try {
            assertTrue(RootfsInstaller.needsInstallOrBootstrap(dir))

            File(dir, ".marks-installed-version").writeText(RootfsInstaller.expectedRootfsVersion())
            assertTrue(RootfsInstaller.needsInstallOrBootstrap(dir))

            File(dir, ".marks-bootstrap-version").writeText("stale-version")
            assertTrue(RootfsInstaller.needsInstallOrBootstrap(dir))

            File(dir, ".marks-bootstrap-version").writeText(RootfsInstaller.expectedBootstrapVersion())
            assertFalse(RootfsInstaller.needsInstallOrBootstrap(dir))
        } finally {
            dir.deleteRecursively()
        }
    }
}
