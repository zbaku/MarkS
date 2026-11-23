package com.marks.terminal.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class RootSecurityManagerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun rejectsTraversalAndSymlinkEscapesOutsideAllowedRoots() {
        val allowed = tempFolder.newFolder("sdcard_root")
        val forbidden = tempFolder.newFolder("forbidden_app_data")
        File(forbidden, "secret.txt").writeText("top-secret")
        val validFile = File(allowed, "notes.txt").apply { writeText("ok") }

        assertTrue(RootSecurityManager.validateReadablePath(validFile.absolutePath, listOf(allowed)).isSuccess)
        assertTrue(RootSecurityManager.validateReadablePath("${allowed.absolutePath}/../forbidden_app_data/secret.txt", listOf(allowed)).isFailure)

        val link = File(allowed, "escape_link")
        Files.createSymbolicLink(link.toPath(), forbidden.toPath())
        val escaped = File(link, "secret.txt")
        val res = RootSecurityManager.validateReadablePath(escaped.absolutePath, listOf(allowed))
        assertTrue(res.isFailure)
    }

    @Test
    fun blocksDestructiveHostCommandsAndAllowsHarmlessInspection() {
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("rm", "-rf", "/system/bin")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("dd", "if=/dev/zero", "of=/dev/block/by-name/boot")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "chmod 777 /vendor/etc/foo")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("mkfs.ext4", "/sdcard/img")))

        assertFalse(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/ls", "-la", "/sdcard")))
        assertFalse(RootSecurityManager.isDestructiveHostCommand(listOf("rm", "-f", "/sdcard/.tmp_check")))
    }

    @Test
    fun redactsSshKeysBearerTokensProxyPasswordsAndApiKeysInTextAndAudit() {
        val raw = """
            -----BEGIN OPENSSH PRIVATE KEY-----
            b3BlbnNzaC1rZXktdjEAAAAABG5vbmU=
            -----END OPENSSH PRIVATE KEY-----
            Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.abc.def
            proxy=http://alice:SuperSecretPass@127.0.0.1:8888
            ANTHROPIC_API_KEY=sk-ant-api03-1234567890 OPENAI_API_KEY="sk-proj-abcdef" GH_TOKEN=ghp_xyz123
        """.trimIndent()

        val redacted = RootSecurityManager.redactSensitive(raw)
        assertFalse(redacted.contains("b3BlbnNzaC1rZXktdjE"))
        assertFalse(redacted.contains("eyJhbGciOi"))
        assertFalse(redacted.contains("SuperSecretPass"))
        assertFalse(redacted.contains("sk-ant-api03"))
        assertFalse(redacted.contains("sk-proj-abcdef"))
        assertFalse(redacted.contains("ghp_xyz123"))
        assertTrue(redacted.contains("[REDACTED_PRIVATE_KEY]"))
        assertTrue(redacted.contains("Bearer [REDACTED]"))
        assertTrue(redacted.contains("http://***@127.0.0.1:8888"))

        val auditFile = File(tempFolder.newFolder("audit"), "audit.log")
        RootSecurityManager.recordAudit(auditFile, "BLOCK", "rm -rf /system with https://u:pw@host:90")
        val lines = RootSecurityManager.readRecentAudit(auditFile, 5)
        assertEquals(1, lines.size)
        assertFalse(lines[0].contains("pw@host"))
        assertTrue(lines[0].contains("https://***@host:90"))
    }
}
