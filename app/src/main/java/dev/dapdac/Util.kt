package dev.dapdac

import android.app.*
import androidx.compose.runtime.*

const val PORT = 7345
const val DISCO_PORT = 7346
const val MAGIC = 0x44414331 // header: MAGIC, sampleRate, channels (big-endian ints), then PCM16LE

object Bus { // UI state shared with the services
    var rxOn by mutableStateOf(false)
    var rxStatus by mutableStateOf("Stopped")
    var txOn by mutableStateOf(false)
    var txStatus by mutableStateOf("Stopped")
    var target by mutableStateOf("")
    var mute by mutableStateOf(true)
    var usb by mutableStateOf(true)          // true = USB cable, false = network
    var usbSel by mutableStateOf("")
    var usbName by mutableStateOf("")
    val usbDevs = mutableStateListOf<Pair<String, String>>()
    val found = mutableStateListOf<Pair<String, String>>()
}

fun Service.goForeground(type: Int, text: String) {
    getSystemService(NotificationManager::class.java)
        .createNotificationChannel(NotificationChannel("dac", "DAP DAC", NotificationManager.IMPORTANCE_LOW))
    val n = Notification.Builder(this, "dac").setContentTitle("DAP DAC").setContentText(text)
        .setSmallIcon(android.R.drawable.ic_media_play).build()
    startForeground(1, n, type)
}
