package com.marks.terminal.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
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
        override fun onAvailable(network: Network) = syncFromNetwork(network)
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = syncAddresses(linkProperties)
        override fun onLost(network: Network) = syncCurrent()
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        syncCurrent()
        runCatching { cm?.registerDefaultNetworkCallback(callback) }
            .onFailure { Log.w(TAG, "Failed to register default network callback", it) }
    }

    fun stop() {
        if (!started.compareAndSet(true, false)) return
        runCatching { cm?.unregisterNetworkCallback(callback) }
    }

    fun syncCurrent() {
        val active = cm?.activeNetwork
        val props = if (active != null) cm?.getLinkProperties(active) else null
        syncAddresses(props)
    }

    private fun syncFromNetwork(network: Network) {
        val props = runCatching { cm?.getLinkProperties(network) }.getOrNull()
        syncAddresses(props)
    }

    private fun syncAddresses(props: LinkProperties?) {
        val dns = props?.dnsServers?.mapNotNull { it.hostAddress?.trim() }.orEmpty()
        writeAtomicResolvConf(targetFile, dns)
    }

    companion object {
        private const val TAG = "NetworkDnsSync"
        private val FALLBACK_DNS = listOf("8.8.8.8", "223.5.5.5")

        fun formatResolvConf(dnsAddresses: List<String>): String {
            val ordered = LinkedHashSet<String>()
            dnsAddresses.forEach { raw ->
                val clean = raw.substringBefore('%').trim()
                if (clean.isNotEmpty() && !clean.contains('\n') && !clean.contains('\r')) {
                    ordered.add(clean)
                }
            }
            FALLBACK_DNS.forEach { ordered.add(it) }
            return buildString {
                append("options timeout:1 attempts:2\n")
                ordered.forEach { ip -> append("nameserver ").append(ip).append('\n') }
            }
        }

        fun writeAtomicResolvConf(target: File, dnsAddresses: List<String>): Boolean {
            target.parentFile?.mkdirs()
            val content = formatResolvConf(dnsAddresses).toByteArray(Charsets.UTF_8)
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
