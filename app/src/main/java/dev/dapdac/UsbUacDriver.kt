package dev.dapdac

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import java.util.concurrent.ConcurrentHashMap

data class UacDescriptorInfo(
    val isUac2: Boolean = false,
    val acInterfaceNumber: Int = 0,
    val clockSourceIds: List<Int> = emptyList(),
    val featureUnitIds: List<Int> = emptyList(),
    val featureHasMute: Boolean = false,
    val featureHasVolume: Boolean = false,
    val supportedRates: List<Int> = emptyList(),
    val maxBitDepth: Int = 16,
    val supportsContinuousRange: Boolean = false,
    val supportsNativeDsdOrDopAlt: Boolean = false
) {
    val maxSampleRateHz: Int get() = supportedRates.maxOrNull() ?: 48000
}

data class UacAttachedDevice(
    val usbKey: String,
    val productName: String,
    val vendorId: Int,
    val productId: Int,
    val hasPermission: Boolean,
    val descriptorInfo: UacDescriptorInfo?
)

/**
 * Pure-Kotlin USB Audio Class (UAC1 / UAC2) descriptor parser & USB control-transfer engine.
 * Works alongside Android Audio HAL / BIT_PERFECT path to probe high-rate (up to 768 kHz) USB DAC
 * capabilities, query/set UAC2 Clock Source sample rates, and adjust Feature Unit hardware volume/mute.
 */
object UsbUacDriver {
    private const val ACTION_USB_UAC_PERMISSION = "dev.dapdac.USB_UAC_PERMISSION"
    private const val USB_DT_INTERFACE = 0x04
    private const val USB_DT_CS_INTERFACE = 0x24
    private const val USB_SUBCLASS_AUDIOCONTROL = 0x01
    private const val USB_SUBCLASS_AUDIOSTREAMING = 0x02

    // UAC1/UAC2 control requests
    private const val REQ_SET_CUR_UAC1 = 0x01
    private const val REQ_GET_CUR_UAC1 = 0x81
    private const val REQ_CUR_UAC2 = 0x01
    private const val REQ_GET_CUR_UAC2 = 0x81
    private const val UAC2_CS_SAM_FREQ_CONTROL = 0x01
    private const val UAC_FU_MUTE_CONTROL = 0x01
    private const val UAC_FU_VOLUME_CONTROL = 0x02

    private val cachedInfos = ConcurrentHashMap<String, UacDescriptorInfo>()
    @Volatile private var receiverRegistered = false

    fun usbDeviceKey(dev: UsbDevice): String =
        "${dev.vendorId}:${dev.productId}:${dev.deviceName}"

    fun hasUsbAudioInterface(dev: UsbDevice): Boolean {
        for (i in 0 until dev.interfaceCount) {
            if (dev.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_AUDIO) return true
        }
        return false
    }

    fun inspectAttachedDevices(ctx: Context): List<UacAttachedDevice> {
        val um = runCatching { ctx.getSystemService(UsbManager::class.java) }.getOrNull() ?: return emptyList()
        val list = ArrayList<UacAttachedDevice>()
        for (dev in um.deviceList.values) {
            if (!hasUsbAudioInterface(dev)) continue
            val key = usbDeviceKey(dev)
            val hasPerm = um.hasPermission(dev)
            var info = cachedInfos[key]
            if (hasPerm && info == null) {
                var conn: UsbDeviceConnection? = null
                try {
                    conn = um.openDevice(dev)
                    val raw = conn?.rawDescriptors
                    if (raw != null && raw.isNotEmpty()) {
                        info = parseUsbAudioDescriptors(raw)
                        cachedInfos[key] = info
                    }
                } catch (_: Throwable) {
                } finally {
                    try { conn?.close() } catch (_: Throwable) {}
                }
            }
            val label = runCatching {
                listOfNotNull(dev.manufacturerName?.trim(), dev.productName?.trim())
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
                    .ifBlank { "USB Audio (%04X:%04X)".format(dev.vendorId, dev.productId) }
            }.getOrDefault("USB Audio")
            list.add(
                UacAttachedDevice(
                    usbKey = key,
                    productName = label,
                    vendorId = dev.vendorId,
                    productId = dev.productId,
                    hasPermission = hasPerm,
                    descriptorInfo = info
                )
            )
        }
        updateBusSummary(list)
        return list
    }

