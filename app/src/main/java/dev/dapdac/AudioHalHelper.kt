package dev.dapdac

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.annotation.RequiresApi

data class HalReport(
    val summary: String,
    val details: String,
    val supportsBitPerfect: Boolean,
    val preferredDevice: AudioDeviceInfo?
)

object AudioHalHelper {
    private val mainHandler = Handler(Looper.getMainLooper())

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
            sb.append("  Rates: $rates | Encodings: $encs$bitPerfectInfo\n")
        }

        val sortedOptions = options.sortedWith(
            compareByDescending<OutputDeviceOption> { it.isUsbDac }
                .thenBy { it.label.lowercase() }
        )
        val prefName = preferred?.let(::deviceLabel) ?: "System Output"
        val summary = buildString {
            append(prefName)
            val rates = preferred?.sampleRates?.sorted()
            if (!rates.isNullOrEmpty()) {
                append(" · up to ${formatRateKHz(rates.last())}")
            }
            if (anyBitPerfect) append(" · BIT_PERFECT ready")
        }
        val details = sb.toString().trim()
        mainHandler.post {
            Bus.halSummary = summary
            Bus.halDetails = details
            Bus.halSupportsBitPerfect = anyBitPerfect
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

    fun pickBestMixerSampleRate(preferredRate: Int, targetDevice: AudioDeviceInfo?): Int {
        val devRates = targetDevice?.sampleRates?.filter { it in listOf(44100, 48000, 88200, 96000, 176400, 192000) }
            ?.sorted().orEmpty()
        if (devRates.isNotEmpty()) {
            if (preferredRate in devRates) return preferredRate
            devRates.firstOrNull { it >= preferredRate }?.let { return it }
            return devRates.last()
        }
        return if (preferredRate in listOf(44100, 48000, 96000)) preferredRate else 48000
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

    @RequiresApi(34)
    fun clearBitPerfect(am: AudioManager, dev: AudioDeviceInfo?) {
        if (dev == null) return
        val mediaAttr = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
        runCatching { am.clearPreferredMixerAttributes(mediaAttr, dev) }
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
