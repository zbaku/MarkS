package com.marks.terminal.service

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.StatFs
import android.os.VibrationEffect
import android.os.VibratorManager
import androidx.core.content.FileProvider
import com.marks.terminal.vt.GhosttySession
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@Serializable
data class RestrictedDeviceInfo(
    val androidVersion: String,
    val sdkInt: Int,
    val model: String,
    val abi: String,
    val freeStorageBytes: Long,
    val batteryPct: Int,
    val charging: Boolean,
    val networkType: String,
    val connected: Boolean,
)

@Serializable
data class NetworkDiagReport(
    val connected: Boolean,
    val networkType: String,
    val dnsServers: List<String>,
    val dnsProbeOk: Boolean,
    val dnsProbeAddrs: List<String>,
    val hasIpv4: Boolean,
    val hasIpv6: Boolean,
    val httpProbeOk: Boolean,
    val httpProbeStatus: Int,
    val proxyStatus: String,
)

/**
 * Main-thread clipboard bridge (text + PNG + Mode 5522 fallback),
 * restricted device info, network diagnostics, and opt-in vibration.
 */
object BridgeClipboardAndInfo {
    const val PREF_VIBRATE_ENABLED = "vibrate_enabled"
    const val MAX_CLIP_CACHE_FILES = 50
    const val MAX_CLIP_CACHE_BYTES = 100L * 1024L * 1024L
    private val json = Json { prettyPrint = true; encodeDefaults = true }
    private val clipboardThread by lazy {
        HandlerThread("MarksClipboardWorker").apply {
            isDaemon = true
            start()
        }
    }
    private val clipboardHandler by lazy { Handler(clipboardThread.looper) }

    fun sharedDir(context: Context): File = File(context.filesDir, "shared").apply { mkdirs() }

    fun stageClipboardPngFallback(sharedDir: File, pngBytes: ByteArray, nowMs: Long = System.currentTimeMillis()): String {
        sharedDir.mkdirs()
        val name = "clip-$nowMs.png"
        val tmp = File(sharedDir, "$name.tmp")
        val target = File(sharedDir, name)
        tmp.writeBytes(pngBytes)
        if (!tmp.renameTo(target)) { target.writeBytes(pngBytes); tmp.delete() }
        evictSharedCacheLru(sharedDir)
        return "/tmp/marks-shared/$name"
    }

    fun evictSharedCacheLru(sharedDir: File, maxFiles: Int = MAX_CLIP_CACHE_FILES, maxBytes: Long = MAX_CLIP_CACHE_BYTES) {
        val files = sharedDir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") }
            ?.sortedBy { it.lastModified() }?.toMutableList() ?: return
        var total = files.sumOf { it.length() }
        while ((files.size > maxFiles || total > maxBytes) && files.isNotEmpty()) {
            val oldest = files.removeAt(0)
            total -= oldest.length()
            oldest.delete()
        }
    }

    fun writeClipboard(context: Context, mime: String, data: ByteArray): Boolean {
        val appCtx = context.applicationContext ?: context
        return runOnClipboardThreadSync {
            val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@runOnClipboardThreadSync false
            if (mime.startsWith("image/")) {
                val sd = sharedDir(appCtx)
                val path = stageClipboardPngFallback(sd, data)
                val file = File(sd, File(path).name)
                val uri = FileProvider.getUriForFile(appCtx, "${appCtx.packageName}.fileprovider", file)
                cm.setPrimaryClip(ClipData.newUri(appCtx.contentResolver, "MarkS Image", uri))
            } else {
                cm.setPrimaryClip(ClipData.newPlainText("MarkS", String(data, Charsets.UTF_8)))
            }
            true
        } ?: false
    }

