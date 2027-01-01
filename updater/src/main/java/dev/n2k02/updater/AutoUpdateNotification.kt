package dev.n2k02.updater

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

internal object AutoUpdateNotification {
    const val CHANNEL = "n2k02-updater-manual"
    const val ID = 0x4e324b02

    /** No permission prompt, service, or raw update URL. OS/user notification denial is respected. */
    fun manualRequired(context: Context): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
            != PackageManager.PERMISSION_GRANTED) return false
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "App updates", NotificationManager.IMPORTANCE_DEFAULT))
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val pending = launch?.let {
            PendingIntent.getActivity(context, ID, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Update available")
            .setContentText("Open the app's Updates page to install manually.")
            .setStyle(Notification.BigTextStyle().bigText("Automatic installation was deferred. Open the app's Updates page when it is safe to install manually."))
            .setAutoCancel(true)
        if (pending != null) notification.setContentIntent(pending)
        manager.notify(ID, notification.build())
        true
    }.getOrDefault(false)
}
