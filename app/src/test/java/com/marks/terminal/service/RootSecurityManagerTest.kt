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
        val ownFilesDir = "/data/user/0/com.marks.terminal/files"
        assertFalse(
            RootSecurityManager.isDestructiveHostCommand(
                listOf(
                    "/system/bin/sh",
                    "-c",
                    "'/data/app/x/libmarks_rootd.so' --extract-tar - '$ownFilesDir/rootfs'",
                ),
                allowedOwnRoots = listOf(ownFilesDir),
            ),
        )
        assertTrue(
            RootSecurityManager.isDestructiveHostCommand(
                listOf(
                    "/system/bin/sh",
                    "-c",
                    "'/data/app/x/libmarks_rootd.so' --extract-tar - '$ownFilesDir/rootfs'",
                ),
            ),
        )

        RootSecurityManager.guardHostSuCommand(
            "rm -rf '$ownFilesDir/rootfs' && mkdir -p '$ownFilesDir/rootfs'",
            allowedOwnRoots = listOf(ownFilesDir),
        )
        RootSecurityManager.guardHostSuCommand(
            "chmod 0600 '$ownFilesDir/backups/a.tmp'",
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

        // Strict read-only allowlist blocks unlisted write verbs & TOCTOU symlink chains
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("cp", "/sdcard/x", "/data/data/com.x/files/a")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("cp", "-t", "/data/data/com.x/files", "/sdcard/x")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("install", "/sdcard/x", "/data/data/com.x/files/a")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("ln", "-s", "/data/data", "/sdcard/x")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "ln -s /data/data /sdcard/x && rm -rf /sdcard/x")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "ln -s /sdcard/sub /sdcard/x && rm -rf /sdcard/x")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("tar", "-xf", "/sdcard/x", "-C", "/data/data/com.x")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("unzip", "/sdcard/x", "-d", "/data/data/com.x")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "cd /data/data/com.x && cp /sdcard/x a")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("python3", "-c", "open('/data/data/com.x/f','w').write('x')", "/data/data/com.x")))

        // Benign controls: redirects to /dev/null, read-only var expansion, read from /system via cp, RootfsInstaller seeding
        assertFalse(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "ls /system 2>/dev/null")))
        assertFalse(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "P=/system; ls -la \"\$P\"")))
        assertFalse(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "ps -A | grep /system/bin/logcat | grep -v grep | wc -l")))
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

        val ownNativeDir = "/data/app/~~abc/com.marks.terminal-xyz/lib/arm64"
        val bootstrapCmd = "mkdir -p '$ownFilesDir/rootfs/usr/share/terminfo' && " +
            "cp -f '$ownFilesDir/xterm-ghostty.terminfo' '$ownFilesDir/rootfs/usr/share/terminfo/xterm-ghostty.terminfo' && " +
            "sh '$ownFilesDir/bootstrap-marks.sh' '$ownFilesDir/rootfs' '$ownNativeDir' '$ownFilesDir/persist' && " +
            "printf '%s\\n' '3-r6-b3' > '$ownFilesDir/rootfs/.marks-provisioned'"

        val blockedWithoutNative = runCatching {
            RootSecurityManager.guardHostSuCommand(bootstrapCmd, allowedOwnRoots = listOf(ownFilesDir))
        }
        assertTrue(blockedWithoutNative.exceptionOrNull() is SecurityException)

        RootSecurityManager.guardHostSuCommand(
            bootstrapCmd,
            allowedOwnRoots = listOf(ownFilesDir, ownNativeDir),
        )

        val otherAppCmd = bootstrapCmd.replace(ownNativeDir, "/data/app/~~other/com.other-1/lib/arm64")
        val blockedOtherApp = runCatching {
            RootSecurityManager.guardHostSuCommand(otherAppCmd, allowedOwnRoots = listOf(ownFilesDir, ownNativeDir))
        }
        assertTrue(blockedOtherApp.exceptionOrNull() is SecurityException)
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

    @Test
    fun redactSensitive_coversBasicAuthHeadersEnvSuffixesJsonKeysAndSchemelessUserinfo() {
        val raw = """
            Authorization: Basic dXNlcjpwYXNz
            x-api-key: sk-live-987654
            DB_PASSWORD=myTopSecret99
            {"access_token": "tok_secret_123", "refresh_token": "ref_456"}
            postgres://alice:pgPass123@db.internal:5432/app
            alice:sshPass456@bastion.internal
            Contact alice@example.com for support on port 8080
        """.trimIndent()

        val redacted = RootSecurityManager.redactSensitive(raw)
        assertFalse("Basic credential leaked:\n$redacted", redacted.contains("dXNlcjpwYXNz"))
        assertFalse("x-api-key leaked:\n$redacted", redacted.contains("sk-live-987654"))
        assertFalse("DB_PASSWORD leaked:\n$redacted", redacted.contains("myTopSecret99"))
        assertFalse("JSON access_token leaked:\n$redacted", redacted.contains("tok_secret_123"))
        assertFalse("JSON refresh_token leaked:\n$redacted", redacted.contains("ref_456"))
        assertFalse("URL password leaked:\n$redacted", redacted.contains("pgPass123"))
        assertFalse("Schemeless userinfo password leaked:\n$redacted", redacted.contains("sshPass456"))
        assertTrue("Normal email should be preserved:\n$redacted", redacted.contains("alice@example.com"))
    }

    @Test
    fun recordAudit_rotatesAtomicallyAndPreservesBackup() {
        val auditDir = tempFolder.newFolder("audit_rotate")
        val auditFile = File(auditDir, "security-audit.log")
        val backupFile = File(auditDir, "security-audit.log.1")

        RootSecurityManager.recordAudit(auditFile, "EVT1", "first-" + "a".repeat(80), maxBytes = 100L)
        RootSecurityManager.recordAudit(auditFile, "EVT2", "second-" + "b".repeat(80), maxBytes = 100L)
        assertTrue("First rotation must create .1 backup", backupFile.isFile)
        val firstBackup = backupFile.readText()
        assertTrue(firstBackup.contains("EVT1"))

        RootSecurityManager.recordAudit(auditFile, "EVT3", "third-" + "c".repeat(80), maxBytes = 100L)
        assertTrue("Second rotation must retain .1 backup atomically", backupFile.isFile)
        assertTrue(backupFile.readText().contains("EVT2"))
        assertTrue(auditFile.readText().contains("EVT3"))
    }

    @Test
    fun blocksDeepNestedShellEvalDynamicCmdSubstitutionAndEscapeBins() {
        // N1: deep sh -c nesting (> MAX_SHELL_DEPTH=4) must fail closed, not fall open as opaque token
        val deepNested = "sh -c 'sh -c \"sh -c \\\"sh -c \\\\\\\"sh -c \\\\\\\\\\\\\\\"rm -rf /system/x\\\\\\\\\\\\\\\"\\\\\\\"\\\"\"'"
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", deepNested)))
        assertTrue(
            RootSecurityManager.isDestructiveHostCommand(
                listOf(
                    "/system/bin/sh",
                    "-c",
                    "sh -c \"sh -c 'sh -c \\\"sh -c \\\\\\\"sh -c \\\\\\\\\\\\\\\"id\\\\\\\\\\\\\\\"\\\\\\\"\\\"'\"",
                ),
            ),
        )

        // Double-quoted $(...) and backtick deep nesting must fail closed at depth limit
        assertTrue(
            RootSecurityManager.isDestructiveHostCommand(
                listOf(
                    "/system/bin/sh",
                    "-c",
                    "echo \"\$(echo \"\$(echo \"\$(echo \"\$(echo \"\$(rm -rf /system/x)\")\")\")\")\"",
                ),
            ),
        )
        assertTrue(
            RootSecurityManager.isDestructiveHostCommand(
                listOf(
                    "/system/bin/sh",
                    "-c",
                    "echo \"`echo \\`echo \\\\\\`echo \\\\\\\\\\\\\\`echo \\\\\\\\\\\\\\\\\\\\\\\\\\\\\\`rm -rf /system/x\\\\\\\\\\\\\\\\\\\\\\\\\\\\\\`\\\\\\\\\\\\\\`\\\\\\`\\``\"",
                ),
            ),
        )

        // Multi-arg eval & dynamic command substitution at command position
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "eval \"sh\" \"-c\" \"rm -rf /system/x\"")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "eval \"echo ok\" \"; rm -rf /system/x\"")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "eval rm -rf /system/x")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "\$(echo rm) /system/x")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "\"\$(echo rm)\" /system/x")))
        assertTrue(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "`echo rm` /system/x")))

        // Unconditional blocklist for escape/privilege/kernel/power commands
        val blocked = listOf(
            listOf("nsenter", "-t", "1", "-m", "sh"),
            listOf("unshare", "-m", "sh"),
            listOf("chroot", "/"),
            listOf("pivot_root", ".", "old"),
            listOf("reboot"),
            listOf("poweroff"),
            listOf("halt"),
            listOf("shutdown"),
            listOf("setenforce", "0"),
            listOf("insmod", "/tmp/a.ko"),
            listOf("rmmod", "x"),
            listOf("modprobe", "x"),
            listOf("kexec", "-e"),
            listOf("su", "-c", "ls"),
            listOf("sudo", "ls"),
            listOf("magisk"),
            listOf("ksud"),
            listOf("apd"),
        )
        for (cmd in blocked) {
            assertTrue("Expected blocked: $cmd", RootSecurityManager.isDestructiveHostCommand(cmd))
        }

        // Benign controls must stay allowed
        assertFalse(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "eval \"ls\" \"/system\"")))
        assertFalse(RootSecurityManager.isDestructiveHostCommand(listOf("/system/bin/sh", "-c", "echo \"\$(date)\"")))
        assertFalse(RootSecurityManager.isDestructiveHostCommand(listOf("ls", "/system/bin")))
    }
}
