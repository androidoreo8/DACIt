package dev.dapdac

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Live Android microphone capture engine supporting AEC, Noise Suppression, AGC,
 * software gain (0..200%), mute, mono/stereo capture, and PCM/Opus/AAC encoding.
 */
class MicCaptureEngine(
    private val ctx: Context
) {
    data class MicSessionConfig(
        val requestedCodec: CodecMode,
        val sampleRate: Int,
        val channels: Int,
        val bitrate: Int,
        val useVoiceSource: Boolean,
        val echoCancel: Boolean,
        val noiseSuppress: Boolean,
        val agc: Boolean
    )

    data class OpenedMic(
        val record: AudioRecord,
        val sampleRate: Int,
        val channels: Int,
        val wireEncoding: Int,
        val encoder: AudioStreamEncoder?,
        val aec: AcousticEchoCanceler?,
        val ns: NoiseSuppressor?,
        val agc: AutomaticGainControl?
    ) {
        fun close() {
            try { aec?.release() } catch (_: Throwable) {}
            try { ns?.release() } catch (_: Throwable) {}
            try { agc?.release() } catch (_: Throwable) {}
            try { encoder?.close() } catch (_: Throwable) {}
            try { record.stop() } catch (_: Throwable) {}
            try { record.release() } catch (_: Throwable) {}
        }
    }

    @SuppressLint("MissingPermission")
    fun open(cfg: MicSessionConfig): OpenedMic {
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("RECORD_AUDIO permission required for microphone streaming")
        }

        val audioSource = if (cfg.useVoiceSource) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.MIC
        }

        val ratesToTry = buildList {
            when (cfg.requestedCodec) {
                CodecMode.OPUS -> {
                    add(if (cfg.sampleRate in listOf(16000, 24000, 48000)) cfg.sampleRate else 48000)
                    add(48000)
                    add(16000)
                }
                CodecMode.AAC -> {
                    add(cfg.sampleRate.coerceAtMost(48000))
                    add(48000)
                    add(44100)
                }
                else -> {
                    add(cfg.sampleRate)
                    add(48000)
                    add(44100)
                }
            }
        }.distinct()

        val channelChoices = if (cfg.channels == 1) listOf(1) else listOf(2, 1)
        var rec: AudioRecord? = null
        var actualRate = 48000
        var actualCh = 1
        var lastError: Throwable? = null

        outer@ for (ch in channelChoices) {
            val mask = if (ch == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
            for (r in ratesToTry) {
                try {
                    val minBuf = AudioRecord.getMinBufferSize(r, mask, AudioFormat.ENCODING_PCM_16BIT)
                    if (minBuf <= 0) continue
                    val targetBuf = maxOf(minBuf, (r / 50) * ch * 2 * 4)
                    val candidate = AudioRecord(
                        audioSource,
                        r,
                        mask,
                        AudioFormat.ENCODING_PCM_16BIT,
                        targetBuf
                    )
                    if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                        rec = candidate
                        actualRate = r
                        actualCh = ch
                        break@outer
                    }
                    candidate.release()
                } catch (t: Throwable) {
                    lastError = t
                }
            }
        }

        val initialized = rec ?: throw IOException(
            "Microphone unavailable: ${lastError?.message ?: "unsupported format"}"
        )

        var aec: AcousticEchoCanceler? = null
        var ns: NoiseSuppressor? = null
        var agc: AutomaticGainControl? = null
        val sid = initialized.audioSessionId

        if (cfg.echoCancel && AcousticEchoCanceler.isAvailable()) {
            aec = runCatching {
                AcousticEchoCanceler.create(sid)?.apply { enabled = true }
            }.getOrNull()
        }
        if (cfg.noiseSuppress && NoiseSuppressor.isAvailable()) {
            ns = runCatching {
                NoiseSuppressor.create(sid)?.apply { enabled = true }
            }.getOrNull()
        }
        if (cfg.agc && AutomaticGainControl.isAvailable()) {
            agc = runCatching {
                AutomaticGainControl.create(sid)?.apply { enabled = true }
            }.getOrNull()
        }

        var encoder: AudioStreamEncoder? = null
        val wireEnc = when (cfg.requestedCodec) {
            CodecMode.OPUS, CodecMode.AAC -> {
                val enc = runCatching {
                    AudioStreamEncoder(cfg.requestedCodec, actualRate, actualCh, cfg.bitrate.coerceIn(24000, 320000))
                }.getOrNull()
                if (enc != null) {
                    encoder = enc
                    enc.encodingCode
                } else {
                    ENC_PCM_16
                }
            }
            else -> ENC_PCM_16
        }

        return OpenedMic(
            record = initialized,
            sampleRate = actualRate,
            channels = actualCh,
            wireEncoding = wireEnc,
            encoder = encoder,
            aec = aec,
            ns = ns,
            agc = agc
        )
    }

    fun buildStreamHeader(rate: Int, channels: Int, wireEncoding: Int): ByteArray =
        ByteBuffer.allocate(16)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(MAGIC)
            .putInt(rate)
            .putInt(channels)
            .putInt(wireEncoding)
            .array()

    fun pump(
        mic: OpenedMic,
        codecLabel: String,
        protoLabel: String,
        isAlive: () -> Boolean,
        isMuted: () -> Boolean,
        gainPct: () -> Int,
        emitBytes: (ByteArray, Int) -> Unit,
        onStatusLine: ((String) -> Unit)? = null
    ) {
        val frameBytes = mic.channels * 2
        // 10 ms capture frames for crisp low-latency uplink
        val chunkBytes = maxOf(frameBytes * 64, (mic.sampleRate / 100) * frameBytes)
        val pcmBuf = ByteArray(chunkBytes)
        val bufferMs = (chunkBytes * 1000f) / (mic.sampleRate * frameBytes).toFloat()

        mic.record.startRecording()
        var ptsUs = 0L
        var bytesSince = 0L
        var lastKbpsMs = System.currentTimeMillis()
        var lastUiMs = 0L
        var smoothedLevel = 0f

        while (isAlive()) {
            val n = mic.record.read(pcmBuf, 0, pcmBuf.size, AudioRecord.READ_BLOCKING)
            if (n < 0) {
                if (n == AudioRecord.ERROR_INVALID_OPERATION || n == AudioRecord.ERROR_DEAD_OBJECT) break
                try { Thread.sleep(2) } catch (_: InterruptedException) { break }
                continue
            }
            if (n == 0) continue

            val muted = isMuted()
            val gain = gainPct().coerceIn(0, 200) / 100f
            applyGainOrMutePcm16(pcmBuf, n, muted, gain)

            if (mic.encoder != null) {
                mic.encoder.encodePcm16(pcmBuf, n, ptsUs) { pkt ->
                    emitBytes(pkt, pkt.size)
                    bytesSince += pkt.size
                }
                val frames = n / frameBytes
                ptsUs += (frames * 1_000_000L) / mic.sampleRate
            } else {
                emitBytes(pcmBuf, n)
                bytesSince += n
            }

            val nowMs = System.currentTimeMillis()
            if (nowMs - lastUiMs >= 45L) {
                lastUiMs = nowMs
                val peak = if (muted) 0f else AudioSamples.peakPcm16(pcmBuf, n)
                smoothedLevel = smoothedLevel * 0.55f + peak * 0.45f
                val wave = if (muted) FloatArray(32) else AudioSamples.waveformPcm16(pcmBuf, n)
                TelemetryStore.updateMic(
                    level = smoothedLevel,
                    waveform = wave,
                    bufferMs = bufferMs.toInt()
                )
            }

            if (nowMs - lastKbpsMs >= 500L) {
                val elapsed = (nowMs - lastKbpsMs).coerceAtLeast(1L)
                val kbps = ((bytesSince * 8L) / elapsed).toInt()
                val info = "${formatRateKHz(mic.sampleRate)} · ${if (mic.channels == 1) "Mono" else "Stereo"} · $codecLabel · $protoLabel"
                TelemetryStore.updateMic(
                    kbps = kbps,
                    info = if (muted) "$info · Muted" else info,
                    bufferMs = bufferMs.toInt()
                )
                onStatusLine?.invoke(info)
                bytesSince = 0L
                lastKbpsMs = nowMs
            }
        }
    }

    private fun applyGainOrMutePcm16(buf: ByteArray, len: Int, muted: Boolean, gain: Float) {
        if (muted) {
            java.util.Arrays.fill(buf, 0, len, 0)
            return
        }
        if (gain in 0.99f..1.01f) return
        var i = 0
        while (i + 1 < len) {
            val s = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort().toInt()
            val v = (s * gain).roundToInt().coerceIn(-32768, 32767)
            buf[i] = (v and 0xFF).toByte()
            buf[i + 1] = ((v shr 8) and 0xFF).toByte()
            i += 2
        }
    }
}
