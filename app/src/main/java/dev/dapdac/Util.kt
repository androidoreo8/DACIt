package dev.dapdac

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.Parcelable
import androidx.compose.runtime.*
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentHashMap

const val PORT = 7345
const val DISCO_PORT = 7346
const val CMD_PORT = 7347
const val MAGIC = 0x44414331
const val MAGIC_FRAMED = 0x44414332
const val MAGIC_UDP = 0x44414333
const val PKT_AUDIO = 1
const val PKT_CMD = 2

const val ENC_PCM_16 = 1
const val ENC_PCM_24 = 2
const val ENC_PCM_FLOAT = 3
const val ENC_OPUS = 4
const val ENC_AAC = 5
const val ENC_FLAC = 6

const val CMD_PLAY = 0x01
const val CMD_PAUSE = 0x02
const val CMD_NEXT = 0x03
const val CMD_PREV = 0x04
const val CMD_VOL_UP = 0x05
const val CMD_VOL_DOWN = 0x06
const val CMD_SHUTDOWN = 0x07
const val CMD_PAUSE_STREAM = 0x08
const val CMD_RESUME_STREAM = 0x09
const val CMD_STATE_PLAYING = 0x0A
const val CMD_STATE_PAUSED = 0x0B
const val CMD_STATE_NOCONTROL = 0x0C
const val CMD_STATE_NEXT = 0x0D
const val CMD_STATE_PREV = 0x0E

enum class Transport { USB, NETWORK, DIRECT, HOTSPOT, BLUETOOTH }
enum class RemapMode { Off, MediaOnly, All }
enum class CodecMode { PCM, FLAC, OPUS, AAC }
enum class MuteMode { SessionAndMinVol, SessionOnly, StrictZero }
enum class BufferMode { Auto, UltraLow, Custom }

data class SavedReceiver(val name: String, val host: String)
data class RxSourceUi(
    val id: String,
    val label: String,
    val formatLabel: String,
    val gain: Float = 1f,
    val muted: Boolean = false,
    val level: Float = 0f
)

object Bus {
    var rxOn by mutableStateOf(false)
    var rxStatus by mutableStateOf("Stopped")
    var txOn by mutableStateOf(false)
    var txStatus by mutableStateOf("Stopped")
    var txPaused by mutableStateOf(false)
    var rxMediaPaused by mutableStateOf(false)
    var rxNote by mutableStateOf("")
    var target by mutableStateOf("")
    var mute by mutableStateOf(true)
    var muteMode by mutableStateOf(MuteMode.SessionAndMinVol)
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

    var btOn by mutableStateOf(false)
    var btTargetAddress by mutableStateOf("")
    var btTargetName by mutableStateOf("")
    val btPeers = mutableStateListOf<Pair<String, String>>()

    var sampleRate by mutableIntStateOf(48000)
    var bitDepth by mutableIntStateOf(16)
    var codec by mutableStateOf(CodecMode.PCM)
    var codecBitrate by mutableIntStateOf(160_000)
    var captureMediaOnly by mutableStateOf(false)
    val capturePackages = mutableStateListOf<String>()
    var useUdpWireless by mutableStateOf(false)

    var remapButtons by mutableStateOf(false)
    var rxRemap by mutableStateOf(RemapMode.Off)
    var bufferMode by mutableStateOf(BufferMode.Auto)
    var customBufferMs by mutableIntStateOf(40)
    var lowLatency: Boolean
        get() = bufferMode == BufferMode.UltraLow
        set(value) { bufferMode = if (value) BufferMode.UltraLow else BufferMode.Auto }

    var audioInfo by mutableStateOf("")
    var senderInfo by mutableStateOf("")
    var txLevel by mutableFloatStateOf(0f)
    var rxLevel by mutableFloatStateOf(0f)
    var txKbps by mutableIntStateOf(0)
    var rxKbps by mutableIntStateOf(0)
    var rxPacketLossPct by mutableFloatStateOf(0f)
    var txWaveform by mutableStateOf(FloatArray(32))
    var rxWaveform by mutableStateOf(FloatArray(32))

