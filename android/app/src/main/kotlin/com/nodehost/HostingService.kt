package com.nodehost

import android.app.*
import android.content.Intent
import android.os.IBinder

class HostingService : Service() {
    private val manager by lazy { Manager.get(this) }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("hosting", "NodeHost servers", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 1, Intent(this, HostingService::class.java).setAction("STOP_ALL"), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        startForeground(1147, Notification.Builder(this,"hosting").setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("NodeHost hosting session").setContentText("Manage servers in NodeHost")
            .setContentIntent(open).setOngoing(true).addAction(Notification.Action.Builder(null,"Stop all",stop).build()).build())
        if (intent?.action == "STOP_ALL") {
            manager.work.execute { manager.stopAll() }
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() { manager.work.execute { manager.stopAll() }; super.onDestroy() }
}
