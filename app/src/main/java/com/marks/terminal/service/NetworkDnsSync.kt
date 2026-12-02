package com.marks.terminal.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.system.Os
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Monitors Android default network changes and atomically syncs DNS nameservers
 * into `<filesDir>/run/net/resolv.conf` (bind-mounted at `/run/marks/net/resolv.conf`).
 */
class NetworkDnsSync(private val context: Context) {
    private val started = AtomicBoolean(false)
    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val targetFile = File(context.filesDir, "run/net/resolv.conf")

    private val activeVpnNetworks = Collections.synchronizedSet(HashSet<Network>())

    @Volatile
    var lastSyncOk: Boolean = true
        private set

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { syncCurrent() }
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) { syncCurrent() }
        override fun onLost(network: Network) { syncCurrent() }
    }

    private val vpnCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            activeVpnNetworks.add(network)
            syncCurrent()
        }
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                activeVpnNetworks.add(network)
            } else {
                activeVpnNetworks.remove(network)
            }
            syncCurrent()
        }
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) { syncCurrent() }
        override fun onLost(network: Network) {
            activeVpnNetworks.remove(network)
            syncCurrent()
        }
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        syncCurrent()
        runCatching { cm?.registerDefaultNetworkCallback(callback) }
            .onFailure { err -> MarksLog.w(TAG, "Failed to register default network callback", err) }
        runCatching {
            val vpnReq = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            cm?.registerNetworkCallback(vpnReq, vpnCallback)
        }.onFailure { err -> MarksLog.w(TAG, "Failed to register VPN network callback", err) }
    }

    fun stop() {
        if (!started.compareAndSet(true, false)) return
        activeVpnNetworks.clear()
        runCatching { cm?.unregisterNetworkCallback(callback) }
        runCatching { cm?.unregisterNetworkCallback(vpnCallback) }
    }

    fun syncCurrent(): Boolean {
        val (vpnActive, vpnDns) = collectVpnState()
        val hasActiveNetwork = runCatching { cm?.activeNetwork != null }.getOrElse { false }
        val activeDns = if (vpnActive) emptyList() else collectActiveDnsServers()
        val (selected, allowFallback) = selectDnsServers(
            vpnDns = vpnDns,
            activeDns = activeDns,
            vpnActive = vpnActive,
            hasActiveNetwork = hasActiveNetwork,
        )
        val ok = writeAtomicResolvConf(targetFile, selected, allowFallback, vpnActive)
        lastSyncOk = ok
        if (!ok) {
            MarksLog.w(TAG, "Failed to sync resolv.conf to ${targetFile.absolutePath}")
            MarksDiagnostics.recordIoEvent("DNS", "sync_failed path=${targetFile.absolutePath}")
        }
        return ok
    }

    private fun collectVpnState(): Pair<Boolean, List<String>> {
        val manager = cm ?: return false to emptyList()
        var vpnActive = false
        val result = ArrayList<String>()
        val seenNets = HashSet<Network>()
        runCatching {
            val tracked = synchronized(activeVpnNetworks) { activeVpnNetworks.toList() }
            tracked.forEach { net ->
                seenNets.add(net)
                val caps = manager.getNetworkCapabilities(net)
                if (caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    vpnActive = true
                    manager.getLinkProperties(net)?.dnsServers?.forEach { addr ->
                        addr.hostAddress?.trim()?.takeIf { it.isNotEmpty() }?.let(result::add)
                    }
                }
            }
            @Suppress("DEPRECATION")
            manager.allNetworks.forEach { net ->
                if (!seenNets.add(net)) return@forEach
                val caps = manager.getNetworkCapabilities(net)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                    vpnActive = true
                    manager.getLinkProperties(net)?.dnsServers?.forEach { addr ->
                        addr.hostAddress?.trim()?.takeIf { it.isNotEmpty() }?.let(result::add)
                    }
                }
            }
            manager.activeNetwork?.let { active ->
                if (manager.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                    vpnActive = true
                    if (seenNets.add(active)) {
                        manager.getLinkProperties(active)?.dnsServers?.forEach { addr ->
                            addr.hostAddress?.trim()?.takeIf { it.isNotEmpty() }?.let(result::add)
                        }
                    }
                }
            }
        }.onFailure { err ->
            MarksLog.w(TAG, "Failed to collect VPN state", err)
        }
        return vpnActive to result
    }

    private fun collectActiveDnsServers(): List<String> {
        val manager = cm ?: return emptyList()
        val result = ArrayList<String>()
        manager.activeNetwork?.let { active ->
            manager.getLinkProperties(active)?.dnsServers?.forEach { addr ->
                addr.hostAddress?.trim()?.takeIf { it.isNotEmpty() }?.let(result::add)
            }
        }
        return result
    }

    companion object {
        private const val TAG = "NetworkDnsSync"
        private val FALLBACK_DNS = listOf("8.8.8.8", "223.5.5.5")

        fun selectDnsServers(
            vpnDns: List<String>,
            activeDns: List<String>,
            vpnActive: Boolean = false,
            hasActiveNetwork: Boolean = true,
        ): Pair<List<String>, Boolean> = when {
            vpnActive || vpnDns.isNotEmpty() -> vpnDns.distinct() to false
            !hasActiveNetwork -> emptyList<String>() to false
            else -> activeDns to true
        }

        fun formatResolvConf(
            dnsAddresses: List<String>,
            allowFallback: Boolean = true,
            vpnActive: Boolean = false,
        ): String {
            val ipv4 = LinkedHashSet<String>()
            val ipv6 = LinkedHashSet<String>()
            dnsAddresses.forEach { raw ->
                val clean = raw.substringBefore('%').trim()
                if (clean.isNotEmpty() && !clean.contains('\n') && !clean.contains('\r')) {
                    if (clean.contains(':')) ipv6.add(clean) else ipv4.add(clean)
                }
            }
            if (!vpnActive && allowFallback && ipv4.isEmpty()) {
                FALLBACK_DNS.forEach { ipv4.add(it) }
            }
            return buildString {
                append("options timeout:1 attempts:2\n")
                if (vpnActive && ipv4.isEmpty() && ipv6.isEmpty()) {
                    append("# MarkS VPN active: no VPN DNS provided (blocked fallback to prevent DNS leak)\n")
                }
                ipv4.forEach { ip -> append("nameserver ").append(ip).append('\n') }
                ipv6.forEach { ip -> append("nameserver ").append(ip).append('\n') }
            }
        }

        fun writeAtomicResolvConf(
            target: File,
            dnsAddresses: List<String>,
            allowFallback: Boolean = true,
            vpnActive: Boolean = false,
        ): Boolean {
            val content = formatResolvConf(dnsAddresses, allowFallback, vpnActive).toByteArray(Charsets.UTF_8)
            val tmp = File(target.parentFile, "${target.name}.tmp.${ProcessHelper.pidOrTid()}")
            return runCatching {
                target.parentFile?.let { parent ->
                    if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
                        throw IllegalStateException("Failed to create DNS directory: ${parent.absolutePath}")
                    }
                }
                FileOutputStream(tmp).use { fos ->
                    fos.write(content)
                    fos.fd.sync()
                }
                runCatching { Os.chmod(tmp.absolutePath, 420) } // 0644
                if (!tmp.renameTo(target)) {
                    target.writeBytes(content)
                    tmp.delete()
                }
                true
            }.getOrElse { err ->
                runCatching { tmp.delete() }
                MarksLog.w(TAG, "Failed to write resolv.conf: ${target.absolutePath}", err)
                false
            }
        }
    }
}

private object ProcessHelper {
    fun pidOrTid(): Long = Thread.currentThread().id
}
