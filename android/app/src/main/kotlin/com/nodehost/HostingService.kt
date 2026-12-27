package com.nodehost

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock

class HostingService : Service() {
    private val manager by lazy { Manager.get(this) }
    private val main = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastCounts: Manager.HostingStatus? = null
    private var idleSince = 0L
    private var destroyed = false
    private var latestStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "NodeHost servers", NotificationManager.IMPORTANCE_LOW))
        latestStartId = startId
        val counts = lastCounts ?: Manager.HostingStatus(0, 0, 0, 0, 0)
        startForeground(NOTIFICATION, notification(counts))
        idleSince = 0
        when (intent?.action) {
            "STOP_TERMINALS" -> manager.work.execute { manager.terminal.closeAll() }
            "STOP_ALL" -> manager.work.execute { manager.stopAll() }
            "RESTORE_BOOT" -> manager.work.execute {
                runCatching { manager.startBulk(BulkOperations.Action.RESTORE) }
                    .onFailure { BootReceiver.offerRestore(this) }
            }
        }
        main.removeCallbacks(update)
        main.post(update)
        return START_NOT_STICKY
    }

    private val update = Runnable { reconcile() }

    private fun reconcile() {
        val startId = latestStartId
        manager.work.execute {
            val counts = manager.hostingStatus()
            val keepAwake = counts.servers > 0 && manager.settings.read().wakeLock
            main.post status@{
                if (destroyed || startId != latestStartId) return@status
                if (lastCounts != counts) {
                    lastCounts = counts
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(counts))
                }
                if (keepAwake && wakeLock == null) {
                    wakeLock = getSystemService(PowerManager::class.java)
                        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NodeHost:hosting").apply {
                            setReferenceCounted(false)
                            acquire()
                        }
                } else if (!keepAwake) releaseWakeLock()
                val now = SystemClock.elapsedRealtime()
                if (counts.active == 0 && counts.tunnels == 0) {
                    if (idleSince == 0L) idleSince = now
                    if (now - idleSince >= 5000) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelfResult(startId)
                        return@status
                    }
                } else idleSince = 0
                main.postDelayed(update, 1000)
            }
        }
    }

    private fun notification(counts: Manager.HostingStatus): Notification {
        val stop = PendingIntent.getService(this, 1, Intent(this, HostingService::class.java).setAction("STOP_ALL"), PendingIntent.FLAG_IMMUTABLE)
        val stopTerminals = PendingIntent.getService(this, 3, Intent(this, HostingService::class.java)
            .setAction("STOP_TERMINALS"), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("NodeHost hosting").setContentText(buildString {
                append("${counts.servers} servers · ${counts.tunnels} tunnels · ${counts.npmJobs} npm jobs · ${counts.terminals} terminals")
                if (counts.mediaJobs > 0) append(" · ${counts.mediaJobs} media jobs")
                if (counts.servingMedia) append(" · Media serving")
            })
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Stop all", stop).build())
            .apply {
                if (counts.terminals > 0) addAction(Notification.Action.Builder(null, "Stop terminals", stopTerminals).build())
            }.build()
    }

    private fun releaseWakeLock() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
    }

    override fun onDestroy() {
        destroyed = true
        main.removeCallbacks(update)
        releaseWakeLock()
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL = "hosting"
        const val NOTIFICATION = 1147
    }
}
