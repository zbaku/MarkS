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
    fun resolvConfIncludesTimeoutOptionsActiveDnsAndConditionalFallbacksAtomically() {
        val netDir = tempFolder.newFolder("net")
        val target = File(netDir, "resolv.conf")
        // When real IPv4 DNS is present, do NOT append 8.8.8.8 / 223.5.5.5 unconditionally.
        assertTrue(NetworkDnsSync.writeAtomicResolvConf(target, listOf("192.168.1.1", "fe80::1%wlan0")))

        val text = target.readText()
        assertTrue(text.startsWith("options timeout:1 attempts:2\n"))
        assertTrue(text.contains("nameserver 192.168.1.1\n"))
        assertTrue(text.contains("nameserver fe80::1\n"))
        assertFalse(text.contains("nameserver 8.8.8.8\n"))
        assertFalse(text.contains("nameserver 223.5.5.5\n"))

        // IPv4 precedes IPv6 so cellular IPv6 never crowds out IPv4 within glibc MAXNS=3.
        val formatted = NetworkDnsSync.formatResolvConf(
            listOf("2408:8899::8", "2408:8888::8", "198.18.0.2"),
        )
        val nsLines = formatted.lines().filter { it.startsWith("nameserver ") }
        assertEquals(listOf("nameserver 198.18.0.2", "nameserver 2408:8899::8", "nameserver 2408:8888::8"), nsLines)

        // Pure IPv6 / empty DNS with allowFallback=true injects IPv4 fallbacks before IPv6.
        val pureV6 = NetworkDnsSync.formatResolvConf(listOf("2408:8899::8", "2408:8888::8"), allowFallback = true)
            .lines().filter { it.startsWith("nameserver ") }
        assertEquals(listOf("nameserver 8.8.8.8", "nameserver 223.5.5.5", "nameserver 2408:8899::8", "nameserver 2408:8888::8"), pureV6)

        // VPN DNS prevents fallback injection & carrier DNS leakage.
        val (vpnSelected, vpnAllowFallback) = NetworkDnsSync.selectDnsServers(
            vpnDns = listOf("10.8.0.1"),
            activeDns = listOf("58.22.96.66"),
        )
        assertFalse(vpnAllowFallback)
        val vpnText = NetworkDnsSync.formatResolvConf(vpnSelected, vpnAllowFallback)
        assertTrue(vpnText.contains("nameserver 10.8.0.1\n"))
        assertFalse(vpnText.contains("58.22.96.66"))
        assertFalse(vpnText.contains("8.8.8.8"))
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

    @Test
    fun proxyCliRejectsUnknownArgsAndInvalidUrlsWithoutWipingExistingConfig() {
        val envFile = File(tempFolder.newFolder("proxy_cli"), "proxy.env")
        val fakeStore = object : ProxyConfigStore {
            private var cfg = ProxyConfig()
            override fun loadPersistent(): ProxyConfig = cfg
            override fun savePersistent(config: ProxyConfig) { cfg = config }
        }
        val mgr = ProxyEnvironmentManager(fakeStore, envFile)

        val setRes = mgr.handleCli(listOf("set", "--scope", "temp", "--all", "http://127.0.0.1:9"), "s1")
        assertTrue(setRes.contains("ALL_PROXY=http://127.0.0.1:9"))

        val invalidCommands = listOf(
            listOf("set", "--scope", "temp", "not-a-url"),
            listOf("--scope", "temp", "--all", "not-a-url"),
            listOf("--scope", "bogus", "--all", "http://127.0.0.1:9"),
            listOf("--unknown"),
            listOf("--all"),
            listOf("set", "--scope", "temp"),
            listOf("unset", "--bogus"),
        )
        for (cmd in invalidCommands) {
            val err = runCatching { mgr.handleCli(cmd, "s1") }.exceptionOrNull()
            assertTrue("Expected IllegalArgumentException for $cmd, got $err", err is IllegalArgumentException)
            // Existing temporary proxy MUST remain intact
            assertTrue(mgr.formatRedactedStatus("s1").contains("ALL_PROXY=http://127.0.0.1:9"))
        }

        val unsetRes = mgr.handleCli(listOf("--unset", "--scope", "all"), "s1")
        assertTrue(unsetRes.contains("disabled"))
    }

    @Test
    fun persistentProxyAndResolvSyncSurfaceErrorsWithoutMutatingStore() {
        val blocker = tempFolder.newFile("blocking_parent")
        val badEnvFile = File(blocker, "proxy.env")
        val fakeStore = object : ProxyConfigStore {
            private var cfg = ProxyConfig()
            override fun loadPersistent(): ProxyConfig = cfg
            override fun savePersistent(config: ProxyConfig) { cfg = config }
        }
        val mgr = ProxyEnvironmentManager(fakeStore, badEnvFile)
        val err = runCatching {
            mgr.setProxy(ProxyScope.PERSISTENT, ProxyConfig(httpProxy = "http://127.0.0.1:8080"))
        }.exceptionOrNull()
        assertTrue("Expected IllegalStateException, got $err", err is IllegalStateException)
        assertFalse(mgr.lastEnvSyncOk)
        assertTrue(mgr.lastEnvSyncError != null)
        assertTrue(fakeStore.loadPersistent().isEmpty)

        assertFalse(NetworkDnsSync.writeAtomicResolvConf(File(blocker, "resolv.conf"), listOf("1.1.1.1")))
    }

    @Test
    fun temporaryAndSessionProxySyncEffectiveEnvFileAndFallbackOnClear() {
        val proxyDir = tempFolder.newFolder("proxy_sync_all_scopes")
        val envFile = File(proxyDir, "proxy.env")
        val fakeStore = object : ProxyConfigStore {
            private var cfg = ProxyConfig(httpProxy = "http://127.0.0.1:8001")
            override fun loadPersistent(): ProxyConfig = cfg
            override fun savePersistent(config: ProxyConfig) { cfg = config }
        }
        val mgr = ProxyEnvironmentManager(fakeStore, envFile)

        mgr.setProxy(ProxyScope.SESSION, ProxyConfig(httpsProxy = "http://127.0.0.1:8002"), "s1")
        assertTrue(envFile.isFile)
        assertTrue(envFile.readText().contains("HTTPS_PROXY='http://127.0.0.1:8002'"))

        mgr.setProxy(ProxyScope.TEMPORARY, ProxyConfig(allProxy = "socks5://127.0.0.1:1080"), "s1")
        assertTrue(envFile.readText().contains("ALL_PROXY='socks5://127.0.0.1:1080'"))

        mgr.clearScope(ProxyScope.TEMPORARY, "s1")
        assertTrue(envFile.readText().contains("HTTPS_PROXY='http://127.0.0.1:8002'"))
        assertFalse(envFile.readText().contains("1080"))

        mgr.clearScope(ProxyScope.SESSION, "s1")
        assertTrue(envFile.readText().contains("HTTP_PROXY='http://127.0.0.1:8001'"))
        assertFalse(envFile.readText().contains("8002"))
    }

    @Test
    fun concurrentProxyUpdatesNeverCorruptEnvFileOrDivergeFromStore() {
        val proxyDir = tempFolder.newFolder("proxy_concurrent")
        val envFile = File(proxyDir, "proxy.env")
        val fakeStore = object : ProxyConfigStore {
            @Volatile
            private var cfg = ProxyConfig()
            override fun loadPersistent(): ProxyConfig = cfg
            override fun savePersistent(config: ProxyConfig) { cfg = config }
        }
        val mgr = ProxyEnvironmentManager(fakeStore, envFile)
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val startGate = java.util.concurrent.CountDownLatch(1)
        val doneGate = java.util.concurrent.CountDownLatch(8)

        for (idx in 0 until 8) {
            Thread {
                try {
                    startGate.await()
                    for (iter in 0 until 20) {
                        val port = 9000 + idx * 100 + iter
                        mgr.setProxy(ProxyScope.PERSISTENT, ProxyConfig(httpProxy = "http://127.0.0.1:$port"))
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    doneGate.countDown()
                }
            }.start()
        }
        startGate.countDown()
        assertTrue(doneGate.await(15, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue("Unexpected concurrency errors: $errors", errors.isEmpty())

        val finalCfg = mgr.effectiveConfig().second
        val envText = envFile.readText()
        assertTrue("Expected ${finalCfg.httpProxy} in:\n$envText", envText.contains("HTTP_PROXY='${finalCfg.httpProxy}'"))
        val leftovers = proxyDir.listFiles()?.filter { it.name.contains(".tmp") }.orEmpty()
        assertTrue("Expected no leftover .tmp files, found $leftovers", leftovers.isEmpty())
    }

    @Test
    fun vpnWithoutDnsNeverLeaksActiveOrFallbackDns() {
        val (vpnSelected, vpnAllowFallback) = NetworkDnsSync.selectDnsServers(
            vpnDns = emptyList(),
            activeDns = listOf("192.168.1.1"),
            vpnActive = true,
            hasActiveNetwork = true,
        )
        assertTrue("VPN active without DNS must not select physical network DNS", vpnSelected.isEmpty())
        assertFalse("VPN active without DNS must forbid public fallback", vpnAllowFallback)

        val formatted = NetworkDnsSync.formatResolvConf(
            dnsAddresses = vpnSelected,
            allowFallback = vpnAllowFallback,
            vpnActive = true,
        )
        assertFalse(formatted.contains("192.168.1.1"))
        assertFalse(formatted.contains("8.8.8.8"))
        assertFalse(formatted.contains("223.5.5.5"))
        assertFalse(formatted.lines().any { it.startsWith("nameserver ") })

        val (offlineSelected, offlineFallback) = NetworkDnsSync.selectDnsServers(
            vpnDns = emptyList(),
            activeDns = emptyList(),
            vpnActive = false,
            hasActiveNetwork = false,
        )
        assertTrue(offlineSelected.isEmpty())
        assertFalse(offlineFallback)
    }
}
