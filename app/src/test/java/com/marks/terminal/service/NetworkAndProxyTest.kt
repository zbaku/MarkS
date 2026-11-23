package com.marks.terminal.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class NetworkAndProxyTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun resolvConfIncludesTimeoutOptionsActiveDnsAndFallbacksAtomically() {
        val netDir = tempFolder.newFolder("net")
        val target = File(netDir, "resolv.conf")
        assertTrue(NetworkDnsSync.writeAtomicResolvConf(target, listOf("192.168.1.1", "fe80::1%wlan0", "8.8.8.8")))

        val text = target.readText()
        assertTrue(text.startsWith("options timeout:1 attempts:2\n"))
        assertTrue(text.contains("nameserver 192.168.1.1\n"))
        assertTrue(text.contains("nameserver fe80::1\n"))
        assertTrue(text.contains("nameserver 223.5.5.5\n"))
        // Deduplicated 8.8.8.8 appears once.
        assertEquals(1, Regex("nameserver 8\\.8\\.8\\.8").findAll(text).count())
    }

    @Test
    fun proxyManagerEnforcesScopePrecedenceAndRedactsCredentials() {
        val envFile = File(tempFolder.newFolder("proxy"), "proxy.env")
        val fakeStore = object : ProxyConfigStore {
            private var cfg = ProxyConfig(httpProxy = "http://user:s3cr3t@10.0.0.2:8080")
            override fun loadPersistent(): ProxyConfig = cfg
            override fun savePersistent(config: ProxyConfig) { cfg = config }
        }
        val mgr = ProxyEnvironmentManager(fakeStore, envFile)

        // Persistent active with redacted status.
        val statusPersist = mgr.formatRedactedStatus("s1")
        assertTrue(statusPersist.contains("scope=persistent"))
        assertTrue(statusPersist.contains("http://***@10.0.0.2:8080"))
        assertFalse(statusPersist.contains("s3cr3t"))

        // Session overrides persistent; temporary overrides session.
        mgr.setProxy(ProxyScope.SESSION, ProxyConfig(httpsProxy = "http://sess:pw@127.0.0.1:7890"), "s1")
        assertEquals(ProxyScope.SESSION, mgr.effectiveConfig("s1").first)

        mgr.setProxy(ProxyScope.TEMPORARY, ProxyConfig(allProxy = "socks5://tmp:hidden@127.0.0.1:1080"), "s1")
        val statusTemp = mgr.formatRedactedStatus("s1")
        assertTrue(statusTemp.contains("scope=temporary"))
        assertTrue(statusTemp.contains("socks5://***@127.0.0.1:1080"))
        assertFalse(statusTemp.contains("hidden"))

        mgr.clearScope(ProxyScope.TEMPORARY)
        assertEquals(ProxyScope.SESSION, mgr.effectiveConfig("s1").first)
    }
}
