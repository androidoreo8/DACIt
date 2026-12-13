package dev.dapdac

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.AudioTrack
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.annotation.RequiresApi
import java.util.concurrent.Executor
import kotlin.math.roundToInt

data class HalReport(
    val summary: String,
    val details: String,
    val supportsBitPerfect: Boolean,
    val preferredDevice: AudioDeviceInfo?
)

object AudioHalHelper {
    private val mainHandler = Handler(Looper.getMainLooper())
    val ALL_PCM_RATES = listOf(44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 705600, 768000)

    fun ratesUpTo(maxHz: Int): List<Int> =
        ALL_PCM_RATES.filter { it <= maxHz }.ifEmpty { listOf(44100, 48000) }

    fun isUsbOutputDevice(d: AudioDeviceInfo): Boolean =
        d.type == AudioDeviceInfo.TYPE_USB_DEVICE || d.type == AudioDeviceInfo.TYPE_USB_HEADSET

    fun deviceKey(d: AudioDeviceInfo): String {
        val rawId = runCatching {
            val addr = d.address
            if (!addr.isNullOrBlank()) addr else d.productName?.toString().orEmpty()
        }.getOrDefault("")
        return "${d.type}:$rawId"
    }

    fun deviceLabel(d: AudioDeviceInfo): String =
        d.productName?.toString()?.takeIf { it.isNotBlank() } ?: deviceTypeName(d.type)

