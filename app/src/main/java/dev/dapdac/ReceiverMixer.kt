package dev.dapdac

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.roundToInt
import kotlin.math.tanh

class ReceiverMixer(
    private val ctx: Context,
    private val onStatusChanged: (summary: String) -> Unit,
    private val onAllIdle: () -> Unit,
    private val onUsbDacUnpluggedPause: (() -> Unit)? = null
) {
    private class SourceSlot(
        val id: String,
        val label: String,
        val formatLabel: String,
        val closable: Closeable?
    ) {
        val queue = ArrayBlockingQueue<FloatArray>(32)
        @Volatile var level: Float = 0f
        @Volatile var active: Boolean = true
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sources = ConcurrentHashMap<String, SourceSlot>()
    private val mixerRunning = AtomicBoolean(false)
    private val directAbortRequested = AtomicBoolean(false)
    private val dsp = ReceiverDspEngine()
    @Volatile private var directActive = false
    @Volatile private var mixerThread: Thread? = null
    @Volatile private var mixerRate = 48000
    @Volatile private var lastUiPublishMs = 0L

    fun sourceCount(): Int = sources.size

    fun handleIncomingStream(
        id: String,
        label: String,
        dis: DataInputStream,
        closable: Closeable?,
        onHeaderReady: (() -> Unit)? = null
    ) {
        val magic = dis.readInt()
        val rate = dis.readInt().coerceIn(8000, 192000)
        val ch = dis.readInt().coerceIn(1, 2)
        val encRaw = try { dis.readInt() } catch (_: Throwable) { ENC_PCM_16 }
        val enc = when (encRaw) {
            ENC_PCM_24, ENC_PCM_FLOAT, ENC_FLAC, ENC_OPUS, ENC_AAC -> encRaw
            else -> ENC_PCM_16
        }
        if (magic != MAGIC) {
            try { closable?.close() } catch (_: Throwable) {}
            return
        }
        onHeaderReady?.invoke()

        if (sources.isEmpty() && Bus.rxAutoResetVolume) {
            try {
                val am = ctx.getSystemService(AudioManager::class.java)
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val target = maxOf(1, (max * 0.10f).roundToInt())
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            } catch (t: Throwable) {
                logCrash(ctx, t)
            }
        }

        val encLabel = when (enc) {
            ENC_PCM_24 -> "24-bit PCM"
            ENC_PCM_FLOAT -> "32-bit Float"
            ENC_FLAC -> "FLAC"
            ENC_OPUS -> "Opus"
            ENC_AAC -> "AAC"
            else -> "16-bit PCM"
        }
        val fmtLabel = "${formatRateKHz(rate)} · $encLabel"
        val slot = SourceSlot(id, label, fmtLabel, closable)
        sources[id] = slot
        Bus.rxSourceGains.putIfAbsent(id, 1f)
        Bus.rxSourceMutes.putIfAbsent(id, false)
        publishSources(force = true)

        val dspActive = ReceiverDspEngine.isAnyDspActive()
        val canUseDirect = Bus.rxDirectHal &&
            !dspActive &&
            sources.size == 1 &&
            !directActive &&
            (enc == ENC_PCM_16 || enc == ENC_PCM_24 || enc == ENC_PCM_FLOAT) &&
            !(Bus.rxSourceMutes[id] ?: false)

        if (canUseDirect) {
            try {
                runDirectPcm(slot, dis, rate, ch, enc)
            } finally {
                if (directAbortRequested.getAndSet(false) && slot.active) {
                    // Promoted to float mixer because a second source joined or DSP activated
                    ensureMixerThread(rate)
                    feedDecoderIntoSlot(slot, dis, rate, ch, enc)
                }
            }
        } else {
            if (directActive) {
                directAbortRequested.set(true)
            }
            ensureMixerThread(rate)
            feedDecoderIntoSlot(slot, dis, rate, ch, enc)
        }

        slot.active = false
        sources.remove(id)
        try { closable?.close() } catch (_: Throwable) {}
        publishSources(force = true)
        if (sources.isEmpty()) {
            Bus.audioInfo = ""
            TelemetryStore.updateRx(level = 0f, kbps = 0, info = "", waveform = FloatArray(32))
            onStatusChanged("")
            onAllIdle()
        }
    }

    private fun feedDecoderIntoSlot(
        slot: SourceSlot,
        dis: DataInputStream,
        rate: Int,
        ch: Int,
        enc: Int
    ) {
        val decoder = if (enc == ENC_FLAC || enc == ENC_OPUS || enc == ENC_AAC) AudioStreamDecoder(enc, rate, ch) else null
        try {
            if (enc == ENC_PCM_16 || enc == ENC_PCM_24 || enc == ENC_PCM_FLOAT) {
                val bps = when (enc) {
                    ENC_PCM_FLOAT -> 4
                    ENC_PCM_24 -> 3
                    else -> 2
                }
                val frameBytes = bps * ch
                val chunkBytes = (rate / 100) * frameBytes
                val buf = ByteArray(chunkBytes)
                while (slot.active) {
                    var got = 0
                    while (got < chunkBytes) {
                        val n = dis.read(buf, got, chunkBytes - got)
                        if (n < 0) return
                        got += n
                    }
                    val rawFloat = when (enc) {
                        ENC_PCM_FLOAT -> AudioSamples.pcmFloatBytesToFloatStereo(buf, got, ch)
                        ENC_PCM_24 -> AudioSamples.pcm24ToFloatStereo(buf, got, ch)
                        else -> AudioSamples.pcm16ToFloatStereo(buf, got, ch)
                    }
                    val targetRate = mixerRate
                    val outFloat = AudioSamples.resampleStereo(rawFloat, rate, targetRate)
                    slot.level = slot.level * 0.55f + AudioSamples.peakFloat(outFloat) * 0.45f
                    offerWithDropOldest(slot.queue, outFloat)
                }
            } else {
                val dec = decoder ?: return
                while (slot.active) {
                    val rawFloat = dec.readNextStereoFloat(dis) ?: continue
                    val outFloat = AudioSamples.resampleStereo(rawFloat, rate, mixerRate)
                    slot.level = slot.level * 0.55f + AudioSamples.peakFloat(outFloat) * 0.45f
                    offerWithDropOldest(slot.queue, outFloat)
                }
            }
        } catch (_: EOFException) {
        } catch (_: IOException) {
        } catch (t: Throwable) {
            logCrash(ctx, t)
        } finally {
            decoder?.close()
        }
    }

    private fun offerWithDropOldest(q: ArrayBlockingQueue<FloatArray>, item: FloatArray) {
        while (!q.offer(item)) {
            q.poll()
        }
    }

    private fun computeBufferFrames(
        rate: Int,
        burstFrames: Int,
        minFrames: Int,
        capacityFrames: Int
    ): Int {
        val desired = when (Bus.bufferMode) {
            BufferMode.UltraLow -> minFrames
            BufferMode.Auto -> maxOf(minFrames * 2, burstFrames * 3)
            BufferMode.Custom -> maxOf(minFrames, (rate.toLong() * Bus.customBufferMs / 1000L).toInt())
        }
        return desired.coerceIn(minFrames, maxOf(minFrames, capacityFrames))
    }

    private fun runDirectPcm(
        slot: SourceSlot,
        dis: DataInputStream,
        rate: Int,
        ch: Int,
        enc: Int
    ) {
        directActive = true
        val am = ctx.getSystemService(AudioManager::class.java)
        val mask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val bitDepth = when (enc) {
            ENC_PCM_FLOAT -> 32
            ENC_PCM_24 -> 24
            else -> 16
        }
        val wireBps = when (enc) {
            ENC_PCM_FLOAT -> 4
            ENC_PCM_24 -> 3
            else -> 2
        }
        val wireFrameBytes = wireBps * ch
        val burstFrames = maxOf(1, rate / 100)
        val chunkBytes = burstFrames * wireFrameBytes

        val selectedDev = AudioHalHelper.resolveTargetOutputDevice(ctx)
        var bpDevice: AudioDeviceInfo? = null
        var bpAttr: AudioMixerAttributes? = null
        if (Build.VERSION.SDK_INT >= 34 && enc != ENC_PCM_FLOAT) {
            val res = AudioHalHelper.tryEnableBitPerfect(am, rate, bitDepth, ch, selectedDev)
            if (res != null) {
                bpDevice = res.first
                bpAttr = res.second
            }
        }
        val activeOutputDev = bpDevice ?: selectedDev

        val trackEncoding = when {
            enc == ENC_PCM_FLOAT -> AudioFormat.ENCODING_PCM_FLOAT
            enc == ENC_PCM_24 && Build.VERSION.SDK_INT >= 31 -> AudioFormat.ENCODING_PCM_24BIT_PACKED
            enc == ENC_PCM_24 -> AudioFormat.ENCODING_PCM_FLOAT
            else -> AudioFormat.ENCODING_PCM_16BIT
        }
        val minBytes = AudioTrack.getMinBufferSize(rate, mask, trackEncoding)
        val trackFrameBytes = when (trackEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> 4 * ch
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3 * ch
            else -> 2 * ch
        }

        val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            ).build()
        var focusOk = false
        try {
            focusOk = am.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } catch (_: Throwable) {}

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setChannelMask(mask)
                    .setEncoding(trackEncoding)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBytes * 4, burstFrames * trackFrameBytes * 16))
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
            .build()

        var currentRoutedDev: AudioDeviceInfo? = activeOutputDev
        if (activeOutputDev != null) {
            try { track.preferredDevice = activeOutputDev } catch (_: Throwable) {}
        }
        AudioHalHelper.publishActiveOutput(activeOutputDev, bpAttr != null, ctx)

        var lastOutKey = Bus.rxOutputDeviceKey
        var lastAutoUsb = Bus.rxUsbDacAutoRoute
        val devCallback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                AudioHalHelper.inspectOutputHal(ctx)
                val nextDev = AudioHalHelper.resolveTargetOutputDevice(ctx)
                if (nextDev != null && nextDev.id != currentRoutedDev?.id) {
                    currentRoutedDev = nextDev
                    try { track.preferredDevice = nextDev } catch (_: Throwable) {}
                    AudioHalHelper.publishActiveOutput(nextDev, false, ctx)
                    if (Build.VERSION.SDK_INT >= 34 && AudioHalHelper.isUsbOutputDevice(nextDev)) {
                        directAbortRequested.set(true)
                    }
                }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                val removedIds = removedDevices.map { it.id }.toSet()
                val lostActiveUsb = currentRoutedDev?.let { it.id in removedIds && AudioHalHelper.isUsbOutputDevice(it) } == true
                AudioHalHelper.inspectOutputHal(ctx)
                if (lostActiveUsb) {
                    if (Build.VERSION.SDK_INT >= 34 && bpDevice != null) {
                        AudioHalHelper.clearBitPerfect(am, bpDevice)
                        bpDevice = null
                        bpAttr = null
                    }
                    val fallback = AudioHalHelper.resolveTargetOutputDevice(ctx)
                    currentRoutedDev = fallback
                    try { track.preferredDevice = fallback } catch (_: Throwable) {}
                    AudioHalHelper.publishActiveOutput(fallback, false, ctx)
                    if (Bus.rxUsbDacPauseOnUnplug) {
                        Bus.rxNote = "USB DAC unplugged — paused"
                        onUsbDacUnpluggedPause?.invoke()
                    }
                }
            }
        }
        try { am.registerAudioDeviceCallback(devCallback, mainHandler) } catch (_: Throwable) {}

        val minFrames = maxOf(minBytes / trackFrameBytes, 1)
        var lastMode = Bus.bufferMode
        var lastCustomMs = Bus.customBufferMs
        track.setBufferSizeInFrames(computeBufferFrames(rate, burstFrames, minFrames, track.bufferCapacityInFrames))

        fun latencyMs(): Int = (track.bufferSizeInFrames.toLong() * 1000 / rate).toInt()
        val halTag = if (bpAttr != null) "BIT_PERFECT HAL" else "Direct HAL"
        fun infoStr(drops: Int, under: Int): String =
            "${formatRateKHz(rate)} · $ch ch · $bitDepth-bit · $halTag · ${latencyMs()} ms · underruns $under · drops $drops"

        Bus.rxMediaPaused = false
        val initInfo = infoStr(0, 0)
        Bus.audioInfo = initInfo
        TelemetryStore.updateRx(info = initInfo)
        onStatusChanged("$rate Hz, $bitDepth-bit $halTag · ${latencyMs()} ms")

        val buf = ByteArray(chunkBytes)
        var lastUnder = 0
        var drops = 0
        var goodStreak = 0
        var shrinkAfter = 500
        var bytesSinceKbps = 0L
        var lastKbpsMs = System.currentTimeMillis()
        var lastWaveMs = 0L
        var rxLevelSmoothed = 0f
        var rxKbpsVal = 0
        try {
            track.play()
            while (slot.active && !directAbortRequested.get()) {
                if (!Bus.rxDirectHal || ReceiverDspEngine.isAnyDspActive()) {
                    directAbortRequested.set(true)
                    break
                }
                var got = 0
                while (got < chunkBytes) {
                    val n = dis.read(buf, got, chunkBytes - got)
                    if (n < 0) return
                    got += n
                }
                bytesSinceKbps += got
                val avail = try { dis.available() } catch (_: IOException) { 0 }
                if (avail > chunkBytes * 24) {
                    dis.skipBytes(chunkBytes)
                    drops++
                }
                val nowMs = System.currentTimeMillis()
                val peak = when (enc) {
                    ENC_PCM_FLOAT -> AudioSamples.peakPcmFloatBytes(buf, got)
                    ENC_PCM_24 -> AudioSamples.peakPcm24(buf, got)
                    else -> AudioSamples.peakPcm16(buf, got)
                }
                slot.level = slot.level * 0.5f + peak * 0.5f
                rxLevelSmoothed = slot.level
                if (nowMs - lastKbpsMs >= 500L) {
                    val elapsed = (nowMs - lastKbpsMs).coerceAtLeast(1L)
                    rxKbpsVal = ((bytesSinceKbps * 8L) / elapsed).toInt()
                    bytesSinceKbps = 0L
                    lastKbpsMs = nowMs
                }
                if (nowMs - lastWaveMs >= 45L) {
                    lastWaveMs = nowMs
                    val wave = when (enc) {
                        ENC_PCM_FLOAT -> AudioSamples.waveformPcmFloatBytes(buf, got)
                        ENC_PCM_24 -> AudioSamples.waveformPcm24(buf, got)
                        else -> AudioSamples.waveformPcm16(buf, got)
                    }
                    TelemetryStore.updateRx(
                        level = rxLevelSmoothed,
                        kbps = rxKbpsVal,
                        info = Bus.audioInfo,
                        waveform = wave
                    )
                }
                publishSources(force = false)

                if (enc == ENC_PCM_FLOAT) {
                    val floats = AudioSamples.pcmFloatBytesToFloatStereo(buf, got, ch)
                    track.write(floats, 0, floats.size, AudioTrack.WRITE_BLOCKING)
                } else if (trackEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                    val floats = AudioSamples.pcm24ToFloatStereo(buf, got, ch)
                    track.write(floats, 0, floats.size, AudioTrack.WRITE_BLOCKING)
                } else {
                    track.write(buf, 0, got)
                }

                val curMode = Bus.bufferMode
                val curCustomMs = Bus.customBufferMs
                if (curMode != lastMode || curCustomMs != lastCustomMs) {
                    lastMode = curMode
                    lastCustomMs = curCustomMs
                    track.setBufferSizeInFrames(computeBufferFrames(rate, burstFrames, minFrames, track.bufferCapacityInFrames))
                    Bus.audioInfo = infoStr(drops, lastUnder)
                    TelemetryStore.updateRx(info = Bus.audioInfo)
                    onStatusChanged("$rate Hz, $bitDepth-bit $halTag · ${latencyMs()} ms")
                }

                val curOutKey = Bus.rxOutputDeviceKey
                val curAutoUsb = Bus.rxUsbDacAutoRoute
                if (curOutKey != lastOutKey || curAutoUsb != lastAutoUsb) {
                    lastOutKey = curOutKey
                    lastAutoUsb = curAutoUsb
                    val nextDev = AudioHalHelper.resolveTargetOutputDevice(ctx)
                    currentRoutedDev = nextDev
                    try { track.preferredDevice = nextDev } catch (_: Throwable) {}
                    AudioHalHelper.publishActiveOutput(nextDev, false, ctx)
                }

                val u = track.underrunCount
                if (curMode == BufferMode.Auto) {
                    if (u != lastUnder) {
                        lastUnder = u; goodStreak = 0; shrinkAfter = minOf(shrinkAfter * 2, 6000)
                        val cur = track.bufferSizeInFrames
                        val grown = minOf(cur + burstFrames * 2, track.bufferCapacityInFrames)
                        if (grown > cur) track.setBufferSizeInFrames(grown)
                        Bus.audioInfo = infoStr(drops, u) + " (grew)"
                        TelemetryStore.updateRx(info = Bus.audioInfo)
                    } else if (++goodStreak > shrinkAfter) {
                        goodStreak = 0
                        val cur = track.bufferSizeInFrames
                        val smaller = maxOf(cur - burstFrames, minFrames)
                        if (smaller < cur) {
                            track.setBufferSizeInFrames(smaller)
                            Bus.audioInfo = infoStr(drops, lastUnder)
                            TelemetryStore.updateRx(info = Bus.audioInfo)
                        }
                    }
                } else if (u != lastUnder) {
                    lastUnder = u
                    Bus.audioInfo = infoStr(drops, u)
                    TelemetryStore.updateRx(info = Bus.audioInfo)
                }
            }
        } catch (_: EOFException) {
        } catch (_: IOException) {
        } catch (t: Throwable) {
            logCrash(ctx, t)
        } finally {
            directActive = false
            try { am.unregisterAudioDeviceCallback(devCallback) } catch (_: Throwable) {}
            try { track.stop(); track.release() } catch (_: Throwable) {}
            if (Build.VERSION.SDK_INT >= 34 && bpDevice != null) {
                AudioHalHelper.clearBitPerfect(am, bpDevice)
            }
            if (focusOk) {
                try { am.abandonAudioFocusRequest(focusRequest) } catch (_: Throwable) {}
            }
            AudioHalHelper.publishActiveOutput(null, false, null)
        }
    }

    private fun ensureMixerThread(preferredRate: Int) {
        if (mixerRunning.compareAndSet(false, true)) {
            val targetDev = AudioHalHelper.resolveTargetOutputDevice(ctx)
            mixerRate = AudioHalHelper.pickBestMixerSampleRate(preferredRate, targetDev)
            mixerThread = thread(name = "rx-float-mixer") {
                runFloatMixerLoop()
            }
        }
    }

    private fun runFloatMixerLoop() {
        var waitTicks = 0
        while (directActive && waitTicks < 100) {
            waitTicks++
            try { Thread.sleep(10) } catch (_: InterruptedException) { return }
        }
        val rate = mixerRate
        val am = ctx.getSystemService(AudioManager::class.java)
        val ch = 2
        val burstFrames = maxOf(1, rate / 100)
        val minBytes = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
        val frameBytes = 4 * ch

        val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            ).build()
        var focusOk = false
        try {
            focusOk = am.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } catch (_: Throwable) {}

        val perfMode = if (Bus.bufferMode == BufferMode.UltraLow) {
            AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
        } else {
            AudioTrack.PERFORMANCE_MODE_NONE
        }
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBytes * 4, burstFrames * frameBytes * 16))
            .setPerformanceMode(perfMode)
            .build()

        var currentRoutedDev = AudioHalHelper.resolveTargetOutputDevice(ctx)
        if (currentRoutedDev != null) {
            try { track.preferredDevice = currentRoutedDev } catch (_: Throwable) {}
        }
        AudioHalHelper.publishActiveOutput(currentRoutedDev, false, ctx)

        var lastOutKey = Bus.rxOutputDeviceKey
        var lastAutoUsb = Bus.rxUsbDacAutoRoute
        val devCallback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                AudioHalHelper.inspectOutputHal(ctx)
                val nextDev = AudioHalHelper.resolveTargetOutputDevice(ctx)
                if (nextDev != null && nextDev.id != currentRoutedDev?.id) {
                    currentRoutedDev = nextDev
                    try { track.preferredDevice = nextDev } catch (_: Throwable) {}
                    AudioHalHelper.publishActiveOutput(nextDev, false, ctx)
                }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                val removedIds = removedDevices.map { it.id }.toSet()
                val lostActiveUsb = currentRoutedDev?.let { it.id in removedIds && AudioHalHelper.isUsbOutputDevice(it) } == true
                AudioHalHelper.inspectOutputHal(ctx)
                if (lostActiveUsb) {
                    val fallback = AudioHalHelper.resolveTargetOutputDevice(ctx)
                    currentRoutedDev = fallback
                    try { track.preferredDevice = fallback } catch (_: Throwable) {}
                    AudioHalHelper.publishActiveOutput(fallback, false, ctx)
                    if (Bus.rxUsbDacPauseOnUnplug) {
                        Bus.rxNote = "USB DAC unplugged — paused"
                        onUsbDacUnpluggedPause?.invoke()
                    }
                }
            }
        }
        try { am.registerAudioDeviceCallback(devCallback, mainHandler) } catch (_: Throwable) {}

        val minFrames = maxOf(minBytes / frameBytes, 1)
        var lastMode = Bus.bufferMode
        var lastCustomMs = Bus.customBufferMs
        track.setBufferSizeInFrames(computeBufferFrames(rate, burstFrames, minFrames, track.bufferCapacityInFrames))

        fun latencyMs(): Int = (track.bufferSizeInFrames.toLong() * 1000 / rate).toInt()
        fun infoStr(under: Int): String {
            val count = sources.size
            val dspTag = if (ReceiverDspEngine.isAnyDspActive()) " · DSP" else ""
            val modeTag = if (count > 1) "Mixer ($count sources)" else "Float output"
            return "${formatRateKHz(rate)} · $modeTag$dspTag · ${latencyMs()} ms · underruns $under"
        }

        Bus.rxMediaPaused = false
        Bus.audioInfo = infoStr(0)
        TelemetryStore.updateRx(info = Bus.audioInfo)
        onStatusChanged("$rate Hz · ${latencyMs()} ms")

        val mixBuf = FloatArray(burstFrames * 2)
        val leftovers = HashMap<String, FloatArray>()
        val leftoverPos = HashMap<String, Int>()
        var lastUnder = 0
        var goodStreak = 0
        var shrinkAfter = 500
        var emptyTicks = 0

        try {
            track.play()
            while (mixerRunning.get()) {
                if (sources.isEmpty()) {
                    emptyTicks++
                    if (emptyTicks > 25) break
                    Thread.sleep(10)
                    continue
                }
                emptyTicks = 0
                java.util.Arrays.fill(mixBuf, 0f)
                var hadAudio = false

                for ((id, slot) in sources) {
                    val muted = Bus.rxSourceMutes[id] ?: false
                    val gain = if (muted) 0f else (Bus.rxSourceGains[id] ?: 1f)
                    var outPos = 0
                    while (outPos < mixBuf.size) {
                        var cur = leftovers[id]
                        var curPos = leftoverPos[id] ?: 0
                        if (cur == null || curPos >= cur.size) {
                            cur = slot.queue.poll()
                            curPos = 0
                            if (cur == null) break
                            leftovers[id] = cur
                        }
                        val availFloats = cur.size - curPos
                        val take = minOf(availFloats, mixBuf.size - outPos)
                        if (gain > 0f) {
                            for (i in 0 until take) {
                                mixBuf[outPos + i] += cur[curPos + i] * gain
                            }
                            hadAudio = true
                        }
                        curPos += take
                        leftoverPos[id] = curPos
                        if (curPos >= cur.size) {
                            leftovers.remove(id)
                            leftoverPos.remove(id)
                        }
                        outPos += take
                    }
                }

                if (!hadAudio) {
                    Thread.sleep(5)
                    continue
                }

                dsp.processStereoFloat(mixBuf, mixBuf.size, rate)

                val peak = AudioSamples.peakFloat(mixBuf)
                val levelSmoothed = TelemetryStore.rxTelemetry.value.level * 0.5f + peak * 0.5f
                val wave = AudioSamples.waveformFloat(mixBuf)
                val kbps = ((rate.toLong() * 32L * 2L) / 1000L).toInt()
                TelemetryStore.updateRx(
                    level = levelSmoothed,
                    kbps = kbps,
                    info = Bus.audioInfo,
                    waveform = wave
                )
                publishSources(force = false)

                track.write(mixBuf, 0, mixBuf.size, AudioTrack.WRITE_BLOCKING)

                val curMode = Bus.bufferMode
                val curCustomMs = Bus.customBufferMs
                if (curMode != lastMode || curCustomMs != lastCustomMs) {
                    lastMode = curMode
                    lastCustomMs = curCustomMs
                    track.setBufferSizeInFrames(computeBufferFrames(rate, burstFrames, minFrames, track.bufferCapacityInFrames))
                    Bus.audioInfo = infoStr(lastUnder)
                    TelemetryStore.updateRx(info = Bus.audioInfo)
                    onStatusChanged("${formatRateKHz(rate)} · ${latencyMs()} ms")
                }

                val curOutKey = Bus.rxOutputDeviceKey
                val curAutoUsb = Bus.rxUsbDacAutoRoute
                if (curOutKey != lastOutKey || curAutoUsb != lastAutoUsb) {
                    lastOutKey = curOutKey
                    lastAutoUsb = curAutoUsb
                    val nextDev = AudioHalHelper.resolveTargetOutputDevice(ctx)
                    currentRoutedDev = nextDev
                    try { track.preferredDevice = nextDev } catch (_: Throwable) {}
                    AudioHalHelper.publishActiveOutput(nextDev, false, ctx)
                }

                val u = track.underrunCount
                if (curMode == BufferMode.Auto) {
                    if (u != lastUnder) {
                        lastUnder = u; goodStreak = 0; shrinkAfter = minOf(shrinkAfter * 2, 6000)
                        val cur = track.bufferSizeInFrames
                        val grown = minOf(cur + burstFrames * 2, track.bufferCapacityInFrames)
                        if (grown > cur) track.setBufferSizeInFrames(grown)
                        Bus.audioInfo = infoStr(u) + " (grew)"
                        TelemetryStore.updateRx(info = Bus.audioInfo)
                    } else if (++goodStreak > shrinkAfter) {
                        goodStreak = 0
                        val cur = track.bufferSizeInFrames
                        val smaller = maxOf(cur - burstFrames, minFrames)
                        if (smaller < cur) {
                            track.setBufferSizeInFrames(smaller)
                            Bus.audioInfo = infoStr(lastUnder)
                            TelemetryStore.updateRx(info = Bus.audioInfo)
                        }
                    }
                } else if (u != lastUnder) {
                    lastUnder = u
                    Bus.audioInfo = infoStr(u)
                    TelemetryStore.updateRx(info = Bus.audioInfo)
                }
            }
        } catch (_: InterruptedException) {
        } catch (t: Throwable) {
            logCrash(ctx, t)
        } finally {
            mixerRunning.set(false)
            TelemetryStore.updateRx(level = 0f, kbps = 0, waveform = FloatArray(32))
            try { am.unregisterAudioDeviceCallback(devCallback) } catch (_: Throwable) {}
            try { track.stop(); track.release() } catch (_: Throwable) {}
            if (focusOk) {
                try { am.abandonAudioFocusRequest(focusRequest) } catch (_: Throwable) {}
            }
            AudioHalHelper.publishActiveOutput(null, false, null)
        }
    }

    private fun publishSources(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastUiPublishMs < 60) return
        lastUiPublishMs = now
        val snapshot = sources.values.map { s ->
            RxSourceUi(
                id = s.id,
                label = s.label,
                formatLabel = s.formatLabel,
                gain = Bus.rxSourceGains[s.id] ?: 1f,
                muted = Bus.rxSourceMutes[s.id] ?: false,
                level = s.level
            )
        }.sortedBy { it.label }
        mainHandler.post {
            val list = Bus.rxSources
            val targetIds = snapshot.map { it.id }.toSet()
            list.removeAll { it.id !in targetIds }
            snapshot.forEachIndexed { targetIdx, item ->
                val curIdx = list.indexOfFirst { it.id == item.id }
                if (curIdx >= 0) {
                    list[curIdx] = item
                } else if (targetIdx <= list.size) {
                    list.add(targetIdx, item)
                } else {
                    list.add(item)
                }
            }
        }
    }

    fun stopAll() {
        mixerRunning.set(false)
        directAbortRequested.set(true)
        for (slot in sources.values) {
            slot.active = false
            try { slot.closable?.close() } catch (_: Throwable) {}
        }
        sources.clear()
        try { mixerThread?.interrupt() } catch (_: Throwable) {}
        mixerThread = null
        Bus.audioInfo = ""
        TelemetryStore.resetRx()
        publishSources(force = true)
    }
}
