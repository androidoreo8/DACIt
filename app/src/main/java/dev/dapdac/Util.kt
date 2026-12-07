package dev.dapdac

import android.app.*
import androidx.compose.runtime.*

const val PORT = 7345
const val DISCO_PORT = 7346
const val MAGIC = 0x44414331 // header: MAGIC, sampleRate, channels (big-endian ints), then PCM16LE

/** Which transport the sender should use. */
enum class Transport { USB, NETWORK, DIRECT, HOTSPOT }

object Bus {
    var rxOn by mutableStateOf(false)
    var rxStatus by mutableStateOf("Stopped")
    var txOn by mutableStateOf(false)
    var txStatus by mutableStateOf("Stopped")
    var target by mutableStateOf("")
    var mute by mutableStateOf(true)
    var usbSel by mutableStateOf("")
    var usbName by mutableStateOf("")
    val usbDevs = mutableStateListOf<Pair<String, String>>()
    val found = mutableStateListOf<Pair<String, String>>()
    var directHost by mutableStateOf("")
    var hotspotHost by mutableStateOf("")

    // The transport is the single source of truth. `usb` is a convenience alias
    // so older UI code that reads/writes `Bus.usb` keeps working.
    var transport by mutableStateOf(Transport.USB)
    var usb: Boolean
        get() = transport == Transport.USB
        set(value) { transport = if (value) Transport.USB else Transport.NETWORK }
}

fun Service.goForeground(type: Int, text: String) {
    getSystemService(NotificationManager::class.java)
        .createNotificationChannel(NotificationChannel("dac", "DACIt", NotificationManager.IMPORTANCE_LOW))
    val n = Notification.Builder(this, "dac").setContentTitle("DACIt").setContentText(text)
        .setSmallIcon(android.R.drawable.ic_media_play).build()
    startForeground(1, n, type)
}