    private fun updateBusSummary(list: List<UacAttachedDevice>) {
        if (list.isEmpty()) {
            Bus.rxUacDeviceSummary = ""
            Bus.rxUacHwVolumeSupported = false
            if (Bus.rxUacEngineMode != UsbEngineMode.AndroidHal) {
                Bus.rxUacStatus = "No USB Audio DAC attached"
            }
            return
        }
        val first = list.first()
        val info = first.descriptorInfo
        if (info == null) {
            Bus.rxUacDeviceSummary = "${first.productName} (awaiting USB permission)"
            Bus.rxUacHwVolumeSupported = false
            Bus.rxUacStatus = if (first.hasPermission) "UAC descriptor unavailable" else "Tap 'Grant UAC Control' to read USB clock/volume"
            return
        }
        val uacVer = if (info.isUac2) "UAC2" else "UAC1"
        val maxRateStr = formatRateKHz(info.maxSampleRateHz)
        val ratesText = if (info.supportedRates.isNotEmpty()) "up to $maxRateStr" else "standard rates"
        Bus.rxUacDeviceSummary = "${first.productName} · $uacVer · ${info.maxBitDepth}-bit $ratesText"
        Bus.rxUacHwVolumeSupported = info.featureHasVolume || info.featureHasMute
        Bus.rxUacStatus = when (Bus.rxUacEngineMode) {
            UsbEngineMode.AndroidHal -> "Android HAL mode ($uacVer present)"
            UsbEngineMode.UacControl -> "UAC Control + HAL active ($uacVer, $ratesText)"
            UsbEngineMode.Auto -> "Auto UAC Control + HAL ($uacVer, $ratesText)"
        }
    }