    private fun deviceTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB DAC"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Headset/DAC"
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB Accessory"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired Headphones"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Headset"
        AudioDeviceInfo.TYPE_LINE_ANALOG -> "Analog Line Out"
        AudioDeviceInfo.TYPE_LINE_DIGITAL -> "Digital Line Out"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Internal Speaker"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP"
        AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth LE Audio"
        else -> "Output ($type)"
    }

    private fun encodingName(enc: Int): String = when (enc) {
        AudioFormat.ENCODING_PCM_16BIT -> "16-bit"
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> "24-bit"
        AudioFormat.ENCODING_PCM_32BIT -> "32-bit"
        AudioFormat.ENCODING_PCM_FLOAT -> "Float"
        else -> "Enc($enc)"
    }

    fun inspectOutputHal(ctx: Context): HalReport {
        val am = ctx.getSystemService(AudioManager::class.java)
        val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        val preferred = pickPreferredOutput(devices)
        var anyBitPerfect = false
        val sb = StringBuilder()
        val options = ArrayList<OutputDeviceOption>()
        val seenKeys = HashSet<String>()

        if (devices.isEmpty()) {
            val report = HalReport("No audio output devices reported", "No output endpoints found.", false, null)
            mainHandler.post {
                Bus.halSummary = report.summary
                Bus.halDetails = report.details
                Bus.halSupportsBitPerfect = false
                Bus.rxOutputDevices.clear()
            }
            return report
        }

        for (d in devices) {
            val name = deviceLabel(d)
            val typeStr = deviceTypeName(d.type)
            val rates = d.sampleRates.sorted().joinToString(", ") { rate ->
                if (rate % 1000 == 0) "${rate / 1000}k" else "${rate / 1000.0}k"
            }.ifBlank { "OS default" }
            val encs = d.encodings.map(::encodingName).distinct().joinToString(", ").ifBlank { "default" }
            var devBitPerfect = false
            var bitPerfectInfo = ""
            if (Build.VERSION.SDK_INT >= 34 && isUsbOutputDevice(d)) {
                val attrs = runCatching { am.getSupportedMixerAttributes(d) }.getOrDefault(emptyList())
                val bp = attrs.filter { it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT }
                if (bp.isNotEmpty()) {
                    anyBitPerfect = true
                    devBitPerfect = true
                    val bpRates = bp.map { "${it.format.sampleRate}Hz/${encodingName(it.format.encoding)}" }
                        .distinct().joinToString(", ")
                    bitPerfectInfo = "\n  BIT_PERFECT HAL: $bpRates"
                }
            }
            val directNote = if (!devBitPerfect && d.type != AudioDeviceInfo.TYPE_TELEPHONY) {
                val ok48 = probeDirectHalSupport(48000, 16, 2)
                val ok96_32 = probeDirectHalSupport(96000, 24, 2, useInt32For24Bit = true)
                when {
                    ok96_32 -> "\n  Direct PCM HAL: 48k/16 + 96k/32-int supported"
                    ok48 -> "\n  Direct PCM HAL: 48k/16 supported"
                    else -> ""
                }
            } else ""
            val key = deviceKey(d)
            if (d.type != AudioDeviceInfo.TYPE_TELEPHONY && seenKeys.add(key)) {
                options.add(
                    OutputDeviceOption(
                        key = key,
                        label = name,
                        typeLabel = typeStr,
                        isUsbDac = isUsbOutputDevice(d),
                        supportsBitPerfect = devBitPerfect
                    )
                )
            }
            sb.append("• $name [$typeStr]\n")
            sb.append("  Rates: $rates | Encodings: $encs$bitPerfectInfo$directNote\n")
        }

        val sortedOptions = options.sortedWith(
            compareByDescending<OutputDeviceOption> { it.isUsbDac }
                .thenBy { it.label.lowercase() }
        )
        val uacDevices = runCatching { UsbUacDriver.inspectAttachedDevices(ctx) }.getOrDefault(emptyList())
        val uacMax = uacDevices.mapNotNull { it.descriptorInfo?.maxSampleRateHz }.maxOrNull() ?: 0
        val halMax = preferred?.sampleRates?.maxOrNull() ?: 48000
        val computedMax = maxOf(halMax, uacMax, 48000).coerceIn(44100, 768000)
        val supportedSet = ratesUpTo(computedMax)

        val prefName = preferred?.let(::deviceLabel) ?: "System Output"
        val summary = buildString {
            append(prefName)
            append(" · up to ${formatRateKHz(computedMax)}")
            if (anyBitPerfect) append(" · BIT_PERFECT ready")
        }
        val details = sb.toString().trim()
        mainHandler.post {
            Bus.halSummary = summary
            Bus.halDetails = details
            Bus.halSupportsBitPerfect = anyBitPerfect
            Bus.receiverMaxSampleRateHz = computedMax
            Bus.receiverSupportedRates.clear()
            Bus.receiverSupportedRates.addAll(supportedSet)
            Bus.rxOutputDevices.clear()
            Bus.rxOutputDevices.addAll(sortedOptions)
        }
        return HalReport(summary, details, anyBitPerfect, preferred)
    }

    fun resolveTargetOutputDevice(ctx: Context): AudioDeviceInfo? {
        val am = ctx.getSystemService(AudioManager::class.java)
        val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        val key = Bus.rxOutputDeviceKey
        if (key != "auto" && key.isNotBlank()) {
            devices.firstOrNull { deviceKey(it) == key }?.let { return it }
        }
        if (Bus.rxUsbDacAutoRoute) {
            devices.firstOrNull(::isUsbOutputDevice)?.let { return it }
        }
        return null
    }

    fun maxSupportedSampleRate(ctx: Context): Int {
        val dev = resolveTargetOutputDevice(ctx)
        val devMax = dev?.sampleRates?.maxOrNull() ?: 0
        val uacDevs = if (Bus.rxUacEngineMode != UsbEngineMode.AndroidHal) {
            runCatching { UsbUacDriver.inspectAttachedDevices(ctx) }.getOrDefault(emptyList())
        } else emptyList()
        val uacMax = uacDevs.mapNotNull { it.descriptorInfo?.maxSampleRateHz }.maxOrNull() ?: 0
        val am = runCatching { ctx.getSystemService(AudioManager::class.java) }.getOrNull()
        val anyMax = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            ?.flatMap { it.sampleRates.toList() }?.maxOrNull() ?: 48000
        return maxOf(devMax, uacMax, anyMax, 48000).coerceIn(44100, 768000)
    }

    fun buildReceiverCapabilities(ctx: Context): CapabilitiesPayload {
        val dev = resolveTargetOutputDevice(ctx)
        val uacDevs = runCatching { UsbUacDriver.inspectAttachedDevices(ctx) }.getOrDefault(emptyList())
        val uacInfo = uacDevs.firstOrNull()?.descriptorInfo
        val maxRate = maxSupportedSampleRate(ctx)
        val rates = (dev?.sampleRates?.filter { it in ALL_PCM_RATES }.orEmpty() +
            uacInfo?.supportedRates.orEmpty() +
            ratesUpTo(maxRate)).distinct().sorted()
        val isUsb = dev != null && isUsbOutputDevice(dev)
        val supportsBp = Bus.halSupportsBitPerfect || (isUsb && Build.VERSION.SDK_INT >= 34)
        val supportsDop = supportsBp || (uacInfo?.supportsNativeDsdOrDopAlt == true) ||
            rates.any { it >= 176400 }
        return CapabilitiesPayload(
            os = "Android",
            maxRateHz = rates.maxOrNull() ?: maxRate,
            supportedRates = rates,
            supportsBitPerfect = supportsBp,
            supportsUacControl = uacInfo != null && Bus.rxUacEngineMode != UsbEngineMode.AndroidHal,
            supportsDop = supportsDop,
            activeOutLabel = Bus.rxActiveOutputLabel.ifBlank { dev?.let(::deviceLabel) ?: "System Output" }
        )
    }

    fun pickBestMixerSampleRate(preferredRate: Int, targetDevice: AudioDeviceInfo?, ctx: Context? = null): Int {
        val uacRates = if (ctx != null && Bus.rxUacEngineMode != UsbEngineMode.AndroidHal) {
            runCatching { UsbUacDriver.inspectAttachedDevices(ctx) }.getOrDefault(emptyList())
                .flatMap { it.descriptorInfo?.supportedRates.orEmpty() }
        } else emptyList()
        val devRates = (targetDevice?.sampleRates?.filter { it in ALL_PCM_RATES }.orEmpty() + uacRates)
            .distinct().sorted()
        if (devRates.isNotEmpty()) {
            if (preferredRate in devRates) return preferredRate
            devRates.firstOrNull { it >= preferredRate }?.let { return it }
            return devRates.last()
        }
        return if (preferredRate in ALL_PCM_RATES) preferredRate else 48000
    }

    fun publishActiveOutput(dev: AudioDeviceInfo?, bitPerfect: Boolean, ctx: Context? = null) {
        val label = if (dev != null) {
            val tag = if (isUsbOutputDevice(dev)) "USB DAC: ${deviceLabel(dev)}" else deviceLabel(dev)
            if (bitPerfect) "$tag · BIT_PERFECT" else tag
        } else {
            "System default output"
        }
        val key = dev?.let(::deviceKey).orEmpty()
        mainHandler.post {
            val changed = key.isNotBlank() && key != Bus.rxActiveOutputKey
            Bus.rxActiveOutputLabel = label
            Bus.rxActiveBitPerfect = bitPerfect
            Bus.rxActiveOutputKey = key
            if (changed && ctx != null) {
                DacProfileManager.onOutputDeviceActivated(ctx, key)
            }
        }
    }

    private fun pickPreferredOutput(devices: List<AudioDeviceInfo>): AudioDeviceInfo? {
        val priority = listOf(
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_LINE_ANALOG,
            AudioDeviceInfo.TYPE_LINE_DIGITAL,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        )
        for (t in priority) {
            devices.firstOrNull { it.type == t }?.let { return it }
        }
        return devices.firstOrNull()
    }

    @RequiresApi(34)
    fun tryEnableBitPerfect(
        am: AudioManager,
        rate: Int,
        bitDepth: Int,
        ch: Int,
        preferredUsbDevice: AudioDeviceInfo? = null
    ): Pair<AudioDeviceInfo, AudioMixerAttributes>? {
        val allUsb = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter(::isUsbOutputDevice)
        val orderedUsb = if (preferredUsbDevice != null && isUsbOutputDevice(preferredUsbDevice)) {
            listOf(preferredUsbDevice) + allUsb.filter { it.id != preferredUsbDevice.id }
        } else {
            allUsb
        }
        val mask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val wantedEnc = when (bitDepth) {
            24 -> AudioFormat.ENCODING_PCM_24BIT_PACKED
            32 -> AudioFormat.ENCODING_PCM_FLOAT
            else -> AudioFormat.ENCODING_PCM_16BIT
        }

        for (dev in orderedUsb) {
            val supported = runCatching { am.getSupportedMixerAttributes(dev) }.getOrDefault(emptyList())
            val exact = supported.firstOrNull { attr ->
                attr.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
                    attr.format.sampleRate == rate &&
                    attr.format.encoding == wantedEnc &&
                    (attr.format.channelMask == mask || attr.format.channelCount == ch)
            } ?: supported.firstOrNull { attr ->
                attr.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
                    attr.format.sampleRate == rate &&
                    attr.format.encoding == AudioFormat.ENCODING_PCM_16BIT
            }
            if (exact != null) {
                val mediaAttr = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
                val ok = runCatching { am.setPreferredMixerAttributes(mediaAttr, dev, exact) }.getOrDefault(false)
                if (ok) return dev to exact
            }
        }
        return null
    }

    fun probeDirectHalSupport(
        rate: Int,
        bitDepth: Int,
        ch: Int,
        useInt32For24Bit: Boolean = false
    ): Boolean {
        val enc = when (bitDepth) {
            24 -> if (useInt32For24Bit) {
                AudioFormat.ENCODING_PCM_32BIT
            } else if (Build.VERSION.SDK_INT >= 31) {
                AudioFormat.ENCODING_PCM_24BIT_PACKED
            } else {
                AudioFormat.ENCODING_PCM_32BIT
            }
            32 -> AudioFormat.ENCODING_PCM_FLOAT
            else -> AudioFormat.ENCODING_PCM_16BIT
        }
        val mask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val fmt = runCatching {
            AudioFormat.Builder()
                .setEncoding(enc)
                .setSampleRate(rate)
                .setChannelMask(mask)
                .build()
        }.getOrNull() ?: return false
        val attr = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        return runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                AudioManager.getDirectPlaybackSupport(fmt, attr) != AudioManager.DIRECT_PLAYBACK_NOT_SUPPORTED
            } else {
                AudioTrack.isDirectPlaybackSupported(fmt, attr)
            }
        }.getOrDefault(false)
    }

    @RequiresApi(34)
    fun registerMixerAttributesListener(
        am: AudioManager,
        onChanged: (AudioAttributes, AudioDeviceInfo, AudioMixerAttributes?) -> Unit
    ): AudioManager.OnPreferredMixerAttributesChangedListener? {
        val listener = AudioManager.OnPreferredMixerAttributesChangedListener { attrs, dev, mixerAttrs ->
            onChanged(attrs, dev, mixerAttrs)
        }
        val exec = Executor { cmd -> mainHandler.post(cmd) }
        val ok = runCatching { am.addOnPreferredMixerAttributesChangedListener(exec, listener); true }
            .getOrDefault(false)
        return if (ok) listener else null
    }

    @RequiresApi(34)
    fun unregisterMixerAttributesListener(
        am: AudioManager,
        listener: AudioManager.OnPreferredMixerAttributesChangedListener?
    ) {
        if (listener == null) return
        runCatching { am.removeOnPreferredMixerAttributesChangedListener(listener) }
    }

    @RequiresApi(34)
    fun clearBitPerfect(am: AudioManager, dev: AudioDeviceInfo?) {
        if (dev == null) return
        val mediaAttr = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        runCatching { am.clearPreferredMixerAttributes(mediaAttr, dev) }
    }
}

