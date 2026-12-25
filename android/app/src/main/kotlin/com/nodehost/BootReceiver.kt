package com.nodehost

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED ||
            !context.getSystemService(UserManager::class.java).isUserUnlocked ||
            !HostingSettings(context).read().boot) return
        val pending = goAsync()
        val manager = Manager.get(context)
        manager.work.execute {
            try {
                if (manager.bootProjects().isNotEmpty()) {
                    runCatching {
                        context.startForegroundService(Intent(context, HostingService::class.java).setAction("RESTORE_BOOT"))
                    }.onFailure { offerRestore(context) }
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        fun offerRestore(context: Context) {
            val notifications = context.getSystemService(NotificationManager::class.java)
            if (!notifications.areNotificationsEnabled()) return
            val channel = "restoration"
            notifications.createNotificationChannel(NotificationChannel(channel, "NodeHost restoration", NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(context, 3, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            notifications.notify(1148, Notification.Builder(context, channel)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("NodeHost projects are ready to restore")
                .setContentText("Open Settings and select Restore boot projects.")
                .setContentIntent(open).setAutoCancel(true).build())
        }
    }
}