    @Volatile var senderCommandSink: ((Int) -> Unit)? = null
    @Volatile var lastNetworkScanMs: Long = 0L
    @Volatile var lastUsbScanMs: Long = 0L

    var rxAutoResetVolume by mutableStateOf(false)
    var rxDirectHal by mutableStateOf(false)
    var rxBootStart by mutableStateOf(false)
    var rxBalance by mutableFloatStateOf(0f)
    var rxMono by mutableStateOf(false)

    var hasAudioPerm by mutableStateOf(true)
    var hasNotifPerm by mutableStateOf(true)
    var hasNearbyPerm by mutableStateOf(true)
    var hasBluetoothPerm by mutableStateOf(true)

    var halSummary by mutableStateOf("")
    var halDetails by mutableStateOf("")
    var halSupportsBitPerfect by mutableStateOf(false)

    val savedReceivers = mutableStateListOf<SavedReceiver>()
    val selectedTargets = mutableStateListOf<String>()
    val targetDelays = mutableStateMapOf<String, Int>()
    val targetStatuses = mutableStateMapOf<String, String>()

    val rxSources = mutableStateListOf<RxSourceUi>()
    val rxSourceGains = ConcurrentHashMap<String, Float>()
    val rxSourceMutes = ConcurrentHashMap<String, Boolean>()

    var transport by mutableStateOf(Transport.USB)
    var usb: Boolean
        get() = transport == Transport.USB
        set(value) { transport = if (value) Transport.USB else Transport.NETWORK }
}

fun hasAudioPermission(ctx: Context): Boolean =
    ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

fun hasPostNotificationsPermission(ctx: Context): Boolean =
    Build.VERSION.SDK_INT < 33 ||
        ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

