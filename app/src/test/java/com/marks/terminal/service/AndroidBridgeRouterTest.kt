package com.marks.terminal.service

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidBridgeRouterTest {

    @Test
    fun backupOpIsRejectedWithUnsupportedErrorAndAudited() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val auditFile = File(ctx.filesDir, "logs/security-audit.log")
        auditFile.delete()
        val proxyMgr = ProxyEnvironmentManager(
            store = object : ProxyConfigStore {
                private var cfg = ProxyConfig()
                override fun loadPersistent(): ProxyConfig = cfg
                override fun savePersistent(config: ProxyConfig) { cfg = config }
            },
            envOutputFile = File(ctx.filesDir, "run/net/proxy.env"),
        )
        val router = AndroidBridgeRouter(ctx, proxyMgr)

        val res = router.handle(
            BridgeRequest(request_id = "r-bak", operation = "backup", args = listOf("list")),
            ByteArray(0),
        )
        assertFalse(res.response.ok)
        assertEquals("ERR_UNSUPPORTED", res.response.error_code)

        val auditLines = RootSecurityManager.readRecentAudit(auditFile, 10)
        assertTrue(auditLines.any { it.contains("BRIDGE_REJECTED") && it.contains("backup") })
    }

    @Test
    fun sensitiveBridgeOpsWriteRedactedAuditEntries() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val auditFile = File(ctx.filesDir, "logs/security-audit.log")
        auditFile.delete()
        val proxyMgr = ProxyEnvironmentManager(
            store = object : ProxyConfigStore {
                private var cfg = ProxyConfig()
                override fun loadPersistent(): ProxyConfig = cfg
                override fun savePersistent(config: ProxyConfig) { cfg = config }
            },
            envOutputFile = File(ctx.filesDir, "run/net/proxy.env"),
        )
        val router = AndroidBridgeRouter(ctx, proxyMgr)

        val proxyRes = router.handle(
            BridgeRequest(
                request_id = "r-proxy",
                operation = "proxy",
                args = listOf("--set", "http://alice:TopSecret@127.0.0.1:8080", "--scope", "persistent"),
            ),
            ByteArray(0),
        )
        assertTrue(proxyRes.response.ok)

        val clipRes = router.handle(
            BridgeRequest(request_id = "r-clip", operation = "clip_get"),
            ByteArray(0),
        )
        assertTrue(clipRes.response.ok)

        val auditText = RootSecurityManager.readRecentAudit(auditFile, 20).joinToString("\n")
        assertTrue("Expected BRIDGE_OP for proxy, got:\n$auditText", auditText.contains("BRIDGE_OP") && auditText.contains("proxy"))
        assertFalse("Secret must be redacted in audit log", auditText.contains("TopSecret"))
        assertTrue("Expected BRIDGE_OP for clip_get, got:\n$auditText", auditText.contains("BRIDGE_OP") && auditText.contains("clip_get"))
    }
}
