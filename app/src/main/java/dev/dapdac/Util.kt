package dev.dapdac

import android.app.*
import androidx.compose.runtime.*

const val PORT = 7345
const val DISCO_PORT = 7346
const val MAGIC = 0x44414331

// Command opcodes sent from DAP → sender on the same socket
const val CMD_PLAY = 0x01
const val CMD_PAUSE = 0x02
const val CMD_NEXT = 0x03
const val CMD_PREV = 0x04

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

    // Hotspot credentials (filled by HotspotHelper)
    var hotspotSsid by mutableStateOf("")
    var hotspotPass by mutableStateOf("")
    var hotspotIp by mutableStateOf("")

    // Optional custom SSID/password for Android 13+ only
    var customSsid by mutableStateOf("")
    var customPass by mutableStateOf("")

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