fun hasNearbyOrLocationPermission(ctx: Context): Boolean =
    if (Build.VERSION.SDK_INT >= 33) {
        ctx.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
    } else {
        ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

fun hasBluetoothPermission(ctx: Context): Boolean =
    Build.VERSION.SDK_INT < 31 ||
        ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

fun requiredRuntimePermissions(): List<String> = buildList {
    add(Manifest.permission.RECORD_AUDIO)
    if (Build.VERSION.SDK_INT >= 33) {
        add(Manifest.permission.POST_NOTIFICATIONS)
        add(Manifest.permission.NEARBY_WIFI_DEVICES)
    } else {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
    }
}

fun missingRuntimePermissions(ctx: Context): List<String> =
    requiredRuntimePermissions().filter {
        ctx.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
    }

fun refreshPermissionState(ctx: Context) {
    Bus.hasAudioPerm = hasAudioPermission(ctx)
    Bus.hasNotifPerm = hasPostNotificationsPermission(ctx)
    Bus.hasNearbyPerm = hasNearbyOrLocationPermission(ctx)
    Bus.hasBluetoothPerm = hasBluetoothPermission(ctx)
}

object Prefs {
    private const val NAME = "dacit"
    private const val KEY_TAB = "last_tab"
    private const val KEY_RATE = "sample_rate"
    private const val KEY_BIT_DEPTH = "bit_depth"
    private const val KEY_CODEC = "codec_mode"
    private const val KEY_BITRATE = "codec_bitrate"
    private const val KEY_CAPTURE_MEDIA_ONLY = "capture_media_only"
    private const val KEY_CAPTURE_PKGS = "capture_packages"
    private const val KEY_USE_UDP = "use_udp_wireless"
    private const val KEY_BUF_MODE = "buffer_mode"
    private const val KEY_CUSTOM_BUF_MS = "custom_buffer_ms"
    private const val KEY_MUTE = "mute"
    private const val KEY_MUTE_MODE = "mute_mode"
    private const val KEY_REMAP_TX = "remap_buttons"
    private const val KEY_REMAP_RX = "rx_remap"
    private const val KEY_RX_AUTO_VOL = "rx_auto_reset_vol"
    private const val KEY_RX_DIRECT_HAL = "rx_direct_hal"
    private const val KEY_RX_BOOT_START = "rx_boot_start"
    private const val KEY_RX_BALANCE = "rx_balance"
    private const val KEY_RX_MONO = "rx_mono"
    private const val KEY_TRANSPORT = "transport"
    private const val KEY_HOTSPOT_HOST = "hotspot_host"
    private const val KEY_TARGET = "target"
    private const val KEY_USB_SEL = "usb_sel"
    private const val KEY_BT_ADDR = "bt_addr"
    private const val KEY_BT_NAME = "bt_name"
    private const val KEY_SAVED_RX = "saved_receivers"
    private const val KEY_SEL_TARGETS = "selected_targets"
    private const val KEY_DELAYS = "target_delays"
    private const val KEY_NEVER_ASK = "never_ask_notification"

    @Volatile private var loaded = false

    fun load(ctx: Context, force: Boolean = false) {
        if (!force && loaded) return
        loaded = true
        val p = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        Bus.sampleRate = p.getInt(KEY_RATE, 48000)
        Bus.bitDepth = p.getInt(KEY_BIT_DEPTH, 16)
        Bus.codec = runCatching { CodecMode.valueOf(p.getString(KEY_CODEC, "PCM")!!) }.getOrDefault(CodecMode.PCM)
        Bus.codecBitrate = p.getInt(KEY_BITRATE, 160_000)
        Bus.captureMediaOnly = p.getBoolean(KEY_CAPTURE_MEDIA_ONLY, false)
        Bus.useUdpWireless = p.getBoolean(KEY_USE_UDP, false)
        Bus.capturePackages.clear()
        (p.getString(KEY_CAPTURE_PKGS, "") ?: "")
            .split(",")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .forEach { if (!Bus.capturePackages.contains(it)) Bus.capturePackages.add(it) }
        Bus.bufferMode = runCatching { BufferMode.valueOf(p.getString(KEY_BUF_MODE, "Auto")!!) }.getOrDefault(BufferMode.Auto)
        Bus.customBufferMs = p.getInt(KEY_CUSTOM_BUF_MS, 40).coerceIn(10, 200)
        Bus.mute = p.getBoolean(KEY_MUTE, true)
        Bus.muteMode = runCatching { MuteMode.valueOf(p.getString(KEY_MUTE_MODE, "SessionAndMinVol")!!) }
            .getOrDefault(MuteMode.SessionAndMinVol)
        Bus.remapButtons = p.getBoolean(KEY_REMAP_TX, false)
        Bus.rxRemap = runCatching { RemapMode.valueOf(p.getString(KEY_REMAP_RX, "Off")!!) }.getOrDefault(RemapMode.Off)
        Bus.rxAutoResetVolume = p.getBoolean(KEY_RX_AUTO_VOL, false)
        Bus.rxDirectHal = p.getBoolean(KEY_RX_DIRECT_HAL, false)
        Bus.rxBootStart = p.getBoolean(KEY_RX_BOOT_START, false)
        Bus.rxBalance = p.getFloat(KEY_RX_BALANCE, 0f).coerceIn(-1f, 1f)
        Bus.rxMono = p.getBoolean(KEY_RX_MONO, false)
        val loadedTransport = runCatching { Transport.valueOf(p.getString(KEY_TRANSPORT, "USB")!!) }.getOrDefault(Transport.USB)
        Bus.transport = if (loadedTransport == Transport.DIRECT) Transport.NETWORK else loadedTransport
        Bus.hotspotHost = p.getString(KEY_HOTSPOT_HOST, "") ?: ""
        Bus.target = p.getString(KEY_TARGET, "") ?: ""
        Bus.usbSel = p.getString(KEY_USB_SEL, "") ?: ""
        Bus.btTargetAddress = p.getString(KEY_BT_ADDR, "") ?: ""
        Bus.btTargetName = p.getString(KEY_BT_NAME, "") ?: ""

        Bus.savedReceivers.clear()
        val rawSaved = p.getString(KEY_SAVED_RX, "") ?: ""
        rawSaved.split("\n").filter { it.isNotBlank() }.forEach { line ->
            val parts = line.split("|", limit = 2)
            if (parts.size == 2 && parts[1].isNotBlank()) {
                Bus.savedReceivers.add(SavedReceiver(parts[0], parts[1]))
            }
        }

        Bus.selectedTargets.clear()
        val rawSel = p.getString(KEY_SEL_TARGETS, "") ?: ""
        rawSel.split(",").map { it.trim() }.filter { it.isNotBlank() }.forEach {
            if (!Bus.selectedTargets.contains(it)) Bus.selectedTargets.add(it)
        }

        Bus.targetDelays.clear()
        val rawDelays = p.getString(KEY_DELAYS, "") ?: ""
        rawDelays.split(",").filter { it.contains("=") }.forEach { item ->
            val kv = item.split("=", limit = 2)
            val ms = kv[1].toIntOrNull()
            if (kv[0].isNotBlank() && ms != null) Bus.targetDelays[kv[0]] = ms.coerceIn(0, 200)
        }
    }

    fun save(ctx: Context) {
        val p = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
        p.putInt(KEY_RATE, Bus.sampleRate)
        p.putInt(KEY_BIT_DEPTH, Bus.bitDepth)
        p.putString(KEY_CODEC, Bus.codec.name)
        p.putInt(KEY_BITRATE, Bus.codecBitrate)
        p.putBoolean(KEY_CAPTURE_MEDIA_ONLY, Bus.captureMediaOnly)
        p.putString(KEY_CAPTURE_PKGS, Bus.capturePackages.joinToString(","))
        p.putBoolean(KEY_USE_UDP, Bus.useUdpWireless)
        p.putString(KEY_BUF_MODE, Bus.bufferMode.name)
        p.putInt(KEY_CUSTOM_BUF_MS, Bus.customBufferMs)
        p.putBoolean(KEY_MUTE, Bus.mute)
        p.putString(KEY_MUTE_MODE, Bus.muteMode.name)
        p.putBoolean(KEY_REMAP_TX, Bus.remapButtons)
        p.putString(KEY_REMAP_RX, Bus.rxRemap.name)
        p.putBoolean(KEY_RX_AUTO_VOL, Bus.rxAutoResetVolume)
        p.putBoolean(KEY_RX_DIRECT_HAL, Bus.rxDirectHal)
        p.putBoolean(KEY_RX_BOOT_START, Bus.rxBootStart)
        p.putFloat(KEY_RX_BALANCE, Bus.rxBalance)
        p.putBoolean(KEY_RX_MONO, Bus.rxMono)
        p.putString(KEY_TRANSPORT, Bus.transport.name)
        p.putString(KEY_HOTSPOT_HOST, Bus.hotspotHost)
        p.putString(KEY_TARGET, Bus.target)
        p.putString(KEY_USB_SEL, Bus.usbSel)
        p.putString(KEY_BT_ADDR, Bus.btTargetAddress)
        p.putString(KEY_BT_NAME, Bus.btTargetName)
        p.putString(KEY_SAVED_RX, Bus.savedReceivers.joinToString("\n") {
            "${it.name.replace("|", " ").replace("\n", " ")}|${it.host}"
        })
        p.putString(KEY_SEL_TARGETS, Bus.selectedTargets.joinToString(","))
        p.putString(KEY_DELAYS, Bus.targetDelays.entries.joinToString(",") { "${it.key}=${it.value}" })
        p.apply()
    }

    fun saveReceiver(ctx: Context, name: String, host: String) {
        val cleanHost = host.trim()
        if (cleanHost.isBlank()) return
        val cleanName = name.trim().ifBlank { cleanHost }
        val existingIdx = Bus.savedReceivers.indexOfFirst { it.host == cleanHost }
        if (existingIdx >= 0) {
            Bus.savedReceivers[existingIdx] = SavedReceiver(cleanName, cleanHost)
        } else {
            Bus.savedReceivers.add(SavedReceiver(cleanName, cleanHost))
        }
        save(ctx)
    }

    fun removeSavedReceiver(ctx: Context, host: String) {
        Bus.savedReceivers.removeAll { it.host == host }
        Bus.selectedTargets.removeAll { it == host }
        save(ctx)
    }

    fun isBootStartEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getBoolean(KEY_RX_BOOT_START, false)

    fun savedTab(ctx: Context): Int = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getInt(KEY_TAB, 0)
    fun saveTab(ctx: Context, i: Int) { ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putInt(KEY_TAB, i).apply() }
    fun neverAsk(ctx: Context): Boolean = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getBoolean(KEY_NEVER_ASK, false)
    fun setNeverAsk(ctx: Context) { ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_NEVER_ASK, true).apply() }
}

