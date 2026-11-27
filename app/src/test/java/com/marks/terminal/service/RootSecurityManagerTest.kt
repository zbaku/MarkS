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
    fun blocksLongPaddingBypassNormalizationWrappersAndAuditsSuGuard() {
        val longPad = "x".repeat(2500)
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("rm", "-rf", longPad, "/data/data/com.example")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "echo $longPad; rm -rf /vendor/etc")))

        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("rm", "-rf", "//system/bin")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("rm", "-rf", "/sdcard/../data/user/0/com.foo")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("chmod", "777", "/./vendor/etc")))

        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("truncate", "-s", "0", "/data/user/0/com.foo/db")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("shred", "/system/etc/hosts")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("mount", "-o", "remount,rw", "/system")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("toybox", "rm", "-rf", "/system/bin")))

        assertFalse(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/ls", "-la", "/system/bin/rm")))
        assertFalse(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/rm", "-f", "/sdcard/.tmp")))
        assertFalse(
            RootSecurityManager.isDestructiveHostCommand(
                listOf(
                    "/system/bin/sh",
                    "-c",
                    "'/data/app/x/libmarks_rootd.so' --extract-tar - '/data/user/0/com.marks.terminal/files/rootfs'",
                ),
            ),
        )

        val ownFilesDir = "/data/user/0/com.marks.terminal/files"
        RootSecurityManager.guardHostSuCommand(
            "rm -rf '$ownFilesDir/rootfs' && mkdir -p '$ownFilesDir/rootfs'",
            allowedOwnRoots = listOf(ownFilesDir),
        )
        RootSecurityManager.guardHostSuCommand(
            "chmod 0644 '$ownFilesDir/backups/a.tmp'",
            allowedOwnRoots = listOf(ownFilesDir),
        )
        assertTrue(
            RootSecurityManager.isDestructiveHostCommand(
                listOf("/system/bin/sh", "-c", "rm -rf '$ownFilesDir/../com.other/x'"),
                allowedOwnRoots = listOf(ownFilesDir),
            ),
        )
        assertTrue(
            RootSecurityManager.isDestructiveHostCommand(
                listOf("/system/bin/sh", "-c", "rm -rf /system/bin"),
                allowedOwnRoots = listOf(ownFilesDir),
            ),
        )

        val auditFile = File(tempFolder.newFolder("su_audit"), "audit.log")
        var blocked = false
        try {
            RootSecurityManager.guardHostSuCommand("rm -rf /system/bin", listOf(ownFilesDir), auditFile)
        } catch (_: SecurityException) {
            blocked = true
        }
        assertTrue(blocked)
        val logged = RootSecurityManager.readRecentAudit(auditFile, 5)
        assertEquals(1, logged.size)
        assertTrue(logged[0].contains("HOST_SU_BLOCKED"))
    }

    @Test
    fun blocksShellVarQuoteEscapeRedirectDdBypassWhilePreservingLegitimateCommands() {
        // #1: shell variable assignment + expansion, export/local, multi-var concat, ${VAR}
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "P=/system; rm -rf \$P")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "export P=/system; rm -rf \${P}/bin")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "P=/sys; Q=tem; rm -rf \"\$P\$Q\"")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "CMD=rm; \$CMD -rf /vendor/etc")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "sh -c \"P=/data/data; rm -rf \\\$P/x\"")))

        // #1: quote splitting, backslash escape, redirect write, unlink/tee
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "r'm' -rf /system/foo")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "\\rm -rf \"/sys\"\"tem\"/bin")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "echo evil > /system/build.prop")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "P=/vendor/x; echo evil >> \$P")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("unlink", "/system/etc/hosts")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("tee", "/data/data/com.victim/file")))

        // #14: dd of= protected non-/dev paths
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("dd", "if=/dev/zero", "of=/data/data/com.victim/files/secret", "bs=4096", "count=1")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "P=/system/x; dd if=/dev/zero of=\$P")))

        // Benign controls: redirects to /dev/null, read-only var expansion, read from /system via cp, RootfsInstaller seeding
        assertFalse(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "ls /system 2>/dev/null")))
        assertFalse(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "P=/system; ls -la \"\$P\"")))
        assertFalse(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "cp /system/build.prop /sdcard/out.txt")))
        assertFalse(RootSecurityManager.isDestructiveHostCommand(listOf("dd", "if=/dev/zero", "of=/sdcard/boot.img")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("dd", "if=/dev/block/boot", "of=/sdcard/boot.img")))

        val ownFilesDir = "/data/user/0/com.marks.terminal/files"
        val persistCmd = """
            set -e
            mkdir -p '$ownFilesDir/persist'
            seed_layer() {
                src="$ownFilesDir/rootfs/${'$'}1"; dst="$ownFilesDir/persist/${'$'}2"; mode="${'$'}3"
                mkdir -p "${'$'}dst" && chmod "${'$'}mode" "${'$'}dst"
                if [ ! -f "${'$'}dst/.marks-seeded" ]; then
                    if [ -d "${'$'}src" ] && [ -n "${'$'}(ls -A "${'$'}src" 2>/dev/null)" ]; then
                        cp -a "${'$'}src/." "${'$'}dst/" 2>/dev/null || cp -rpf "${'$'}src/." "${'$'}dst/"
                    fi
                    : > "${'$'}dst/.marks-seeded"
                fi
            }
            seed_layer root root 0700
        """.trimIndent()
        RootSecurityManager.guardHostSuCommand(persistCmd, allowedOwnRoots = listOf(ownFilesDir))
        RootSecurityManager.guardHostSuCommand(
            "printf '%s\\n' '3-r6' > '$ownFilesDir/rootfs/.marks-provisioned'",
            allowedOwnRoots = listOf(ownFilesDir),
        )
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
