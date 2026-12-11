package dev.dapdac

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!Prefs.isBootStartEnabled(context)) return
        try {
            Bus.rxOn = true
            context.startForegroundService(Intent(context, ReceiverService::class.java))
        } catch (t: Throwable) {
            Bus.rxOn = false
            logCrash(context, t)
            postBootFallbackNotification(context)
        }
    }

    private fun postBootFallbackNotification(context: Context) {
        try {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel("dac", "DACIt", NotificationManager.IMPORTANCE_LOW)
            )
            val openIntent = PendingIntent.getActivity(
                context,
                91,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = Notification.Builder(context, "dac")
                .setContentTitle("DACIt Receiver Ready")
                .setContentText("Tap to start receiver after boot")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentIntent(openIntent)
                .setAutoCancel(true)
                .build()
            nm.notify(91, n)
        } catch (_: Throwable) {}
    }
}