    fun requestUsbPermissionForAudioDacs(ctx: Context, onComplete: () -> Unit) {
        val um = runCatching { ctx.getSystemService(UsbManager::class.java) }.getOrNull() ?: return
        val audioDevs = um.deviceList.values.filter(::hasUsbAudioInterface)
        val target = audioDevs.firstOrNull { !um.hasPermission(it) } ?: run {
            inspectAttachedDevices(ctx)
            onComplete()
            return
        }
        val app = ctx.applicationContext
        if (!receiverRegistered) {
            receiverRegistered = true
            val recv = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action == ACTION_USB_UAC_PERMISSION) {
                        inspectAttachedDevices(context)
                        onComplete()
                    }
                }
            }
            val filter = IntentFilter(ACTION_USB_UAC_PERMISSION)
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(recv, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                app.registerReceiver(recv, filter)
            }
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val pi = PendingIntent.getBroadcast(app, 701, Intent(ACTION_USB_UAC_PERMISSION), flags)
        um.requestPermission(target, pi)
    }

    /**
     * Parses full raw USB configuration/interface descriptors per USB Audio Class 1.0 & 2.0 specs.
     * Supports arbitrary descriptor ordering (real-world Dongle/Desktop DACs often vary).
     */
    fun parseUsbAudioDescriptors(raw: ByteArray): UacDescriptorInfo {
        var isUac2 = false
        var acIface = 0
        val clocks = LinkedHashSet<Int>()
        val featureUnits = LinkedHashSet<Int>()
        var hasMute = false
        var hasVol = false
        val rates = LinkedHashSet<Int>()
        var maxBitDepth = 16
        var continuousRange = false
        var dsdOrDop = false

        var curIfaceClass = -1
        var curIfaceSubClass = -1
        var curIfaceNum = 0
        var curIfaceIsUac2 = false

        var i = 0
        while (i + 2 <= raw.size) {
            val len = raw[i].toInt() and 0xFF
            if (len < 2 || i + len > raw.size) break
            val descType = raw[i + 1].toInt() and 0xFF

            if (descType == USB_DT_INTERFACE && len >= 9) {
                curIfaceNum = raw[i + 2].toInt() and 0xFF
                curIfaceClass = raw[i + 5].toInt() and 0xFF
                curIfaceSubClass = raw[i + 6].toInt() and 0xFF
                val proto = raw[i + 7].toInt() and 0xFF
                curIfaceIsUac2 = (curIfaceClass == UsbConstants.USB_CLASS_AUDIO && proto == 0x20)
                if (curIfaceIsUac2) isUac2 = true
                if (curIfaceClass == UsbConstants.USB_CLASS_AUDIO && curIfaceSubClass == USB_SUBCLASS_AUDIOCONTROL) {
                    acIface = curIfaceNum
                }
            } else if (descType == USB_DT_CS_INTERFACE && curIfaceClass == UsbConstants.USB_CLASS_AUDIO && len >= 4) {
                val subType = raw[i + 2].toInt() and 0xFF
                when (curIfaceSubClass) {
                    USB_SUBCLASS_AUDIOCONTROL -> {
                        when (subType) {
                            0x01 -> { // Header
                                val bcdAdc = (raw[i + 3].toInt() and 0xFF) or ((raw[i + 4].toInt() and 0xFF) shl 8)
                                if (bcdAdc >= 0x0200) {
                                    isUac2 = true
                                    curIfaceIsUac2 = true
                                }
                            }
                            0x06 -> { // Feature Unit
                                val unitId = raw[i + 3].toInt() and 0xFF
                                featureUnits.add(unitId)
                                val ctrlByte = if (len >= 7) (raw[i + 6].toInt() and 0xFF) else 0
                                if (isUac2 || curIfaceIsUac2) {
                                    if ((ctrlByte and 0x03) != 0) hasMute = true
                                    if ((ctrlByte and 0x0C) != 0) hasVol = true
                                } else {
                                    if ((ctrlByte and 0x01) != 0) hasMute = true
                                    if ((ctrlByte and 0x02) != 0) hasVol = true
                                }
                            }
                            0x0A -> { // UAC2 Clock Source
                                if (len >= 6) {
                                    val clockId = raw[i + 3].toInt() and 0xFF
                                    clocks.add(clockId)
                                }
                            }
                        }
                    }
                    USB_SUBCLASS_AUDIOSTREAMING -> {
                        when (subType) {
                            0x01 -> { // AS_GENERAL
                                if (isUac2 || curIfaceIsUac2) {
                                    if (len >= 10) {
                                        val formats = u32Le(raw, i + 6)
                                        // UAC2 RAW_DATA (0x80000000) or PCM + high bit resolutions indicate DSD/DoP capable endpoints
                                        if ((formats and 0x80000000.toInt()) != 0) {
                                            dsdOrDop = true
                                        }
                                    }
                                } else if (len >= 7) {
                                    val wFormatTag = (raw[i + 5].toInt() and 0xFF) or ((raw[i + 6].toInt() and 0xFF) shl 8)
                                    if (wFormatTag == 0x0003) { // IEEE_FLOAT
                                        maxBitDepth = maxOf(maxBitDepth, 32)
                                    }
                                }
                            }
                            0x02 -> { // FORMAT_TYPE
                                val formatType = raw[i + 3].toInt() and 0xFF
                                if (formatType == 0x01) { // FORMAT_TYPE_I
                                    if (isUac2 || curIfaceIsUac2) {
                                        if (len >= 6) {
                                            val subslotSize = raw[i + 4].toInt() and 0xFF
                                            val bitRes = raw[i + 5].toInt() and 0xFF
                                            val bd = maxOf(bitRes, subslotSize * 8).coerceIn(16, 32)
                                            maxBitDepth = maxOf(maxBitDepth, bd)
                                            if (bd >= 24) dsdOrDop = true
                                        }
                                    } else if (len >= 8) {
                                        val subframeSize = raw[i + 5].toInt() and 0xFF
                                        val bitRes = raw[i + 6].toInt() and 0xFF
                                        val bd = maxOf(bitRes, subframeSize * 8).coerceIn(16, 32)
                                        maxBitDepth = maxOf(maxBitDepth, bd)
                                        val samFreqType = raw[i + 7].toInt() and 0xFF
                                        if (samFreqType == 0 && len >= 14) {
                                            continuousRange = true
                                            val minRate = u24Le(raw, i + 8)
                                            val maxRate = u24Le(raw, i + 11)
                                            listOf(44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 705600, 768000)
                                                .filter { it in minRate..maxRate }
                                                .forEach { rates.add(it) }
                                        } else {
                                            var idx = i + 8
                                            var c = 0
                                            while (c < samFreqType && idx + 3 <= i + len) {
                                                val r = u24Le(raw, idx)
                                                if (r in 8000..768000) rates.add(r)
                                                idx += 3
                                                c++
                                            }
                                        }
                                    }
                                } else if (formatType == 0x02 || formatType == 0x03) {
                                    // UAC DSD / DoP native format descriptors
                                    dsdOrDop = true
                                }
                            }
                        }
                    }
                }
            }
            i += len
        }

        // UAC2 rates are often queried dynamically via Clock Source Range or AudioDeviceInfo;
        // populate conservative 24/32-bit defaults if UAC2 descriptor didn't inline static Type I tables.
        if (rates.isEmpty() && isUac2) {
            rates.addAll(listOf(44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000))
        }
        if (maxBitDepth >= 24 && (rates.maxOrNull() ?: 0) >= 176400) {
            dsdOrDop = true
        }

        return UacDescriptorInfo(
            isUac2 = isUac2,
            acInterfaceNumber = acIface,
            clockSourceIds = clocks.toList(),
            featureUnitIds = featureUnits.toList(),
            featureHasMute = hasMute,
            featureHasVolume = hasVol,
            supportedRates = rates.sorted(),
            maxBitDepth = maxBitDepth,
            supportsContinuousRange = continuousRange,
            supportsNativeDsdOrDopAlt = dsdOrDop
        )
    }

    /**
     * Queries current UAC2 Clock Source sample rate (GET_CUR CS_SAM_FREQ_CONTROL).
     * Returns rate in Hz or null if unsupported / permission missing.
     */
    fun getClockSampleRate(ctx: Context): Int? {
        if (Bus.rxUacEngineMode == UsbEngineMode.AndroidHal) return null
        val um = runCatching { ctx.getSystemService(UsbManager::class.java) }.getOrNull() ?: return null
        val dev = um.deviceList.values.firstOrNull { hasUsbAudioInterface(it) && um.hasPermission(it) } ?: return null
        val info = inspectAttachedDevices(ctx).firstOrNull { it.usbKey == usbDeviceKey(dev) }?.descriptorInfo ?: return null
        if (!info.isUac2 || info.clockSourceIds.isEmpty()) return null

        val clockId = info.clockSourceIds.first()
        var conn: UsbDeviceConnection? = null
        return try {
            conn = um.openDevice(dev) ?: return null
            val buf = ByteArray(4)
            val rc = conn.controlTransfer(
                0xA1, // Device-to-host | Class | Interface
                REQ_GET_CUR_UAC2,
                (UAC2_CS_SAM_FREQ_CONTROL shl 8),
                (clockId shl 8) or info.acInterfaceNumber,
                buf,
                4,
                400
            )
            if (rc == 4) u32Le(buf, 0).takeIf { it in 8000..768000 } else null
        } catch (_: Throwable) {
            null
        } finally {
            try { conn?.close() } catch (_: Throwable) {}
        }
    }

    /**
     * Sends UAC2 Clock Source SET_CUR CS_SAM_FREQ_CONTROL to synchronize the USB DAC hardware clock
     * before or during playback.
     */
    fun setClockSampleRate(ctx: Context, rateHz: Int): Boolean {
        if (Bus.rxUacEngineMode == UsbEngineMode.AndroidHal) return false
        val um = runCatching { ctx.getSystemService(UsbManager::class.java) }.getOrNull() ?: return false
        val dev = um.deviceList.values.firstOrNull { hasUsbAudioInterface(it) && um.hasPermission(it) } ?: return false
        val info = inspectAttachedDevices(ctx).firstOrNull { it.usbKey == usbDeviceKey(dev) }?.descriptorInfo ?: return false
        if (!info.isUac2 || info.clockSourceIds.isEmpty()) return false

        val clockId = info.clockSourceIds.first()
        var conn: UsbDeviceConnection? = null
        return try {
            conn = um.openDevice(dev) ?: return false
            val buf = byteArrayOf(
                (rateHz and 0xFF).toByte(),
                ((rateHz ushr 8) and 0xFF).toByte(),
                ((rateHz ushr 16) and 0xFF).toByte(),
                ((rateHz ushr 24) and 0xFF).toByte()
            )
            val rc = conn.controlTransfer(
                0x21, // Host-to-device | Class | Interface
                REQ_CUR_UAC2,
                (UAC2_CS_SAM_FREQ_CONTROL shl 8),
                (clockId shl 8) or info.acInterfaceNumber,
                buf,
                4,
                500
            )
            val ok = rc == 4
            if (ok) {
                Bus.rxUacStatus = "UAC2 Clock synced -> ${formatRateKHz(rateHz)}"
            }
            ok
        } catch (_: Throwable) {
            false
        } finally {
            try { conn?.close() } catch (_: Throwable) {}
        }
    }

    /**
     * Sends UAC Feature Unit hardware mute command over USB control endpoint.
     */
    fun setHardwareMute(ctx: Context, muted: Boolean): Boolean {
        if (Bus.rxUacEngineMode == UsbEngineMode.AndroidHal) return false
        val um = runCatching { ctx.getSystemService(UsbManager::class.java) }.getOrNull() ?: return false
        val dev = um.deviceList.values.firstOrNull { hasUsbAudioInterface(it) && um.hasPermission(it) } ?: return false
        val info = inspectAttachedDevices(ctx).firstOrNull { it.usbKey == usbDeviceKey(dev) }?.descriptorInfo ?: return false
        if (!info.featureHasMute || info.featureUnitIds.isEmpty()) return false

        val fuId = info.featureUnitIds.first()
        var conn: UsbDeviceConnection? = null
        return try {
            conn = um.openDevice(dev) ?: return false
            val buf = byteArrayOf(if (muted) 1 else 0)
            val req = if (info.isUac2) REQ_CUR_UAC2 else REQ_SET_CUR_UAC1
            val rc = conn.controlTransfer(
                0x21,
                req,
                (UAC_FU_MUTE_CONTROL shl 8),
                (fuId shl 8) or info.acInterfaceNumber,
                buf,
                1,
                400
            )
            rc == 1
        } catch (_: Throwable) {
            false
        } finally {
            try { conn?.close() } catch (_: Throwable) {}
        }
    }

    /**
     * Sends UAC Feature Unit hardware volume gain (0..100% mapped to -60 dB .. 0 dB in 1/256 dB Q8.8 steps).
     */
    fun setHardwareVolumePercent(ctx: Context, pct: Int): Boolean {
        if (Bus.rxUacEngineMode == UsbEngineMode.AndroidHal) return false
        val um = runCatching { ctx.getSystemService(UsbManager::class.java) }.getOrNull() ?: return false
        val dev = um.deviceList.values.firstOrNull { hasUsbAudioInterface(it) && um.hasPermission(it) } ?: return false
        val info = inspectAttachedDevices(ctx).firstOrNull { it.usbKey == usbDeviceKey(dev) }?.descriptorInfo ?: return false
        if (!info.featureHasVolume || info.featureUnitIds.isEmpty()) return false

        val fuId = info.featureUnitIds.first()
        val clamped = pct.coerceIn(0, 100)
        // Map 100% -> 0 dB (0x0000), 0% -> -64 dB (-16384 in Q8.8 1/256 dB units)
        val db = if (clamped >= 100) 0f else if (clamped <= 0) -64f else ((clamped - 100) * 0.60f)
        val q88 = (db * 256f).toInt().coerceIn(-32768, 0)
        var conn: UsbDeviceConnection? = null
        return try {
            conn = um.openDevice(dev) ?: return false
            val buf = byteArrayOf((q88 and 0xFF).toByte(), ((q88 ushr 8) and 0xFF).toByte())
            val req = if (info.isUac2) REQ_CUR_UAC2 else REQ_SET_CUR_UAC1
            val wIndex = (fuId shl 8) or info.acInterfaceNumber
            // Try master channel (0), and if needed channels 1 & 2
            val rc0 = conn.controlTransfer(0x21, req, (UAC_FU_VOLUME_CONTROL shl 8), wIndex, buf, 2, 400)
            if (rc0 == 2) return true
            val rc1 = conn.controlTransfer(0x21, req, (UAC_FU_VOLUME_CONTROL shl 8) or 1, wIndex, buf, 2, 400)
            val rc2 = conn.controlTransfer(0x21, req, (UAC_FU_VOLUME_CONTROL shl 8) or 2, wIndex, buf, 2, 400)
            rc1 == 2 || rc2 == 2
        } catch (_: Throwable) {
            false
        } finally {
            try { conn?.close() } catch (_: Throwable) {}
        }
    }

    private fun u24Le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16)

    private fun u32Le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)
}
