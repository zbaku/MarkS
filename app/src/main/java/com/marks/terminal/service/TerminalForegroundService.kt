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
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.marks.terminal.MainActivity
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground service keeping WakeLock + WifiLock active so MarkS UI & background
 * builds/AI sessions remain responsive while screen-off or backgrounded.
 */
class TerminalForegroundService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannels(this)
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MarkS:TerminalWakeLock").apply {
            setReferenceCounted(false)
            acquire()
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "MarkS:WifiLock")?.apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                val count = intent?.getIntExtra(EXTRA_SESSION_COUNT, 1) ?: 1
                val status = intent?.getStringExtra(EXTRA_STATUS_TEXT) ?: "Ubuntu 26.04.1 LTS active"
                val notif = buildOngoingNotification(count, status)
                if (Build.VERSION.SDK_INT >= 34) {
                    startForeground(
                        ONGOING_NOTIF_ID,
                        notif,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                    )
                } else {
                    startForeground(ONGOING_NOTIF_ID, notif)
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        runCatching { wifiLock?.let { if (it.isHeld) it.release() } }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildOngoingNotification(sessionCount: Int, statusText: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = Intent(this, TerminalForegroundService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ONGOING)
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentTitle("MarkS Terminal ($sessionCount session${if (sessionCount == 1) "" else "s"})")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop Service", stopPi)
            .build()
    }

    companion object {
        private const val CHANNEL_ONGOING = "marks_terminal_bg"
        private const val CHANNEL_ALERTS = "marks_terminal_alerts"
        private const val ONGOING_NOTIF_ID = 1001
        private const val ACTION_UPDATE = "com.marks.terminal.ACTION_UPDATE"
        private const val ACTION_STOP = "com.marks.terminal.ACTION_STOP"
        private const val EXTRA_SESSION_COUNT = "session_count"
        private const val EXTRA_STATUS_TEXT = "status_text"
        private val alertId = AtomicInteger(2000)

        fun ensureChannels(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ONGOING) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ONGOING,
                        "MarkS Background Terminal",
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply {
                        description = "Keeps Ubuntu terminal sessions alive in background"
                    },
                )
            }
            if (nm.getNotificationChannel(CHANNEL_ALERTS) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ALERTS,
                        "MarkS AI & Terminal Alerts",
                        NotificationManager.IMPORTANCE_HIGH,
                    ).apply {
                        description = "OSC 9 / 777 / 7501 notifications from CLI and AI tools"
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

        fun stop(context: Context) {
            val intent = Intent(context, TerminalForegroundService::class.java).apply { action = ACTION_STOP }
            runCatching { context.startService(intent) }
        }

        fun postAlert(context: Context, title: String, body: String) {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            ensureChannels(context)
            val launchIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                context,
                0,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_ALERTS)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title.ifBlank { "MarkS" })
                .setContentText(body)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pi)
                .build()
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(alertId.incrementAndGet(), notif)
        }
    }
}