object VolumeSafetyManager {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val pluggedHandledKeys = HashSet<String>()
    private val authorizedVolByKey = HashMap<String, Int>()
    @Volatile private var lastCapPctApplied = -1

    fun isExternalPluggable(d: AudioDeviceInfo): Boolean =
        d.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            d.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            d.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            d.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            d.type == AudioDeviceInfo.TYPE_LINE_ANALOG ||
            d.type == AudioDeviceInfo.TYPE_LINE_DIGITAL ||
            d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            d.type == AudioDeviceInfo.TYPE_BLE_HEADSET

    fun refreshHardwareCapabilities(ctx: Context) {
        val am = runCatching { ctx.getSystemService(AudioManager::class.java) }.getOrNull() ?: return
        val fixed = runCatching { am.isVolumeFixed }.getOrDefault(false)
        mainHandler.post { Bus.rxHardwareVolumeFixed = fixed }
    }

    fun onDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
        synchronized(lock) {
            for (d in removed) {
                val k = AudioHalHelper.deviceKey(d)
                pluggedHandledKeys.remove(k)
                authorizedVolByKey.remove(k)
            }
        }
    }

    fun captureCurrentAsAuthorized(ctx: Context, dev: AudioDeviceInfo? = null) {
        val am = runCatching { ctx.getSystemService(AudioManager::class.java) }.getOrNull() ?: return
        val devKey = dev?.let { AudioHalHelper.deviceKey(it) } ?: Bus.rxActiveOutputKey.ifBlank { "default" }
        val maxIdx = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val capIdx = maxOf(1, (maxIdx * Bus.rxVolumeCapPct / 100f).roundToInt()).coerceAtMost(maxIdx)
        val curIdx = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val safeIdx = if (Bus.rxVolumeLockEnabled) curIdx.coerceAtMost(capIdx) else curIdx
        synchronized(lock) {
            authorizedVolByKey[devKey] = safeIdx
            lastCapPctApplied = Bus.rxVolumeCapPct
        }
        if (Bus.rxVolumeLockEnabled && curIdx > safeIdx && !am.isVolumeFixed) {
            runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, safeIdx, 0) }
        }
    }

    fun syncRouteAndApplySafety(
        ctx: Context,
        boundDevice: AudioDeviceInfo?,
        isPlugEvent: Boolean
    ) {
        val am = runCatching { ctx.getSystemService(AudioManager::class.java) }.getOrNull() ?: return
        val hwFixed = runCatching { am.isVolumeFixed }.getOrDefault(false)
        mainHandler.post { Bus.rxHardwareVolumeFixed = hwFixed }

        val devKey = boundDevice?.let { AudioHalHelper.deviceKey(it) } ?: "default"
        val externalPlug = boundDevice != null && isExternalPluggable(boundDevice)
        val maxIdx = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val capIdx = maxOf(1, (maxIdx * Bus.rxVolumeCapPct / 100f).roundToInt()).coerceAtMost(maxIdx)

        synchronized(lock) {
            if (Bus.rxPlugDefaultVolEnabled && externalPlug &&
                (isPlugEvent || devKey !in pluggedHandledKeys)
            ) {
                pluggedHandledKeys.add(devKey)
                val targetPct = Bus.rxPlugDefaultVolPct.coerceIn(1, 100).let {
                    if (Bus.rxVolumeLockEnabled) minOf(it, Bus.rxVolumeCapPct) else it
                }
                val useHw = when (Bus.rxPlugVolMode) {
                    VolumeControlMode.HARDWARE -> !hwFixed
                    VolumeControlMode.SOFTWARE -> false
                    VolumeControlMode.AUTO -> !hwFixed
                }
                if (useHw) {
                    val targetIdx = maxOf(1, (maxIdx * targetPct / 100f).roundToInt()).coerceAtMost(capIdx)
                    runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, targetIdx, 0) }
                    authorizedVolByKey[devKey] = targetIdx
                    lastCapPctApplied = Bus.rxVolumeCapPct
                    mainHandler.post { Bus.rxVolumeGuardNote = "Plug-in HW volume set to $targetPct%" }
                } else {
                    mainHandler.post {
                        Bus.rxSoftwareVolumePct = targetPct
                        Bus.rxVolumeGuardNote = "Plug-in SW volume set to $targetPct%"
                    }
                    val curIdx = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    authorizedVolByKey[devKey] = if (Bus.rxVolumeLockEnabled) curIdx.coerceAtMost(capIdx) else curIdx
                    lastCapPctApplied = Bus.rxVolumeCapPct
                }
                return
            }

            if (!Bus.rxVolumeLockEnabled) {
                authorizedVolByKey[devKey] = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                return
            }

            val curIdx = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val prevAuth = authorizedVolByKey[devKey]
            if (prevAuth == null) {
                val safe = curIdx.coerceAtMost(capIdx)
                if (curIdx > safe && !hwFixed) {
                    runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, safe, 0) }
                    mainHandler.post { Bus.rxVolumeGuardNote = "Capped startup spike at ${Bus.rxVolumeCapPct}%" }
                }
                authorizedVolByKey[devKey] = safe
                lastCapPctApplied = Bus.rxVolumeCapPct
            } else {
                val allowedMax = minOf(prevAuth, capIdx)
                if (curIdx > allowedMax && !hwFixed) {
                    runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, allowedMax, 0) }
                    mainHandler.post { Bus.rxVolumeGuardNote = "Blocked unexpected spike ($curIdx -> $allowedMax/$maxIdx)" }
                } else if (curIdx < prevAuth) {
                    authorizedVolByKey[devKey] = curIdx
                }
            }
            Unit
        }
    }

    fun enforceLockAndCap(ctx: Context, boundDevice: AudioDeviceInfo?) {
        if (!Bus.rxVolumeLockEnabled) return
        val am = runCatching { ctx.getSystemService(AudioManager::class.java) }.getOrNull() ?: return
        if (runCatching { am.isVolumeFixed }.getOrDefault(false)) return
        val devKey = boundDevice?.let { AudioHalHelper.deviceKey(it) } ?: Bus.rxActiveOutputKey.ifBlank { "default" }
        val maxIdx = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val capIdx = maxOf(1, (maxIdx * Bus.rxVolumeCapPct / 100f).roundToInt()).coerceAtMost(maxIdx)
        val curIdx = am.getStreamVolume(AudioManager.STREAM_MUSIC)

        synchronized(lock) {
            val auth = authorizedVolByKey[devKey]
            val targetCap = if (auth != null) minOf(auth, capIdx) else capIdx
            if (curIdx > targetCap) {
                runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, targetCap, 0) }
                authorizedVolByKey[devKey] = targetCap
                mainHandler.post { Bus.rxVolumeGuardNote = "Clamped jump ($curIdx -> $targetCap/$maxIdx)" }
            } else if (auth == null || Bus.rxVolumeCapPct != lastCapPctApplied) {
                authorizedVolByKey[devKey] = curIdx.coerceAtMost(capIdx)
                lastCapPctApplied = Bus.rxVolumeCapPct
            } else if (curIdx < auth) {
                authorizedVolByKey[devKey] = curIdx
            }
            Unit
        }
    }

    fun adjustReceiverVolumeSafely(ctx: Context, dir: Int): Pair<Int, Int> {
        val am = ctx.getSystemService(AudioManager::class.java)
        val devKey = Bus.rxActiveOutputKey.ifBlank { "default" }
        val maxIdx = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val capIdx = if (Bus.rxVolumeLockEnabled) {
            maxOf(1, (maxIdx * Bus.rxVolumeCapPct / 100f).roundToInt()).coerceAtMost(maxIdx)
        } else maxIdx
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val step = when {
            dir > 0 -> 1
            dir < 0 -> -1
            else -> 0
        }
        val next = (cur + step).coerceIn(0, capIdx)
        synchronized(lock) {
            authorizedVolByKey[devKey] = next
            lastCapPctApplied = Bus.rxVolumeCapPct
        }
        if (!am.isVolumeFixed && next != cur) {
            runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0) }
        }
        return next to maxIdx
    }
}

class PowerLocks(private val tag: String) {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    fun acquire(ctx: Context) {
        try {
            if (wakeLock == null) {
                val pm = ctx.getSystemService(PowerManager::class.java)
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DACIt:$tag").apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) wakeLock?.acquire(12 * 60 * 60 * 1000L)
        } catch (_: Throwable) {}

        try {
            if (wifiLock == null) {
                val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "DACIt:$tag").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) wifiLock?.acquire()
        } catch (_: Throwable) {}
    }

    fun release() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Throwable) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Throwable) {}
        wakeLock = null
        wifiLock = null
    }
}
