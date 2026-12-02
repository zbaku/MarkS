package com.marks.terminal.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.marks.terminal.MainActivity
import com.marks.terminal.R
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground service keeping WakeLock + WifiLock active, syncing DNS resolv.conf,
 * and hosting the versioned `app-bridge.sock` server.
 */
class TerminalForegroundService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var dnsSync: NetworkDnsSync? = null
    private var proxyManager: ProxyEnvironmentManager? = null
    private var bridgeServer: AndroidBridgeServer? = null
    private var lastSessionCount: Int = 0
    private var lastStatusText: String = DEFAULT_STATUS_TEXT
    private val serviceIoExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "MarksServiceIo").apply { isDaemon = true }
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannels(this)
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MarkS:TerminalWakeLock").apply {
            setReferenceCounted(false)
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "MarkS:WifiLock")?.apply {
            setReferenceCounted(false)
        }
        serviceIoExecutor.execute {
            runCatching {
                val dns = NetworkDnsSync(this).apply { start() }
                val proxy = ProxyEnvironmentManager(this).apply { runCatching { syncEffectiveEnv() } }
                val router = AndroidBridgeRouter(this, proxy) { bridgeServer?.inFlightCount() ?: 0 }
                val server = AndroidBridgeServer(AndroidBridgeServer.socketPath(this), router)
                dnsSync = dns
                proxyManager = proxy
                isBridgeListening = server.start()
                bridgeServer = server
                MarksLog.i(TAG, "Bridge listening=$isBridgeListening")
            }.onFailure { err ->
                MarksLog.e(TAG, "Service IO init failed", err)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                lastSessionCount = 0
                updatePowerLocksForSessions(0)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REBIND_BRIDGE -> {
                lastSessionCount = resolveNextSessionCount(ACTION_REBIND_BRIDGE, false, 0, lastSessionCount)
                val status = intent.getStringExtra(EXTRA_STATUS_TEXT) ?: lastStatusText
                lastStatusText = status
                updatePowerLocksForSessions(lastSessionCount)
                promoteToForeground(lastSessionCount, status)
                serviceIoExecutor.execute {
                    runCatching {
                        dnsSync?.syncCurrent()
                        if (!isBridgeListening || !java.io.File(AndroidBridgeServer.socketPath(this)).exists()) {
                            bridgeServer?.stop()
                            val proxy = proxyManager ?: ProxyEnvironmentManager(this).also { proxyManager = it }
                            val router = AndroidBridgeRouter(this, proxy) { bridgeServer?.inFlightCount() ?: 0 }
                            val server = AndroidBridgeServer(AndroidBridgeServer.socketPath(this), router)
                            isBridgeListening = server.start()
                            bridgeServer = server
                            MarksLog.i(TAG, "Bridge rebound listening=$isBridgeListening")
                        }
                    }.onFailure { err ->
                        MarksLog.e(TAG, "Bridge rebind failed", err)
                    }
                }
            }
            else -> {
                val hasExtra = intent?.hasExtra(EXTRA_SESSION_COUNT) == true
                val extraVal = if (hasExtra) intent!!.getIntExtra(EXTRA_SESSION_COUNT, lastSessionCount) else lastSessionCount
                lastSessionCount = resolveNextSessionCount(intent?.action, hasExtra, extraVal, lastSessionCount)
                val status = intent?.getStringExtra(EXTRA_STATUS_TEXT) ?: lastStatusText
                lastStatusText = status
                updatePowerLocksForSessions(lastSessionCount)
                promoteToForeground(lastSessionCount, status)
            }
        }
        return START_STICKY
    }

    private fun updatePowerLocksForSessions(sessionCount: Int) {
        val hold = ResourceMonitor.shouldHoldPowerLocks(sessionCount)
        runCatching {
            wakeLock?.let { wl -> if (hold && !wl.isHeld) wl.acquire() else if (!hold && wl.isHeld) wl.release() }
        }
        runCatching {
            wifiLock?.let { wf -> if (hold && !wf.isHeld) wf.acquire() else if (!hold && wf.isHeld) wf.release() }
        }
    }

    override fun onDestroy() {
        isBridgeListening = false
        runCatching {
            serviceIoExecutor.execute {
                runCatching { bridgeServer?.stop() }
                runCatching { dnsSync?.stop() }
            }
            serviceIoExecutor.shutdown()
        }
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        runCatching { wifiLock?.let { if (it.isHeld) it.release() } }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun promoteToForeground(sessionCount: Int, statusText: String) {
        ensureChannels(this)
        val notif = buildOngoingNotification(sessionCount, statusText)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(ONGOING_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(ONGOING_NOTIF_ID, notif)
        }
    }

    private fun buildOngoingNotification(sessionCount: Int, statusText: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(this, 0, launchIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stopIntent = Intent(this, TerminalForegroundService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(this, 1, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        return NotificationCompat.Builder(this, CHANNEL_ONGOING)
            .setSmallIcon(R.drawable.ic_stat_marks)
            .setContentTitle("MarkS 终端（${sessionCount} 个会话运行中）")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .addAction(R.drawable.ic_notif_stop, "停止服务", stopPi)
            .build()
    }

    companion object {
        @Volatile
        var isBridgeListening: Boolean = false
            private set

        private const val TAG = "TerminalFgService"
        private const val CHANNEL_ONGOING = "marks_terminal_bg"
        private const val CHANNEL_ALERTS = "marks_terminal_alerts"
        private const val ONGOING_NOTIF_ID = 1001
        private const val DEFAULT_STATUS_TEXT = "Ubuntu 26.04 LTS 运行中"
        private const val ACTION_UPDATE = "com.marks.terminal.ACTION_UPDATE"
        const val ACTION_STOP = "com.marks.terminal.ACTION_STOP"
        const val ACTION_REBIND_BRIDGE = "com.marks.terminal.ACTION_REBIND_BRIDGE"
        private const val EXTRA_SESSION_COUNT = "session_count"
        private const val EXTRA_STATUS_TEXT = "status_text"
        private val alertId = AtomicInteger(2000)

        fun resolveNextSessionCount(
            action: String?,
            hasCountExtra: Boolean,
            countExtra: Int,
            currentCount: Int,
        ): Int = when (action) {
            ACTION_REBIND_BRIDGE -> currentCount.coerceAtLeast(0)
            ACTION_STOP -> 0
            else -> if (hasCountExtra) countExtra.coerceAtLeast(0) else currentCount.coerceAtLeast(0)
        }

        fun ensureChannels(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ONGOING) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ONGOING, "MarkS 后台终端", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "保持 Ubuntu 终端会话在后台持续运行"
                    },
                )
            }
            if (nm.getNotificationChannel(CHANNEL_ALERTS) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ALERTS, "MarkS AI 与终端通知", NotificationManager.IMPORTANCE_HIGH).apply {
                        description = "来自 CLI 与 AI 工具的 OSC 9 / 777 / 7501 与 marks-notify 通知"
                    },
                )
            }
        }

        fun updateStatus(context: Context, sessionCount: Int, statusText: String) {
            ensureChannels(context)
            val intent = Intent(context, TerminalForegroundService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_SESSION_COUNT, sessionCount)
                putExtra(EXTRA_STATUS_TEXT, statusText)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun rebindBridgeAndDns(context: Context) {
            runCatching {
                ensureChannels(context)
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, TerminalForegroundService::class.java).apply { action = ACTION_REBIND_BRIDGE },
                )
            }.onFailure { err ->
                MarksLog.w(TAG, "rebindBridgeAndDns failed", err)
            }
        }

        fun postAlert(
            context: Context,
            title: String,
            body: String,
            explicitId: Int? = null,
            sessionId: Int? = null,
        ): Int {
            val resolvedId = explicitId?.takeIf { it > 0 && it != ONGOING_NOTIF_ID } ?: alertId.incrementAndGet()
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return resolvedId
            }
            ensureChannels(context)
            val launchIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                if (sessionId != null && sessionId > 0) putExtra(MainActivity.EXTRA_SESSION_ID, sessionId)
            }
            val pi = PendingIntent.getActivity(
                context,
                sessionId?.coerceAtLeast(1) ?: 0,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_ALERTS)
                .setSmallIcon(R.drawable.ic_stat_marks)
                .setContentTitle(title.ifBlank { "MarkS" })
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pi)
                .build()
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(resolvedId, notif)
            return resolvedId
        }
    }
}
