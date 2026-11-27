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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Monitors Android default network changes and atomically syncs DNS nameservers
 * into `<filesDir>/run/net/resolv.conf` (bind-mounted at `/run/marks/net/resolv.conf`).
 */
class NetworkDnsSync(private val context: Context) {
    private val started = AtomicBoolean(false)
    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val targetFile = File(context.filesDir, "run/net/resolv.conf")

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = syncCurrent()
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = syncCurrent()
        override fun onLost(network: Network) = syncCurrent()
    }

    private val vpnCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = syncCurrent()
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = syncCurrent()
        override fun onLost(network: Network) = syncCurrent()
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        syncCurrent()
        runCatching { cm?.registerDefaultNetworkCallback(callback) }
            .onFailure { Log.w(TAG, "Failed to register default network callback", it) }
        runCatching {
            val vpnReq = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            cm?.registerNetworkCallback(vpnReq, vpnCallback)
        }.onFailure { Log.w(TAG, "Failed to register VPN network callback", it) }
    }

    fun stop() {
        if (!started.compareAndSet(true, false)) return
        runCatching { cm?.unregisterNetworkCallback(callback) }
        runCatching { cm?.unregisterNetworkCallback(vpnCallback) }
    }

    fun syncCurrent() {
        val (selected, allowFallback) = selectDnsServers(collectVpnDnsServers(), collectActiveDnsServers())
        writeAtomicResolvConf(targetFile, selected, allowFallback)
    }

    private fun collectVpnDnsServers(): List<String> {
        val manager = cm ?: return emptyList()
        val result = ArrayList<String>()
        runCatching {
            @Suppress("DEPRECATION")
            manager.allNetworks.forEach { net ->
                val caps = manager.getNetworkCapabilities(net)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                    manager.getLinkProperties(net)?.dnsServers?.forEach { addr ->
                        addr.hostAddress?.trim()?.takeIf { it.isNotEmpty() }?.let(result::add)
                    }
                }
            }
        }
        return result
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

        fun selectDnsServers(vpnDns: List<String>, activeDns: List<String>): Pair<List<String>, Boolean> =
            if (vpnDns.isNotEmpty()) vpnDns to false else activeDns to true

        fun formatResolvConf(dnsAddresses: List<String>, allowFallback: Boolean = true): String {
            val ipv4 = LinkedHashSet<String>()
            val ipv6 = LinkedHashSet<String>()
            dnsAddresses.forEach { raw ->
                val clean = raw.substringBefore('%').trim()
                if (clean.isNotEmpty() && !clean.contains('\n') && !clean.contains('\r')) {
                    if (clean.contains(':')) ipv6.add(clean) else ipv4.add(clean)
                }
            }
            if (allowFallback && ipv4.isEmpty()) {
                FALLBACK_DNS.forEach { ipv4.add(it) }
            }
            return buildString {
                append("options timeout:1 attempts:2\n")
                ipv4.forEach { ip -> append("nameserver ").append(ip).append('\n') }
                ipv6.forEach { ip -> append("nameserver ").append(ip).append('\n') }
            }
        }

        fun writeAtomicResolvConf(target: File, dnsAddresses: List<String>, allowFallback: Boolean = true): Boolean {
            target.parentFile?.mkdirs()
            val content = formatResolvConf(dnsAddresses, allowFallback).toByteArray(Charsets.UTF_8)
            val tmp = File(target.parentFile, "${target.name}.tmp.${ProcessHelper.pidOrTid()}")
            return runCatching {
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
            }.getOrElse {
                tmp.delete()
                false
            }
        }
    }
}

private object ProcessHelper {
    fun pidOrTid(): Long = Thread.currentThread().id
}