    fun readClipboard(context: Context, wantImage: Boolean): Pair<String, ByteArray> {
        val appCtx = context.applicationContext ?: context
        val result = runOnClipboardThreadSync {
            val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@runOnClipboardThreadSync "text/plain" to ByteArray(0)
            val clip = cm.primaryClip ?: return@runOnClipboardThreadSync "text/plain" to ByteArray(0)
            if (clip.itemCount == 0) return@runOnClipboardThreadSync "text/plain" to ByteArray(0)
            val item = clip.getItemAt(0)
            val uri = item.uri
            val desc = clip.description
            val hasImage = desc.hasMimeType("image/*") || (uri != null && appCtx.contentResolver.getType(uri)?.startsWith("image/") == true)
            if ((wantImage || item.text == null) && hasImage && uri != null) {
                val png = readUriAsPng(appCtx, uri)
                if (png != null) return@runOnClipboardThreadSync "image/png" to png
            }
            val text = item.coerceToText(appCtx)?.toString().orEmpty()
            "text/plain" to text.toByteArray(Charsets.UTF_8)
        }
        return result ?: ("text/plain" to ByteArray(0))
    }

    fun pasteClipboardToSession(context: Context, session: GhosttySession): Boolean {
        val (mime, bytes) = readClipboard(context, wantImage = false)
        if (bytes.isEmpty()) return false
        return if (mime == "image/png") {
            if (session.pasteMime("image/png", bytes, isClipboard = true)) true
            else {
                val containerPath = stageClipboardPngFallback(sharedDir(context), bytes)
                session.pasteText(containerPath, isClipboard = true)
            }
        } else {
            session.pasteText(String(bytes, Charsets.UTF_8), isClipboard = true)
        }
    }

    internal const val MAX_DECODE_PIXELS = 16_000_000L
    private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    internal fun isStrictPngHeader(bytes: ByteArray): Boolean {
        if (bytes.size < PNG_SIGNATURE.size) return false
        for (i in PNG_SIGNATURE.indices) {
            if (bytes[i] != PNG_SIGNATURE[i]) return false
        }
        return true
    }

    internal fun isImageDimensionsWithinCap(
        width: Int,
        height: Int,
        maxPixels: Long = MAX_DECODE_PIXELS,
    ): Boolean {
        if (width <= 0 || height <= 0 || maxPixels <= 0L) return false
        return width.toLong() <= maxPixels / height.toLong()
    }

    internal fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray? {
        if (maxBytes < 0) return null
        val out = ByteArrayOutputStream(minOf(maxBytes, 8192).coerceAtLeast(0))
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n == 0) continue
            if (total > maxBytes - n) return null
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    private fun readUriAsPng(context: Context, uri: android.net.Uri): ByteArray? {
        return runCatching {
            val raw = context.contentResolver.openInputStream(uri)?.use {
                readBoundedBytes(it, AndroidBridgeProtocol.MAX_BINARY_BYTES)
            } ?: return null
            if (isStrictPngHeader(raw)) {
                return if (raw.size <= AndroidBridgeProtocol.MAX_BINARY_BYTES) raw else null
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
            if (!isImageDimensionsWithinCap(bounds.outWidth, bounds.outHeight)) return null
            val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return null
            try {
                val out = ByteArrayOutputStream()
                if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) return null
                val png = out.toByteArray()
                if (png.size <= AndroidBridgeProtocol.MAX_BINARY_BYTES) png else null
            } finally {
                bmp.recycle()
            }
        }.getOrNull()
    }

    fun collectDeviceInfo(context: Context): RestrictedDeviceInfo {
        val stat = StatFs(context.filesDir.absolutePath)
        val battIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.coerceAtLeast(1) ?: 100
        val status = battIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val (netType, connected) = currentNetworkState(context)
        return RestrictedDeviceInfo(
            androidVersion = Build.VERSION.RELEASE.orEmpty(),
            sdkInt = Build.VERSION.SDK_INT,
            model = Build.MODEL.orEmpty(),
            abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a",
            freeStorageBytes = stat.availableBytes,
            batteryPct = if (level >= 0) (level * 100) / scale else -1,
            charging = charging,
            networkType = netType,
            connected = connected,
        )
    }

