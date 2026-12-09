package dev.dapdac

import android.app.*
import android.content.Context
import android.os.Environment
import androidx.compose.runtime.*
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.*

const val PORT = 7345
const val DISCO_PORT = 7346
const val CMD_PORT = 7347
const val MAGIC = 0x44414331

const val CMD_PLAY = 0x01
const val CMD_PAUSE = 0x02
const val CMD_NEXT = 0x03
const val CMD_PREV = 0x04
const val CMD_VOL_UP = 0x05
const val CMD_VOL_DOWN = 0x06
const val CMD_SHUTDOWN = 0x07
const val CMD_PAUSE_STREAM = 0x08
const val CMD_RESUME_STREAM = 0x09

enum class Transport { USB, NETWORK, DIRECT, HOTSPOT }
enum class RemapMode { Off, MediaOnly, All }

object Bus {
    var rxOn by mutableStateOf(false)
    var rxStatus by mutableStateOf("Stopped")
    var txOn by mutableStateOf(false)
    var txStatus by mutableStateOf("Stopped")
    var txPaused by mutableStateOf(false)
    var rxPaused by mutableStateOf(false)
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
    @Volatile var receiverCommandSink: ((Int) -> Unit)? = null
    @Volatile var lastScanMs: Long = 0L

    var transport by mutableStateOf(Transport.USB)
    var usb: Boolean
        get() = transport == Transport.USB
        set(value) { transport = if (value) Transport.USB else Transport.NETWORK }
}

object Prefs {
    private const val NAME = "dacit"
    private const val KEY_TAB = "last_tab"
    private const val KEY_RATE = "sample_rate"
    private const val KEY_LOWLAT = "low_latency"
    private const val KEY_MUTE = "mute"
    private const val KEY_REMAP_TX = "remap_buttons"
    private const val KEY_REMAP_RX = "rx_remap"
    private const val KEY_TRANSPORT = "transport"
    private const val KEY_HOTSPOT_HOST = "hotspot_host"
    private const val KEY_TARGET = "target"
    private const val KEY_USB_SEL = "usb_sel"
    private const val KEY_NEVER_ASK = "never_ask_notification"

    fun load(ctx: Context) {
        val p = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        Bus.sampleRate = p.getInt(KEY_RATE, 48000)
        Bus.lowLatency = p.getBoolean(KEY_LOWLAT, false)
        Bus.mute = p.getBoolean(KEY_MUTE, true)
        Bus.remapButtons = p.getBoolean(KEY_REMAP_TX, false)
        Bus.rxRemap = runCatching { RemapMode.valueOf(p.getString(KEY_REMAP_RX, "Off")!!) }.getOrDefault(RemapMode.Off)
        Bus.transport = runCatching { Transport.valueOf(p.getString(KEY_TRANSPORT, "USB")!!) }.getOrDefault(Transport.USB)
        Bus.hotspotHost = p.getString(KEY_HOTSPOT_HOST, "") ?: ""
        Bus.target = p.getString(KEY_TARGET, "") ?: ""
        Bus.usbSel = p.getString(KEY_USB_SEL, "") ?: ""
    }

    fun save(ctx: Context) {
        val p = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
        p.putInt(KEY_RATE, Bus.sampleRate)
        p.putBoolean(KEY_LOWLAT, Bus.lowLatency)
        p.putBoolean(KEY_MUTE, Bus.mute)
        p.putBoolean(KEY_REMAP_TX, Bus.remapButtons)
        p.putString(KEY_REMAP_RX, Bus.rxRemap.name)
        p.putString(KEY_TRANSPORT, Bus.transport.name)
        p.putString(KEY_HOTSPOT_HOST, Bus.hotspotHost)
        p.putString(KEY_TARGET, Bus.target)
        p.putString(KEY_USB_SEL, Bus.usbSel)
        p.apply()
    }

    fun savedTab(ctx: Context): Int = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getInt(KEY_TAB, 0)
    fun saveTab(ctx: Context, i: Int) { ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putInt(KEY_TAB, i).apply() }
    fun neverAsk(ctx: Context): Boolean = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getBoolean(KEY_NEVER_ASK, false)
    fun setNeverAsk(ctx: Context) { ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_NEVER_ASK, true).apply() }
}

fun logCrash(ctx: Context, t: Throwable) {
    if (t is InterruptedException) return
    try {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "DACIt")
        if (!dir.exists()) dir.mkdirs()
        val f = File(dir, "DACIt-crash.txt")
        val sw = StringWriter()
        t.printStackTrace(PrintWriter(sw))
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        f.appendText("\n=== $ts ===\n${Thread.currentThread().name}\n$sw\n")
    } catch (_: Throwable) {
        try {
            val dir = ctx.getExternalFilesDir(null) ?: return
            val f = File(dir, "DACIt-crash.txt")
            val sw = StringWriter()
            t.printStackTrace(PrintWriter(sw))
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            f.appendText("\n=== $ts ===\n${Thread.currentThread().name}\n$sw\n")
        } catch (_: Throwable) {}
    }
}

fun Service.goForeground(type: Int, text: String) {
    getSystemService(NotificationManager::class.java)
        .createNotificationChannel(NotificationChannel("dac", "DACIt", NotificationManager.IMPORTANCE_LOW))
    val n = Notification.Builder(this, "dac").setContentTitle("DACIt").setContentText(text)
        .setSmallIcon(android.R.drawable.ic_media_play).build()
    startForeground(1, n, type)
}

fun networkFor(ctx: Context, host: String?, wifiFallback: Boolean = true): android.net.Network? {
    val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
    val addr = try { java.net.InetAddress.getByName(host ?: return null) } catch (_: Exception) { return null }
    @Suppress("DEPRECATION") val all = cm.allNetworks
    return all.firstOrNull { n -> cm.getLinkProperties(n)?.routes?.any { it.matches(addr) && !it.isDefaultRoute } == true }
        ?: if (wifiFallback) all.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true } else null
}
