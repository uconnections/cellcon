package com.uconnection.cellcon.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.uconnection.cellcon.MainActivity

object NotificationHelper {
    const val CHANNEL_COMMANDS = "cellcon_remote_commands"
    const val CHANNEL_SYNC = "cellcon_sync"

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_COMMANDS,
                "Remote Commands",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Alerts when a paired device requests an SMS or call"
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_SYNC,
                "Sync & Backup",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Background sync and chunked cloud backup updates"
            }
        )
    }

    fun notifyRemoteCommand(context: Context, commandId: String, title: String, body: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            context,
            commandId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_COMMANDS)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(commandId.hashCode(), notification)
        }
    }
}
