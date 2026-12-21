package dev.dapdac

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import androidx.compose.runtime.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentHashMap

const val PORT = 7345
const val DISCO_PORT = 7346
const val CMD_PORT = 7347
const val MIC_PORT = 7348
const val MAGIC = 0x44414331
const val MAGIC_FRAMED = 0x44414332
const val MAGIC_UDP = 0x44414333
const val MAGIC_UDP_FRAG = 0x44414334
const val UDP_FLAG_CODEC_CONFIG = 0x01
const val UDP_FLAG_KEYFRAME = 0x02
const val PKT_AUDIO = 1
const val PKT_CMD = 2

const val ENC_PCM_16 = 1
const val ENC_PCM_24 = 2
const val ENC_PCM_FLOAT = 3
const val ENC_OPUS = 4
const val ENC_AAC = 5
const val ENC_FLAC = 6
const val ENC_DOP_64 = 7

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
const val CMD_SEEK_FWD = 0x0F
const val CMD_SEEK_BACK = 0x10
const val CMD_SEEK_END = 0x11

fun encodeSeekStepCmd(forward: Boolean, stepSec: Int): Int {
    val clamped = stepSec.coerceIn(1, 60)
    return (if (forward) 0x20 else 0x60) + clamped
}

fun decodeSeekStepCmd(cmd: Int): Pair<Boolean, Int>? = when (cmd) {
    in 0x21..0x5C -> true to (cmd - 0x20)
    in 0x61..0x9C -> false to (cmd - 0x60)
    else -> null
}

fun isSeekCmd(cmd: Int): Boolean =
    cmd == CMD_SEEK_FWD || cmd == CMD_SEEK_BACK || cmd == CMD_SEEK_END || decodeSeekStepCmd(cmd) != null

enum class Transport { USB, NETWORK, DIRECT, HOTSPOT, BLUETOOTH }
enum class RemapMode { Off, MediaOnly, All }
enum class CodecMode { PCM, FLAC, OPUS, AAC }
enum class MuteMode { SessionAndMinVol, SessionOnly, StrictZeroSessionOnly, StrictZero }
enum class BufferMode { Auto, UltraLow, Custom }
enum class SeekProtocol { Auto, SeekTo, TransportFF, MediaKey }
enum class EqMode { GEQ_32, PEQ }
enum class StreamSourceMode { SystemAudio, LocalPlayer, UsbPcBridge, Microphone }
enum class RepeatMode { Off, All, One }
enum class VolumeControlMode { AUTO, HARDWARE, SOFTWARE }
enum class ReplayGainMode { Off, Track, Album, Smart }
enum class LocalOutputTarget { Receiver, ThisDevice }
enum class UsbEngineMode { Auto, AndroidHal, UacControl }

fun perceptualVolumeGain(pct: Int): Float {
    val clamped = pct.coerceIn(0, 100)
    if (clamped >= 100) return 1f
    if (clamped <= 0) return 0f
    return Math.pow(clamped / 100.0, 2.2).toFloat().coerceIn(0f, 1f)
}

data class PeqFilterSpec(
    val enabled: Boolean = true,
    val type: String = "PK", // PK, LSC, HSC
    val fcHz: Float = 1000f,
    val gainDb: Float = 0f,
    val q: Float = 1.41f
)

data class DacDspProfile(
    val eqEnabled: Boolean = false,
    val eqMode: EqMode = EqMode.PEQ,
    val preampDb: Float = 0f,
    val autoHeadroom: Boolean = true,
    val crossfeedPct: Float = 0f,
    val geqBandsDb: List<Float> = List(32) { 0f },
    val peqName: String = "Flat",
    val peqFilters: List<PeqFilterSpec> = emptyList()
)

data class PresetProfile(
    val id: String,
    val name: String,
    val transport: Transport,
    val codec: CodecMode,
    val sampleRate: Int,
    val bitDepth: Int,
    val codecBitrate: Int,
    val useUdpWireless: Boolean,
    val target: String,
    val selectedTargets: List<String>,
    val hotspotHost: String,
    val btAddress: String,
    val btName: String,
    val mute: Boolean,
    val muteMode: MuteMode,
    val sourceMode: StreamSourceMode
)

data class CalibrationStat(
    val host: String,
    val rttMs: Float,
    val jitterMs: Float,
    val recommendedDelayMs: Int,
    val driftPpm: Float
)

data class OutputDeviceOption(
    val key: String,
    val label: String,
    val typeLabel: String,
    val isUsbDac: Boolean,
    val supportsBitPerfect: Boolean
)

data class SavedReceiver(val name: String, val host: String)
data class RxSourceUi(
    val id: String,
    val label: String,
    val formatLabel: String,
    val gain: Float = 1f,
    val muted: Boolean = false,
    val level: Float = 0f
)