private fun appLogFile(ctx: Context): File? =
    ctx.getExternalFilesDir(null)?.let { File(it, "DACIt-crash.txt") }
        ?: File(ctx.filesDir, "DACIt-crash.txt")

private fun appendLogEntry(ctx: Context, entry: String) {
    try {
        val f = appLogFile(ctx) ?: return
        if (f.exists() && f.length() > 128_000) {
            val tail = f.readText().takeLast(48_000)
            f.writeText(tail)
        }
        f.appendText(entry)
    } catch (_: Throwable) {}
    try {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "DACIt")
        if (!dir.exists()) dir.mkdirs()
        File(dir, "DACIt-crash.txt").appendText(entry)
    } catch (_: Throwable) {}
}

fun logEvent(ctx: Context, msg: String) {
    val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
    appendLogEntry(ctx, "[$ts] $msg\n")
}

fun logCrash(ctx: Context, t: Throwable) {
    if (t is InterruptedException) return
    val sw = StringWriter()
    t.printStackTrace(PrintWriter(sw))
    val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
    appendLogEntry(ctx, "\n=== $ts ===\n${Thread.currentThread().name}\n$sw\n")
}

fun readLogs(ctx: Context): String {
    return try {
        val f = appLogFile(ctx)
        if (f != null && f.exists()) f.readText().trim().ifEmpty { "No crash or diagnostic entries yet." }
        else "No crash or diagnostic entries yet."
    } catch (_: Throwable) {
        "Unable to read diagnostic log."
    }
}

