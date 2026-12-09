package dev.dapdac

import android.app.*
import androidx.compose.runtime.*

const val PORT = 7345
const val DISCO_PORT = 7346
const val MAGIC = 0x44414331

/** Magic prefix on a 10 ms chunk that carries a control byte instead of audio. USB forward channel only. */
const val CMD_MAGIC = 0x44414343
const val CMD_PROTO_VERSION = 1

const val CMD_PLAY = 0x01
const val CMD_PAUSE = 0x02
const val CMD_NEXT = 0x03
const val CMD_PREV = 0x04
const val CMD_VOL_UP = 0x05
const val CMD_VOL_DOWN = 0x06

enum class Transport { USB, NETWORK, DIRECT, HOTSPOT }
enum class RemapMode { Off, MediaOnly, All }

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
    var directOn by mutableStateOf(false)
    var hotspotHost by mutableStateOf("")
    var hotspotSsid by mutableStateOf("")
    var hotspotPass by mutableStateOf("")
    var hotspotIp by mutableStateOf("")
    var customSsid by mutableStateOf("")
    var customPass by mutableStateOf("")

    var sampleRate by mutableStateOf(48000)
    var remapButtons by mutableStateOf(false)
    var rxRemap by mutableStateOf(RemapMode.Off)
    var lowLatency by mutableStateOf(false)

    var audioInfo by mutableStateOf("")
    var senderInfo by mutableStateOf("")

    @Volatile var senderCommandSink: ((Int) -> Unit)? = null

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

fun networkFor(ctx: android.content.Context, host: String?, wifiFallback: Boolean = true): android.net.Network? {
    val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
    val addr = try { java.net.InetAddress.getByName(host ?: return null) } catch (_: Exception) { return null }
    @Suppress("DEPRECATION") val all = cm.allNetworks
    return all.firstOrNull { n -> cm.getLinkProperties(n)?.routes?.any { it.matches(addr) && !it.isDefaultRoute } == true }
        ?: if (wifiFallback) all.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true } else null
}