data class PeerCapabilityInfo(
    val name: String,
    val host: String,
    val os: String = "Android",
    val maxSampleRateHz: Int = 192000,
    val supportedRates: List<Int> = listOf(44100, 48000, 88200, 96000, 176400, 192000),
    val supportsBitPerfect: Boolean = false,
    val supportsUac: Boolean = false,
    val supportsDop: Boolean = false,
    val transportHint: String = "TCP",
    val viaMdns: Boolean = false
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
    var rxJitterMs by mutableFloatStateOf(0f)
    var rxTargetBufferMs by mutableIntStateOf(0)
    var rxRttMs by mutableFloatStateOf(0f)
    var rxReorderedCount by mutableIntStateOf(0)
    var rxConcealedFrames by mutableIntStateOf(0)
    var rxFragDropCount by mutableIntStateOf(0)
    var txWaveform by mutableStateOf(FloatArray(32))
    var rxWaveform by mutableStateOf(FloatArray(32))

    @Volatile var senderCommandSink: ((Int) -> Unit)? = null
    @Volatile var senderExtSink: ((ByteArray) -> Unit)? = null
    @Volatile var lastNetworkScanMs: Long = 0L
    @Volatile var lastUsbScanMs: Long = 0L

    var rxAutoResetVolume by mutableStateOf(false)
    var rxVolumeLockEnabled by mutableStateOf(true)
    var rxVolumeCapPct by mutableIntStateOf(65)
    var rxPlugDefaultVolEnabled by mutableStateOf(false)
    var rxPlugDefaultVolPct by mutableIntStateOf(15)
    var rxPlugVolMode by mutableStateOf(VolumeControlMode.AUTO)
    var rxSoftwareVolumePct by mutableIntStateOf(100)
    var rxHardwareVolumeFixed by mutableStateOf(false)
    var rxVolumeGuardNote by mutableStateOf("")
    var rxDirectHal by mutableStateOf(false)
    var rxVendorDirectHal by mutableStateOf(false)
    var rxBootStart by mutableStateOf(false)
    var rxBalance by mutableFloatStateOf(0f)
    var rxMono by mutableStateOf(false)

    var seekExponential by mutableStateOf(false)
    var seekStepSec by mutableIntStateOf(5)
    var seekRepeatMs by mutableIntStateOf(500)
    var seekProtocol by mutableStateOf(SeekProtocol.Auto)

    var rxUsbDacAutoRoute by mutableStateOf(true)
    var rxOutputDeviceKey by mutableStateOf("auto")
    var rxUsbDacPauseOnUnplug by mutableStateOf(false)
    val rxOutputDevices = mutableStateListOf<OutputDeviceOption>()
    var rxActiveOutputLabel by mutableStateOf("")
    var rxActiveOutputKey by mutableStateOf("")
    var rxActiveBitPerfect by mutableStateOf(false)

    var rxDspEnabled by mutableStateOf(false)
    var rxDspBypassTemp by mutableStateOf(false)
    var rxEqMode by mutableStateOf(EqMode.PEQ)
    var rxPreampDb by mutableFloatStateOf(0f)
    var rxAutoHeadroom by mutableStateOf(true)
    var rxCrossfeedPct by mutableFloatStateOf(0f)
    val rxGeqBandsDb = mutableStateListOf<Float>().apply { repeat(32) { add(0f) } }
    val rxPeqFilters = mutableStateListOf<PeqFilterSpec>()
    var rxPeqProfileName by mutableStateOf("Flat")
    var rxAutoDacProfile by mutableStateOf(true)
    @Volatile var rxDspVersion: Int = 0

    var rxSleepTimerMinutes by mutableIntStateOf(0)
    var rxSleepDeadlineMs by mutableLongStateOf(0L)
    var rxIdleStopMinutes by mutableIntStateOf(0)
    var rxTestToneChannel by mutableIntStateOf(0) // 0=off, 1=L, 2=R

    var localPlayerAutoRate by mutableStateOf(true)
    var localPlayerFixedFallback by mutableStateOf(true)
    var localPlayerReplayGainMode by mutableStateOf(ReplayGainMode.Off)
    var localPlayerReplayGain: Boolean
        get() = localPlayerReplayGainMode != ReplayGainMode.Off
        set(value) {
            localPlayerReplayGainMode = if (value) {
                if (localPlayerReplayGainMode == ReplayGainMode.Off) ReplayGainMode.Track else localPlayerReplayGainMode
            } else {
                ReplayGainMode.Off
            }
        }
    var localPlayerReplayGainPreampDb by mutableFloatStateOf(0f)
    var localPlayerTrackGainDb by mutableStateOf<Float?>(null)
    var localPlayerAlbumGainDb by mutableStateOf<Float?>(null)
    var localPlayerSourceIsDsd by mutableStateOf(false)
    var localPlayerDsdMode by mutableStateOf("")
    var localOutputTarget by mutableStateOf(LocalOutputTarget.Receiver)

    var receiverMaxSampleRateHz by mutableIntStateOf(192000)
    val receiverSupportedRates = mutableStateListOf<Int>().apply {
        addAll(listOf(44100, 48000, 88200, 96000, 176400, 192000))
    }
    var senderAutoMatchRate by mutableStateOf(false)
    var rxUacEngineMode by mutableStateOf(UsbEngineMode.Auto)
    var rxUacStatus by mutableStateOf("")
    var rxUacDeviceSummary by mutableStateOf("")
    var rxUacHwVolumeSupported by mutableStateOf(false)
    var txRestoreVolumeOnStop by mutableStateOf(false)
    var mdnsEnabled by mutableStateOf(true)
    val foundPeerInfo = mutableStateMapOf<String, PeerCapabilityInfo>()
    var p2pGroupIp by mutableStateOf("")
    var p2pInterfaceName by mutableStateOf("")
    var p2pStatus by mutableStateOf("Idle")
    val libraryFolderUris = mutableStateListOf<String>()
    var libraryTrackCount by mutableIntStateOf(0)
    var usbPcBridgeConnected by mutableStateOf(false)
    var usbPcBridgeStatus by mutableStateOf("")

    // Microphone uplink & AudioRelay/RustyRelay-style Duplex + ADB USB Tunnel state
    var micUplinkOn by mutableStateOf(false)
    var micMuted by mutableStateOf(false)
    var micStatus by mutableStateOf("Off")
    var micGainPct by mutableIntStateOf(100)
    var micMono by mutableStateOf(true)
    var micNoiseSuppress by mutableStateOf(true)
    var micAgc by mutableStateOf(true)
    var micEchoCancel by mutableStateOf(true)
    var micUseVoiceSource by mutableStateOf(true)
    var micUsePort7348 by mutableStateOf(true)
    var micCodec by mutableStateOf(CodecMode.OPUS)
    var micBitrate by mutableIntStateOf(64_000)
    var micUseUdp by mutableStateOf(true)
    var micTargetHost by mutableStateOf("")
    var duplexActive by mutableStateOf(false)
    var adbTunnelEnabled by mutableStateOf(false)

    var autoReconnectStartup by mutableStateOf(false)
    var streamSourceMode by mutableStateOf(StreamSourceMode.SystemAudio)
    val presets = mutableStateListOf<PresetProfile>()
    var activePresetId by mutableStateOf("")
    var pinnedTilePresetId by mutableStateOf("")
    val calibrationStats = mutableStateListOf<CalibrationStat>()
    var isCalibrating by mutableStateOf(false)
    var rxDriftPpm by mutableFloatStateOf(0f)

    var rxUsbConnected by mutableStateOf(false)
    var rxNetClients by mutableIntStateOf(0)
    var rxHotspotConnected by mutableStateOf(false)
    var rxBtConnected by mutableStateOf(false)
    var txConnectedTransport by mutableStateOf<Transport?>(null)
    var txConnectedDetail by mutableStateOf("")
    var btAdapterEnabled by mutableStateOf(false)
    var wantRxOn by mutableStateOf(false)
    var wantBtOn by mutableStateOf(false)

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
    private const val KEY_SEEK_EXP = "seek_exponential"
    private const val KEY_SEEK_STEP = "seek_step_sec"
    private const val KEY_SEEK_REPEAT = "seek_repeat_ms"
    private const val KEY_SEEK_PROTO = "seek_protocol"
    private const val KEY_RX_USB_AUTO = "rx_usb_dac_auto"
    private const val KEY_RX_OUT_KEY = "rx_output_device_key"
    private const val KEY_RX_USB_PAUSE = "rx_usb_dac_pause_unplug"
    private const val KEY_WANT_RX = "want_rx_on"
    private const val KEY_WANT_BT = "want_bt_on"
    private const val KEY_AUTO_RECONNECT = "auto_reconnect_startup"
    private const val KEY_SOURCE_MODE = "stream_source_mode"
    private const val KEY_DSP_ENABLED = "rx_dsp_enabled"
    private const val KEY_EQ_MODE = "rx_eq_mode"
    private const val KEY_PREAMP_DB = "rx_preamp_db"
    private const val KEY_AUTO_HEADROOM = "rx_auto_headroom"
    private const val KEY_CROSSFEED_PCT = "rx_crossfeed_pct"
    private const val KEY_GEQ_BANDS = "rx_geq_bands"
    private const val KEY_PEQ_NAME = "rx_peq_name"
    private const val KEY_PEQ_FILTERS = "rx_peq_filters"
    private const val KEY_AUTO_DAC_PROFILE = "rx_auto_dac_profile"
    private const val KEY_DAC_PROFILES = "dac_dsp_profiles"
    private const val KEY_PRESETS = "preset_profiles"
    private const val KEY_ACTIVE_PRESET = "active_preset_id"
    private const val KEY_PINNED_TILE_PRESET = "pinned_tile_preset"
    private const val KEY_PLAYER_QUEUE = "player_queue_uris"
    private const val KEY_PLAYER_REPEAT = "player_repeat"
    private const val KEY_PLAYER_SHUFFLE = "player_shuffle"
    private const val KEY_RX_VENDOR_DIRECT = "rx_vendor_direct_hal"
    private const val KEY_RX_IDLE_STOP = "rx_idle_stop_min"
    private const val KEY_LP_AUTO_RATE = "lp_auto_rate"
    private const val KEY_LP_FIXED_FALLBACK = "lp_fixed_fallback"
    private const val KEY_LP_REPLAY_GAIN = "lp_replay_gain"
    private const val KEY_LP_RG_PREAMP = "lp_rg_preamp_db"
    private const val KEY_RX_VOL_LOCK = "rx_vol_lock_enabled"
    private const val KEY_RX_VOL_CAP = "rx_vol_cap_pct"
    private const val KEY_RX_PLUG_DEF_EN = "rx_plug_def_vol_enabled"
    private const val KEY_RX_PLUG_DEF_PCT = "rx_plug_def_vol_pct"
    private const val KEY_RX_PLUG_VOL_MODE = "rx_plug_vol_mode"
    private const val KEY_RX_SW_VOL_PCT = "rx_sw_vol_pct"
    private const val KEY_SENDER_AUTO_MATCH = "sender_auto_match_rate"
    private const val KEY_RX_UAC_ENGINE = "rx_uac_engine_mode"
    private const val KEY_TX_RESTORE_VOL = "tx_restore_vol_on_stop"
    private const val KEY_LOCAL_OUT_TARGET = "local_output_target"
    private const val KEY_LP_RG_MODE = "lp_replay_gain_mode"
    private const val KEY_MDNS_ENABLED = "mdns_enabled"
    private const val KEY_LIB_FOLDERS = "library_folder_uris"
    private const val KEY_MIC_GAIN = "mic_gain_pct"
    private const val KEY_MIC_MONO = "mic_mono"
    private const val KEY_MIC_NS = "mic_ns"
    private const val KEY_MIC_AGC = "mic_agc"
    private const val KEY_MIC_AEC = "mic_aec"
    private const val KEY_MIC_VOICE_SRC = "mic_voice_src"
    private const val KEY_MIC_PORT_7348 = "mic_port_7348"
    private const val KEY_MIC_CODEC = "mic_codec"
    private const val KEY_MIC_BITRATE = "mic_bitrate"
    private const val KEY_MIC_UDP = "mic_use_udp"
    private const val KEY_MIC_TARGET = "mic_target_host"
    private const val KEY_ADB_TUNNEL = "adb_tunnel_enabled"

    @Volatile private var loaded = false
    private val saveHandler = Handler(Looper.getMainLooper())
    private var pendingSaveRunnable: Runnable? = null

    fun scheduleSave(ctx: Context, delayMs: Long = 300L) {
        val appCtx = ctx.applicationContext
        pendingSaveRunnable?.let { saveHandler.removeCallbacks(it) }
        val r = Runnable { save(appCtx) }
        pendingSaveRunnable = r
        saveHandler.postDelayed(r, delayMs)
    }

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
        Bus.transport = loadedTransport
        Bus.hotspotHost = p.getString(KEY_HOTSPOT_HOST, "") ?: ""
        Bus.target = p.getString(KEY_TARGET, "") ?: ""
        Bus.usbSel = p.getString(KEY_USB_SEL, "") ?: ""
        Bus.btTargetAddress = p.getString(KEY_BT_ADDR, "") ?: ""
        Bus.btTargetName = p.getString(KEY_BT_NAME, "") ?: ""

        Bus.savedReceivers.clear()
        (p.getString(KEY_SAVED_RX, "") ?: "").split("\n").filter { it.isNotBlank() }.forEach { line ->
            val parts = line.split("|", limit = 2)
            if (parts.size == 2 && parts[1].isNotBlank()) {
                Bus.savedReceivers.add(SavedReceiver(parts[0], parts[1]))
            }
        }

        Bus.selectedTargets.clear()
        (p.getString(KEY_SEL_TARGETS, "") ?: "").split(",").map { it.trim() }.filter { it.isNotBlank() }.forEach {
            if (!Bus.selectedTargets.contains(it)) Bus.selectedTargets.add(it)
        }

        Bus.targetDelays.clear()
        (p.getString(KEY_DELAYS, "") ?: "").split(",").filter { it.contains("=") }.forEach { item ->
            val kv = item.split("=", limit = 2)
            val ms = kv[1].toIntOrNull()
            if (kv[0].isNotBlank() && ms != null) Bus.targetDelays[kv[0]] = ms.coerceIn(0, 200)
        }

        Bus.seekExponential = p.getBoolean(KEY_SEEK_EXP, false)
        Bus.seekStepSec = p.getInt(KEY_SEEK_STEP, 5).coerceIn(1, 30)
        Bus.seekRepeatMs = p.getInt(KEY_SEEK_REPEAT, 500).coerceIn(50, 1500)
        Bus.seekProtocol = runCatching { SeekProtocol.valueOf(p.getString(KEY_SEEK_PROTO, "Auto")!!) }
            .getOrDefault(SeekProtocol.Auto)
        Bus.rxUsbDacAutoRoute = p.getBoolean(KEY_RX_USB_AUTO, true)
        Bus.rxOutputDeviceKey = p.getString(KEY_RX_OUT_KEY, "auto") ?: "auto"
        Bus.rxUsbDacPauseOnUnplug = p.getBoolean(KEY_RX_USB_PAUSE, false)
        Bus.wantRxOn = p.getBoolean(KEY_WANT_RX, false)
        Bus.wantBtOn = p.getBoolean(KEY_WANT_BT, false)
        Bus.autoReconnectStartup = p.getBoolean(KEY_AUTO_RECONNECT, false)
        Bus.streamSourceMode = runCatching {
            StreamSourceMode.valueOf(p.getString(KEY_SOURCE_MODE, "SystemAudio")!!)
        }.getOrDefault(StreamSourceMode.SystemAudio)

        Bus.rxDspEnabled = p.getBoolean(KEY_DSP_ENABLED, false)
        Bus.rxEqMode = runCatching { EqMode.valueOf(p.getString(KEY_EQ_MODE, "PEQ")!!) }.getOrDefault(EqMode.PEQ)
        Bus.rxPreampDb = p.getFloat(KEY_PREAMP_DB, 0f).coerceIn(-18f, 6f)
        Bus.rxAutoHeadroom = p.getBoolean(KEY_AUTO_HEADROOM, true)
        Bus.rxCrossfeedPct = p.getFloat(KEY_CROSSFEED_PCT, 0f).coerceIn(0f, 100f)
        val geqRaw = (p.getString(KEY_GEQ_BANDS, "") ?: "").split(",").mapNotNull { it.toFloatOrNull() }
        for (i in 0 until 32) {
            Bus.rxGeqBandsDb[i] = geqRaw.getOrElse(i) { 0f }.coerceIn(-12f, 12f)
        }
        Bus.rxPeqProfileName = p.getString(KEY_PEQ_NAME, "Flat") ?: "Flat"
        Bus.rxPeqFilters.clear()
        Bus.rxPeqFilters.addAll(decodePeqFiltersJson(p.getString(KEY_PEQ_FILTERS, "") ?: ""))
        Bus.rxAutoDacProfile = p.getBoolean(KEY_AUTO_DAC_PROFILE, true)
        Bus.rxDspVersion++

        Bus.presets.clear()
        Bus.presets.addAll(decodePresetsJson(p.getString(KEY_PRESETS, "") ?: ""))
        Bus.activePresetId = p.getString(KEY_ACTIVE_PRESET, "") ?: ""
        Bus.pinnedTilePresetId = p.getString(KEY_PINNED_TILE_PRESET, "") ?: ""
        Bus.rxVendorDirectHal = p.getBoolean(KEY_RX_VENDOR_DIRECT, false)
        Bus.rxIdleStopMinutes = p.getInt(KEY_RX_IDLE_STOP, 0).coerceIn(0, 120)
        Bus.localPlayerAutoRate = p.getBoolean(KEY_LP_AUTO_RATE, true)
        Bus.localPlayerFixedFallback = p.getBoolean(KEY_LP_FIXED_FALLBACK, true)
        val legacyRg = p.getBoolean(KEY_LP_REPLAY_GAIN, false)
        Bus.localPlayerReplayGainMode = runCatching {
            ReplayGainMode.valueOf(p.getString(KEY_LP_RG_MODE, if (legacyRg) "Track" else "Off")!!)
        }.getOrDefault(if (legacyRg) ReplayGainMode.Track else ReplayGainMode.Off)
        Bus.localPlayerReplayGainPreampDb = p.getFloat(KEY_LP_RG_PREAMP, 0f).coerceIn(-12f, 12f)
        Bus.rxVolumeLockEnabled = p.getBoolean(KEY_RX_VOL_LOCK, true)
        Bus.rxVolumeCapPct = p.getInt(KEY_RX_VOL_CAP, 65).coerceIn(10, 100)
        Bus.rxPlugDefaultVolEnabled = p.getBoolean(KEY_RX_PLUG_DEF_EN, Bus.rxAutoResetVolume)
        Bus.rxPlugDefaultVolPct = p.getInt(KEY_RX_PLUG_DEF_PCT, if (Bus.rxAutoResetVolume) 10 else 15).coerceIn(1, 100)
        Bus.rxPlugVolMode = runCatching {
            VolumeControlMode.valueOf(p.getString(KEY_RX_PLUG_VOL_MODE, "AUTO")!!)
        }.getOrDefault(VolumeControlMode.AUTO)
        Bus.rxSoftwareVolumePct = p.getInt(KEY_RX_SW_VOL_PCT, 100).coerceIn(0, 100)
        Bus.senderAutoMatchRate = p.getBoolean(KEY_SENDER_AUTO_MATCH, false)
        Bus.rxUacEngineMode = runCatching {
            UsbEngineMode.valueOf(p.getString(KEY_RX_UAC_ENGINE, "Auto")!!)
        }.getOrDefault(UsbEngineMode.Auto)
        Bus.txRestoreVolumeOnStop = p.getBoolean(KEY_TX_RESTORE_VOL, false)
        Bus.localOutputTarget = runCatching {
            LocalOutputTarget.valueOf(p.getString(KEY_LOCAL_OUT_TARGET, "Receiver")!!)
        }.getOrDefault(LocalOutputTarget.Receiver)
        Bus.mdnsEnabled = p.getBoolean(KEY_MDNS_ENABLED, true)
        Bus.libraryFolderUris.clear()
        (p.getString(KEY_LIB_FOLDERS, "") ?: "").split("\n").map { it.trim() }.filter { it.isNotBlank() }.forEach {
            if (!Bus.libraryFolderUris.contains(it)) Bus.libraryFolderUris.add(it)
        }
        Bus.micGainPct = p.getInt(KEY_MIC_GAIN, 100).coerceIn(0, 200)
        Bus.micMono = p.getBoolean(KEY_MIC_MONO, true)
        Bus.micNoiseSuppress = p.getBoolean(KEY_MIC_NS, true)
        Bus.micAgc = p.getBoolean(KEY_MIC_AGC, true)
        Bus.micEchoCancel = p.getBoolean(KEY_MIC_AEC, true)
        Bus.micUseVoiceSource = p.getBoolean(KEY_MIC_VOICE_SRC, true)
        Bus.micUsePort7348 = p.getBoolean(KEY_MIC_PORT_7348, true)
        Bus.micCodec = runCatching { CodecMode.valueOf(p.getString(KEY_MIC_CODEC, "OPUS")!!) }.getOrDefault(CodecMode.OPUS)
        Bus.micBitrate = p.getInt(KEY_MIC_BITRATE, 64_000).coerceIn(24_000, 256_000)
        Bus.micUseUdp = p.getBoolean(KEY_MIC_UDP, true)
        Bus.micTargetHost = p.getString(KEY_MIC_TARGET, "") ?: ""
        Bus.adbTunnelEnabled = p.getBoolean(KEY_ADB_TUNNEL, false)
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
        p.putBoolean(KEY_SEEK_EXP, Bus.seekExponential)
        p.putInt(KEY_SEEK_STEP, Bus.seekStepSec)
        p.putInt(KEY_SEEK_REPEAT, Bus.seekRepeatMs)
        p.putString(KEY_SEEK_PROTO, Bus.seekProtocol.name)
        p.putBoolean(KEY_RX_USB_AUTO, Bus.rxUsbDacAutoRoute)
        p.putString(KEY_RX_OUT_KEY, Bus.rxOutputDeviceKey)
        p.putBoolean(KEY_RX_USB_PAUSE, Bus.rxUsbDacPauseOnUnplug)
        p.putBoolean(KEY_WANT_RX, Bus.wantRxOn)
        p.putBoolean(KEY_WANT_BT, Bus.wantBtOn)
        p.putBoolean(KEY_AUTO_RECONNECT, Bus.autoReconnectStartup)
        p.putString(KEY_SOURCE_MODE, Bus.streamSourceMode.name)
        p.putBoolean(KEY_DSP_ENABLED, Bus.rxDspEnabled)
        p.putString(KEY_EQ_MODE, Bus.rxEqMode.name)
        p.putFloat(KEY_PREAMP_DB, Bus.rxPreampDb)
        p.putBoolean(KEY_AUTO_HEADROOM, Bus.rxAutoHeadroom)
        p.putFloat(KEY_CROSSFEED_PCT, Bus.rxCrossfeedPct)
        p.putString(KEY_GEQ_BANDS, Bus.rxGeqBandsDb.joinToString(",") { "%.2f".format(Locale.US, it) })
        p.putString(KEY_PEQ_NAME, Bus.rxPeqProfileName)
        p.putString(KEY_PEQ_FILTERS, encodePeqFiltersJson(Bus.rxPeqFilters))
        p.putBoolean(KEY_AUTO_DAC_PROFILE, Bus.rxAutoDacProfile)
        p.putString(KEY_PRESETS, encodePresetsJson(Bus.presets))
        p.putString(KEY_ACTIVE_PRESET, Bus.activePresetId)
        p.putString(KEY_PINNED_TILE_PRESET, Bus.pinnedTilePresetId)
        p.putBoolean(KEY_RX_VENDOR_DIRECT, Bus.rxVendorDirectHal)
        p.putInt(KEY_RX_IDLE_STOP, Bus.rxIdleStopMinutes)
        p.putBoolean(KEY_LP_AUTO_RATE, Bus.localPlayerAutoRate)
        p.putBoolean(KEY_LP_FIXED_FALLBACK, Bus.localPlayerFixedFallback)
        p.putBoolean(KEY_LP_REPLAY_GAIN, Bus.localPlayerReplayGain)
        p.putString(KEY_LP_RG_MODE, Bus.localPlayerReplayGainMode.name)
        p.putFloat(KEY_LP_RG_PREAMP, Bus.localPlayerReplayGainPreampDb)
        p.putBoolean(KEY_RX_VOL_LOCK, Bus.rxVolumeLockEnabled)
        p.putInt(KEY_RX_VOL_CAP, Bus.rxVolumeCapPct)
        p.putBoolean(KEY_RX_PLUG_DEF_EN, Bus.rxPlugDefaultVolEnabled)
        p.putInt(KEY_RX_PLUG_DEF_PCT, Bus.rxPlugDefaultVolPct)
        p.putString(KEY_RX_PLUG_VOL_MODE, Bus.rxPlugVolMode.name)
        p.putInt(KEY_RX_SW_VOL_PCT, Bus.rxSoftwareVolumePct)
        p.putBoolean(KEY_SENDER_AUTO_MATCH, Bus.senderAutoMatchRate)
        p.putString(KEY_RX_UAC_ENGINE, Bus.rxUacEngineMode.name)
        p.putBoolean(KEY_TX_RESTORE_VOL, Bus.txRestoreVolumeOnStop)
        p.putString(KEY_LOCAL_OUT_TARGET, Bus.localOutputTarget.name)
        p.putBoolean(KEY_MDNS_ENABLED, Bus.mdnsEnabled)
        p.putString(KEY_LIB_FOLDERS, Bus.libraryFolderUris.joinToString("\n"))
        p.putInt(KEY_MIC_GAIN, Bus.micGainPct)
        p.putBoolean(KEY_MIC_MONO, Bus.micMono)
        p.putBoolean(KEY_MIC_NS, Bus.micNoiseSuppress)
        p.putBoolean(KEY_MIC_AGC, Bus.micAgc)
        p.putBoolean(KEY_MIC_AEC, Bus.micEchoCancel)
        p.putBoolean(KEY_MIC_VOICE_SRC, Bus.micUseVoiceSource)
        p.putBoolean(KEY_MIC_PORT_7348, Bus.micUsePort7348)
        p.putString(KEY_MIC_CODEC, Bus.micCodec.name)
        p.putInt(KEY_MIC_BITRATE, Bus.micBitrate)
        p.putBoolean(KEY_MIC_UDP, Bus.micUseUdp)
        p.putString(KEY_MIC_TARGET, Bus.micTargetHost)
        p.putBoolean(KEY_ADB_TUNNEL, Bus.adbTunnelEnabled)
        p.apply()
    }

    fun saveDacProfile(ctx: Context, deviceKey: String, profile: DacDspProfile) {
        if (deviceKey.isBlank()) return
        val p = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        val root = runCatching { JSONObject(p.getString(KEY_DAC_PROFILES, "{}") ?: "{}") }.getOrDefault(JSONObject())
        val obj = JSONObject().apply {
            put("en", profile.eqEnabled)
            put("mode", profile.eqMode.name)
            put("pre", profile.preampDb.toDouble())
            put("ah", profile.autoHeadroom)
            put("cf", profile.crossfeedPct.toDouble())
            put("geq", JSONArray(profile.geqBandsDb))
            put("name", profile.peqName)
            put("peq", JSONArray(encodePeqFiltersJson(profile.peqFilters)))
        }
        root.put(deviceKey, obj)
        p.edit().putString(KEY_DAC_PROFILES, root.toString()).apply()
    }

    fun loadDacProfile(ctx: Context, deviceKey: String): DacDspProfile? {
        if (deviceKey.isBlank()) return null
        val p = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        val root = runCatching { JSONObject(p.getString(KEY_DAC_PROFILES, "{}") ?: "{}") }.getOrNull() ?: return null
        val obj = root.optJSONObject(deviceKey) ?: return null
        val geqArr = obj.optJSONArray("geq")
        val geq = List(32) { idx ->
            (geqArr?.optDouble(idx, 0.0) ?: 0.0).toFloat().coerceIn(-12f, 12f)
        }
        val peqArrStr = obj.optJSONArray("peq")?.toString() ?: "[]"
        return DacDspProfile(
            eqEnabled = obj.optBoolean("en", false),
            eqMode = runCatching { EqMode.valueOf(obj.optString("mode", "PEQ")) }.getOrDefault(EqMode.PEQ),
            preampDb = obj.optDouble("pre", 0.0).toFloat().coerceIn(-18f, 6f),
            autoHeadroom = obj.optBoolean("ah", true),
            crossfeedPct = obj.optDouble("cf", 0.0).toFloat().coerceIn(0f, 100f),
            geqBandsDb = geq,
            peqName = obj.optString("name", "Flat"),
            peqFilters = decodePeqFiltersJson(peqArrStr)
        )
    }

    fun savePlayerQueue(ctx: Context, uris: List<String>, repeatMode: RepeatMode, shuffle: Boolean) {
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_PLAYER_QUEUE, JSONArray(uris).toString())
            .putString(KEY_PLAYER_REPEAT, repeatMode.name)
            .putBoolean(KEY_PLAYER_SHUFFLE, shuffle)
            .apply()
    }

    fun loadPlayerQueue(ctx: Context): Triple<List<String>, RepeatMode, Boolean> {
        val p = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(p.getString(KEY_PLAYER_QUEUE, "[]") ?: "[]") }.getOrNull()
        val list = ArrayList<String>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val u = arr.optString(i, "")
                if (u.isNotBlank()) list.add(u)
            }
        }
        val rep = runCatching { RepeatMode.valueOf(p.getString(KEY_PLAYER_REPEAT, "Off")!!) }.getOrDefault(RepeatMode.Off)
        val shuf = p.getBoolean(KEY_PLAYER_SHUFFLE, false)
        return Triple(list, rep, shuf)
    }

    fun exportBackupJson(ctx: Context): String {
        save(ctx)
        val p = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        val prefsObj = JSONObject()
        for ((k, v) in p.all) {
            when (v) {
                is Boolean -> prefsObj.put(k, v)
                is Int -> prefsObj.put(k, v)
                is Long -> prefsObj.put(k, v)
                is Float -> prefsObj.put(k, v.toDouble())
                is String -> prefsObj.put(k, v)
            }
        }
        val root = JSONObject().apply {
            put("format", "dacit-backup")
            put("version", 1)
            put("exportedAtMs", System.currentTimeMillis())
            put("prefs", prefsObj)
        }
        return root.toString(2)
    }

    fun importBackupJson(ctx: Context, raw: String): Boolean = runCatching {
        val root = JSONObject(raw)
        if (root.optString("format") != "dacit-backup") return false
        val prefsObj = root.optJSONObject("prefs") ?: return false
        val editor = ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
        val floatKeys = setOf(KEY_RX_BALANCE, KEY_PREAMP_DB, KEY_CROSSFEED_PCT, KEY_LP_RG_PREAMP)
        val intKeys = setOf(
            KEY_TAB, KEY_RATE, KEY_BIT_DEPTH, KEY_BITRATE, KEY_CUSTOM_BUF_MS,
            KEY_SEEK_STEP, KEY_SEEK_REPEAT, KEY_RX_IDLE_STOP,
            KEY_RX_VOL_CAP, KEY_RX_PLUG_DEF_PCT, KEY_RX_SW_VOL_PCT
        )
        val keys = prefsObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = prefsObj.opt(k) ?: continue
            when {
                v is Boolean -> editor.putBoolean(k, v)
                k in floatKeys && v is Number -> editor.putFloat(k, v.toFloat())
                k in intKeys && v is Number -> editor.putInt(k, v.toInt())
                v is Int -> editor.putInt(k, v)
                v is Long -> editor.putInt(k, v.toInt())
                v is Double -> editor.putFloat(k, v.toFloat())
                v is String -> editor.putString(k, v)
            }
        }
        editor.commit()
        loaded = false
        load(ctx, force = true)
        true
    }.getOrDefault(false)

    private fun encodePeqFiltersJson(list: List<PeqFilterSpec>): String {
        val arr = JSONArray()
        for (f in list.take(32)) {
            arr.put(JSONObject().apply {
                put("e", f.enabled)
                put("t", f.type)
                put("f", f.fcHz.toDouble())
                put("g", f.gainDb.toDouble())
                put("q", f.q.toDouble())
            })
        }
        return arr.toString()
    }

    private fun decodePeqFiltersJson(raw: String): List<PeqFilterSpec> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until minOf(arr.length(), 32)) {
                    val o = arr.getJSONObject(i)
                    add(
                        PeqFilterSpec(
                            enabled = o.optBoolean("e", true),
                            type = o.optString("t", "PK"),
                            fcHz = o.optDouble("f", 1000.0).toFloat().coerceIn(10f, 22000f),
                            gainDb = o.optDouble("g", 0.0).toFloat().coerceIn(-18f, 18f),
                            q = o.optDouble("q", 1.41).toFloat().coerceIn(0.1f, 12f)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun encodePresetsJson(list: List<PresetProfile>): String {
        val arr = JSONArray()
        for (pr in list) {
            arr.put(JSONObject().apply {
                put("id", pr.id)
                put("name", pr.name)
                put("tr", pr.transport.name)
                put("cd", pr.codec.name)
                put("sr", pr.sampleRate)
                put("bd", pr.bitDepth)
                put("br", pr.codecBitrate)
                put("udp", pr.useUdpWireless)
                put("tg", pr.target)
                put("st", JSONArray(pr.selectedTargets))
                put("hs", pr.hotspotHost)
                put("ba", pr.btAddress)
                put("bn", pr.btName)
                put("mu", pr.mute)
                put("mm", pr.muteMode.name)
                put("sm", pr.sourceMode.name)
            })
        }
        return arr.toString()
    }

    private fun decodePresetsJson(raw: String): List<PresetProfile> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val stArr = o.optJSONArray("st")
                    val st = buildList {
                        if (stArr != null) {
                            for (j in 0 until stArr.length()) {
                                stArr.optString(j).takeIf { it.isNotBlank() }?.let(::add)
                            }
                        }
                    }
                    add(
                        PresetProfile(
                            id = o.getString("id"),
                            name = o.getString("name"),
                            transport = runCatching { Transport.valueOf(o.optString("tr", "NETWORK")) }.getOrDefault(Transport.NETWORK),
                            codec = runCatching { CodecMode.valueOf(o.optString("cd", "PCM")) }.getOrDefault(CodecMode.PCM),
                            sampleRate = o.optInt("sr", 48000),
                            bitDepth = o.optInt("bd", 16),
                            codecBitrate = o.optInt("br", 160_000),
                            useUdpWireless = o.optBoolean("udp", false),
                            target = o.optString("tg", ""),
                            selectedTargets = st,
                            hotspotHost = o.optString("hs", ""),
                            btAddress = o.optString("ba", ""),
                            btName = o.optString("bn", ""),
                            mute = o.optBoolean("mu", true),
                            muteMode = runCatching { MuteMode.valueOf(o.optString("mm", "SessionAndMinVol")) }.getOrDefault(MuteMode.SessionAndMinVol),
                            sourceMode = runCatching { StreamSourceMode.valueOf(o.optString("sm", "SystemAudio")) }.getOrDefault(StreamSourceMode.SystemAudio)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun applyPreset(ctx: Context, preset: PresetProfile) {
        Bus.activePresetId = preset.id
        Bus.transport = preset.transport
        Bus.codec = preset.codec
        Bus.sampleRate = preset.sampleRate
        Bus.bitDepth = preset.bitDepth
        Bus.codecBitrate = preset.codecBitrate
        Bus.useUdpWireless = preset.useUdpWireless
        Bus.target = preset.target
        Bus.selectedTargets.clear()
        Bus.selectedTargets.addAll(preset.selectedTargets)
        Bus.hotspotHost = preset.hotspotHost
        if (preset.btAddress.isNotBlank()) {
            Bus.btTargetAddress = preset.btAddress
            Bus.btTargetName = preset.btName
        }
        Bus.mute = preset.mute
        Bus.muteMode = preset.muteMode
        Bus.streamSourceMode = preset.sourceMode
        save(ctx)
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

    fun savedTab(ctx: Context): Int =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).getInt(KEY_TAB, 0).coerceIn(0, 2)

    fun saveTab(ctx: Context, i: Int) {
        if (i in 0..2) {
            ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit().putInt(KEY_TAB, i).apply()
        }
    }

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
    if (rate % 1000 == 0) "${rate / 1000} kHz" else String.format(Locale.US, "%.1f kHz", rate / 1000.0)

inline fun <reified T : Parcelable> Intent.parcelableExtra(key: String): T? =
    if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(key, T::class.java)
    else @Suppress("DEPRECATION") getParcelableExtra(key)