fun clearLogs(ctx: Context) {
    try { appLogFile(ctx)?.writeText("") } catch (_: Throwable) {}
}

fun Service.goForeground(type: Int, text: String) {
    getSystemService(NotificationManager::class.java)
        .createNotificationChannel(NotificationChannel("dac", "DACIt", NotificationManager.IMPORTANCE_LOW))
    val n = Notification.Builder(this, "dac").setContentTitle("DACIt").setContentText(text)
        .setSmallIcon(android.R.drawable.ic_media_play)
        .setOnlyAlertOnce(true)
        .build()
    startForeground(1, n, type)
}

fun networkFor(ctx: Context, host: String?, wifiFallback: Boolean = true): android.net.Network? {
    val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
    val addr = try { java.net.InetAddress.getByName(host ?: return null) } catch (_: Exception) { return null }
    @Suppress("DEPRECATION") val all = cm.allNetworks
    return all.firstOrNull { n -> cm.getLinkProperties(n)?.routes?.any { it.matches(addr) && !it.isDefaultRoute } == true }
        ?: if (wifiFallback) all.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true } else null
}

fun formatRateKHz(rate: Int): String =
    if (rate % 1000 == 0) "${rate / 1000} kHz" else "${rate / 1000.0} kHz"

inline fun <reified T : Parcelable> Intent.parcelableExtra(key: String): T? =
    if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(key, T::class.java)
    else @Suppress("DEPRECATION") getParcelableExtra(key)