    fun deviceInfoJson(context: Context): String = json.encodeToString(collectDeviceInfo(context))

    fun runNetworkDiagnostics(context: Context, proxyManager: ProxyEnvironmentManager, sessionId: String? = null): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val net = cm?.activeNetwork
        val dns = (if (net != null) cm?.getLinkProperties(net)?.dnsServers else null)
            ?.mapNotNull { it.hostAddress?.substringBefore('%') }.orEmpty()
        val (netType, connected) = currentNetworkState(context)
        val probe = runCatching { InetAddress.getAllByName("example.com").mapNotNull { it.hostAddress } }.getOrElse { emptyList() }
        var hasV4 = false; var hasV6 = false
        runCatching {
            for (iface in NetworkInterface.getNetworkInterfaces()) {
                for (addr in iface.inetAddresses) {
                    if (!addr.isLoopbackAddress) {
                        if (addr is Inet4Address) hasV4 = true else if (addr is Inet6Address) hasV6 = true
                    }
                }
            }
        }
        val httpStatus = runCatching {
            (URL("https://connectivitycheck.gstatic.com/generate_204").openConnection() as HttpURLConnection).run {
                requestMethod = "HEAD"; connectTimeout = 2000; readTimeout = 2000
                try { responseCode } finally { disconnect() }
            }
        }.getOrElse { -1 }
        val report = NetworkDiagReport(
            connected = connected,
            networkType = netType,
            dnsServers = dns,
            dnsProbeOk = probe.isNotEmpty(),
            dnsProbeAddrs = probe.take(4),
            hasIpv4 = hasV4,
            hasIpv6 = hasV6,
            httpProbeOk = httpStatus in 200..399,
            httpProbeStatus = httpStatus,
            proxyStatus = proxyManager.formatRedactedStatus(sessionId),
        )
        return json.encodeToString(report)
    }

    fun isVibrateEnabled(context: Context): Boolean =
        context.getSharedPreferences("marks_prefs", Context.MODE_PRIVATE).getBoolean(PREF_VIBRATE_ENABLED, false)

    fun setVibrateEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("marks_prefs", Context.MODE_PRIVATE).edit().putBoolean(PREF_VIBRATE_ENABLED, enabled).apply()
    }

    fun vibrateIfEnabled(context: Context, durationMs: Long = 20L): Boolean {
        if (!isVibrateEnabled(context)) return false
        val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager ?: return false
        vm.defaultVibrator.vibrate(VibrationEffect.createOneShot(durationMs.coerceIn(5L, 500L), VibrationEffect.DEFAULT_AMPLITUDE))
        return true
    }

    fun handleVibrate(context: Context, args: List<String>): String {
        return when {
            args.contains("--enable") -> { setVibrateEnabled(context, true); "vibrate=enabled" }
            args.contains("--disable") -> { setVibrateEnabled(context, false); "vibrate=disabled" }
            args.contains("--status") -> "vibrate=${if (isVibrateEnabled(context)) "enabled" else "disabled"}"
            else -> {
                val pulsed = vibrateIfEnabled(context, 30L)
                if (pulsed) "vibrate=pulsed" else "vibrate=disabled (run marks-vibrate --enable to opt in)"
            }
        }
    }

    private fun currentNetworkState(context: Context): Pair<String, Boolean> {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return "none" to false
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) } ?: return "none" to false
        val type = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
        val ok = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        return type to ok
    }

    private fun <T> runOnClipboardThreadSync(block: () -> T): T? {
        if (Thread.currentThread() === clipboardThread) return block()
        val ref = AtomicReference<T>()
        val latch = CountDownLatch(1)
        clipboardHandler.post { try { ref.set(block()) } finally { latch.countDown() } }
        latch.await(3, TimeUnit.SECONDS)
        return ref.get()
    }
}
