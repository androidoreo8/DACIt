package dev.dapdac

import android.app.*

const val PORT = 7345
const val MAGIC = 0x44414331 // header: MAGIC, sampleRate, channels (big-endian ints), then PCM16LE

fun Service.goForeground(type: Int, text: String) {
    getSystemService(NotificationManager::class.java)
        .createNotificationChannel(NotificationChannel("dac", "DAP DAC", NotificationManager.IMPORTANCE_LOW))
    val n = Notification.Builder(this, "dac").setContentTitle("DAP DAC").setContentText(text)
        .setSmallIcon(android.R.drawable.ic_media_play).build()
    startForeground(1, n, type)
}
