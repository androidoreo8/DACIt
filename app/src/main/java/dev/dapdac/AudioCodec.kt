package dev.dapdac

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.io.DataInputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Framed packet encoder for Opus and AAC-LC over TCP / USB / Bluetooth SPP.
 * Packet wire format: [len: Int][payload bytes]
 * - len < 0 : (-len) bytes of codec config (CSD-0)
 * - len > 0 : compressed audio access unit bytes
 */
class AudioStreamEncoder(
    requestedCodec: CodecMode,
    val rate: Int,
    private val ch: Int,
    private val bitrate: Int
) {
    val encodingCode: Int
    private val codec: MediaCodec
    private var started = false

    init {
        var encCode = when (requestedCodec) {
            CodecMode.FLAC -> ENC_FLAC
            CodecMode.OPUS -> ENC_OPUS
            else -> ENC_AAC
        }
        var mc = tryCreateEncoder(encCode, rate, ch, bitrate)
        if (mc == null && encCode == ENC_OPUS) {
            encCode = ENC_AAC
            mc = tryCreateEncoder(encCode, rate, ch, bitrate)
        }
        encodingCode = encCode
        codec = mc ?: throw IllegalStateException(
            if (requestedCodec == CodecMode.FLAC) "FLAC encoder unavailable on this device at $rate Hz"
            else "No audio encoder available for $requestedCodec at $rate Hz"
        )
        codec.start()
        started = true
    }

    private fun tryCreateEncoder(encCode: Int, sampleRate: Int, channels: Int, bitRate: Int): MediaCodec? {
        val mime = when (encCode) {
            ENC_FLAC -> MediaFormat.MIMETYPE_AUDIO_FLAC
            ENC_OPUS -> MediaFormat.MIMETYPE_AUDIO_OPUS
            else -> MediaFormat.MIMETYPE_AUDIO_AAC
        }
        return try {
            val fmt = MediaFormat.createAudioFormat(mime, sampleRate, channels).apply {
                when (encCode) {
                    ENC_FLAC -> {
                        setInteger(MediaFormat.KEY_FLAC_COMPRESSION_LEVEL, 5)
                        setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32768)
                    }
                    ENC_AAC -> {
                        setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
                    }
                    else -> {
                        setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
                    }
                }
            }
            MediaCodec.createEncoderByType(mime).apply {
                configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun encodePcm16(pcmBytes: ByteArray, len: Int, ptsUs: Long, emitPacket: (ByteArray) -> Unit) {
        if (!started || len <= 0) return
        var offset = 0
        while (offset < len) {
            val inIdx = codec.dequeueInputBuffer(5000)
            if (inIdx < 0) {
                drainOutput(emitPacket)
                continue
            }
            val buf = codec.getInputBuffer(inIdx) ?: break
            buf.clear()
            val chunk = minOf(len - offset, buf.remaining())
            buf.put(pcmBytes, offset, chunk)
            codec.queueInputBuffer(inIdx, 0, chunk, ptsUs, 0)
            offset += chunk
            drainOutput(emitPacket)
        }
    }

    private fun drainOutput(emitPacket: (ByteArray) -> Unit) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIdx = codec.dequeueOutputBuffer(info, 0)
            if (outIdx < 0) break
            try {
                val buf = codec.getOutputBuffer(outIdx)
                if (buf != null && info.size > 0) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    val payloadLen = info.size
                    val packet = ByteArray(4 + payloadLen)
                    val headerVal = if (isConfig) -payloadLen else payloadLen
                    ByteBuffer.wrap(packet, 0, 4).order(ByteOrder.BIG_ENDIAN).putInt(headerVal)
                    buf.get(packet, 4, payloadLen)
                    emitPacket(packet)
                }
            } finally {
                codec.releaseOutputBuffer(outIdx, false)
            }
        }
    }

    fun close() {
        if (started) {
            try { codec.stop() } catch (_: Throwable) {}
        }
        try { codec.release() } catch (_: Throwable) {}
        started = false
    }
}

class AudioStreamDecoder(
    private val encodingCode: Int,
    private val rate: Int,
    private val ch: Int
) {
    private var codec: MediaCodec? = null
    private var started = false
    private val info = MediaCodec.BufferInfo()
    private var ptsUs = 0L

    private fun ensureConfigured(csd0: ByteArray?) {
        if (started) return
        val mime = when (encodingCode) {
            ENC_FLAC -> MediaFormat.MIMETYPE_AUDIO_FLAC
            ENC_OPUS -> MediaFormat.MIMETYPE_AUDIO_OPUS
            else -> MediaFormat.MIMETYPE_AUDIO_AAC
        }
        val fmt = MediaFormat.createAudioFormat(mime, rate, ch).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32768)
            if (csd0 != null && csd0.isNotEmpty()) {
                setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
            }
        }
        val dec = MediaCodec.createDecoderByType(mime)
        dec.configure(fmt, null, null, 0)
        dec.start()
        codec = dec
        started = true
    }

    fun readNextStereoFloat(dis: DataInputStream): FloatArray? {
        val len = dis.readInt()
        if (len == 0) return null
        if (len < 0) {
            val cfgLen = -len
            if (cfgLen > 65536) throw EOFException("Invalid codec config length: $cfgLen")
            val csd = ByteArray(cfgLen)
            dis.readFully(csd)
            if (!started) ensureConfigured(csd)
            return null
        }
        if (len > 131072) throw EOFException("Invalid audio frame length: $len")
        val frame = ByteArray(len)
        dis.readFully(frame)
        if (!started) ensureConfigured(null)
        val dec = codec ?: return null

        val inIdx = dec.dequeueInputBuffer(10_000)
        if (inIdx >= 0) {
            val inBuf = dec.getInputBuffer(inIdx)
            if (inBuf != null) {
                inBuf.clear()
                inBuf.put(frame, 0, minOf(frame.size, inBuf.remaining()))
                dec.queueInputBuffer(inIdx, 0, minOf(frame.size, inBuf.capacity()), ptsUs, 0)
                ptsUs += 20_000L
            }
        }

        val chunks = ArrayList<FloatArray>()
        var totalFloats = 0
        while (true) {
            val outIdx = dec.dequeueOutputBuffer(info, 0)
            if (outIdx < 0) break
            try {
                val outBuf = dec.getOutputBuffer(outIdx)
                if (outBuf != null && info.size > 0) {
                    outBuf.position(info.offset)
                    outBuf.limit(info.offset + info.size)
                    val pcm = ByteArray(info.size)
                    outBuf.get(pcm)
                    val floats = AudioSamples.pcm16ToFloatStereo(pcm, pcm.size, ch)
                    chunks.add(floats)
                    totalFloats += floats.size
                }
            } finally {
                dec.releaseOutputBuffer(outIdx, false)
            }
        }
        if (totalFloats == 0) return null
        if (chunks.size == 1) return chunks[0]
        val merged = FloatArray(totalFloats)
        var pos = 0
        for (c in chunks) {
            System.arraycopy(c, 0, merged, pos, c.size)
            pos += c.size
        }
        return merged
    }

    fun close() {
        if (started) {
            try { codec?.stop() } catch (_: Throwable) {}
        }
        try { codec?.release() } catch (_: Throwable) {}
        codec = null
        started = false
    }
}

object AudioSamples {
    fun pcm16ToFloatStereo(bytes: ByteArray, len: Int, ch: Int): FloatArray {
        val frames = len / (2 * ch)
        val out = FloatArray(frames * 2)
        var bi = 0
        var fi = 0
        if (ch == 1) {
            repeat(frames) {
                val lo = bytes[bi].toInt() and 0xFF
                val hi = bytes[bi + 1].toInt()
                val s = ((hi shl 8) or lo).toShort().toFloat() / 32768f
                out[fi] = s
                out[fi + 1] = s
                bi += 2
                fi += 2
            }
        } else {
            repeat(frames) {
                val l = ((bytes[bi + 1].toInt() shl 8) or (bytes[bi].toInt() and 0xFF)).toShort().toFloat() / 32768f
                val r = ((bytes[bi + 3].toInt() shl 8) or (bytes[bi + 2].toInt() and 0xFF)).toShort().toFloat() / 32768f
                out[fi] = l
                out[fi + 1] = r
                bi += 4
                fi += 2
            }
        }
        return out
    }

    fun pcm24ToFloatStereo(bytes: ByteArray, len: Int, ch: Int): FloatArray {
        val frames = len / (3 * ch)
        val out = FloatArray(frames * 2)
        var bi = 0
        var fi = 0
        if (ch == 1) {
            repeat(frames) {
                val s24 = ((bytes[bi + 2].toInt() shl 16) or
                    ((bytes[bi + 1].toInt() and 0xFF) shl 8) or
                    (bytes[bi].toInt() and 0xFF))
                val s = s24.toFloat() / 8388608f
                out[fi] = s
                out[fi + 1] = s
                bi += 3
                fi += 2
            }
        } else {
            repeat(frames) {
                val l24 = ((bytes[bi + 2].toInt() shl 16) or
                    ((bytes[bi + 1].toInt() and 0xFF) shl 8) or
                    (bytes[bi].toInt() and 0xFF))
                val r24 = ((bytes[bi + 5].toInt() shl 16) or
                    ((bytes[bi + 4].toInt() and 0xFF) shl 8) or
                    (bytes[bi + 3].toInt() and 0xFF))
                out[fi] = l24.toFloat() / 8388608f
                out[fi + 1] = r24.toFloat() / 8388608f
                bi += 6
                fi += 2
            }
        }
        return out
    }

    fun floatToPcm24Packed(floats: FloatArray, count: Int, outBytes: ByteArray): Int {
        var bi = 0
        for (i in 0 until count) {
            val v = floats[i].coerceIn(-1f, 0.999999f)
            val s24 = (v * 8388607f).toInt().coerceIn(-8388608, 8388607)
            outBytes[bi] = (s24 and 0xFF).toByte()
            outBytes[bi + 1] = ((s24 shr 8) and 0xFF).toByte()
            outBytes[bi + 2] = ((s24 shr 16) and 0xFF).toByte()
            bi += 3
        }
        return bi
    }

    /** Packs 24-bit little-endian PCM [b0,b1,b2] into bit-exact 32-bit LE integer [0,b0,b1,b2]. */
    fun pcm24ToInt32Le(bytes: ByteArray, len: Int, outBytes: ByteArray): Int {
        val samples = len / 3
        var src = 0
        var dst = 0
        repeat(samples) {
            outBytes[dst] = 0
            outBytes[dst + 1] = bytes[src]
            outBytes[dst + 2] = bytes[src + 1]
            outBytes[dst + 3] = bytes[src + 2]
            src += 3
            dst += 4
        }
        return dst
    }

    fun resampleStereo(input: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
        if (srcRate == dstRate || input.size < 4) return input
        val srcFrames = input.size / 2
        val dstFrames = maxOf(1, (srcFrames.toLong() * dstRate / srcRate).toInt())
        val out = FloatArray(dstFrames * 2)
        val ratio = (srcFrames - 1).toDouble() / maxOf(1, dstFrames - 1).toDouble()
        for (i in 0 until dstFrames) {
            val pos = i * ratio
            val idx0 = pos.toInt().coerceIn(0, srcFrames - 1)
            val idx1 = minOf(idx0 + 1, srcFrames - 1)
            val frac = (pos - idx0).toFloat()
            val s0 = idx0 * 2
            val s1 = idx1 * 2
            val di = i * 2
            out[di] = input[s0] + (input[s1] - input[s0]) * frac
            out[di + 1] = input[s0 + 1] + (input[s1 + 1] - input[s0 + 1]) * frac
        }
        return out
    }

    fun peakPcm16(bytes: ByteArray, len: Int): Float {
        var max = 0
        var i = 0
        while (i + 1 < len) {
            val s = ((bytes[i + 1].toInt() shl 8) or (bytes[i].toInt() and 0xFF)).toShort().toInt()
            val a = abs(s)
            if (a > max) max = a
            i += 2
        }
        return (max / 32768f).coerceIn(0f, 1f)
    }

    fun peakPcm24(bytes: ByteArray, len: Int): Float {
        var max = 0
        var i = 0
        while (i + 2 < len) {
            val s24 = ((bytes[i + 2].toInt() shl 16) or
                ((bytes[i + 1].toInt() and 0xFF) shl 8) or
                (bytes[i].toInt() and 0xFF))
            val a = abs(s24)
            if (a > max) max = a
            i += 3
        }
        return (max / 8388608f).coerceIn(0f, 1f)
    }

    fun pcmFloatBytesToFloatStereo(bytes: ByteArray, len: Int, ch: Int): FloatArray {
        val samples = len / 4
        val bb = ByteBuffer.wrap(bytes, 0, samples * 4).order(ByteOrder.LITTLE_ENDIAN)
        return if (ch == 1) {
            val out = FloatArray(samples * 2)
            var fi = 0
            repeat(samples) {
                val s = bb.getFloat().coerceIn(-1f, 1f)
                out[fi] = s
                out[fi + 1] = s
                fi += 2
            }
            out
        } else {
            val out = FloatArray(samples)
            for (i in 0 until samples) {
                out[i] = bb.getFloat().coerceIn(-1f, 1f)
            }
            out
        }
    }

    fun floatArrayToLeBytes(floats: FloatArray, count: Int, outBytes: ByteArray): Int {
        val bb = ByteBuffer.wrap(outBytes, 0, count * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            bb.putFloat(floats[i].coerceIn(-1f, 1f))
        }
        return count * 4
    }

    fun peakPcmFloatBytes(bytes: ByteArray, len: Int): Float {
        val samples = len / 4
        val bb = ByteBuffer.wrap(bytes, 0, samples * 4).order(ByteOrder.LITTLE_ENDIAN)
        var max = 0f
        repeat(samples) {
            val a = abs(bb.getFloat())
            if (a > max) max = a
        }
        return max.coerceIn(0f, 1f)
    }

    fun peakFloat(floats: FloatArray, count: Int = floats.size): Float {
        var max = 0f
        for (i in 0 until count) {
            val a = abs(floats[i])
            if (a > max) max = a
        }
        return max.coerceIn(0f, 1f)
    }

    fun waveformPcm16(bytes: ByteArray, len: Int, bins: Int = 32): FloatArray {
        val out = FloatArray(bins)
        val totalSamples = len / 2
        if (totalSamples <= 0) return out
        val step = maxOf(1, totalSamples / bins)
        for (b in 0 until bins) {
            val start = b * step
            val end = minOf(totalSamples, start + step)
            var peak = 0
            var s = start
            while (s < end) {
                val bi = s * 2
                val v = ((bytes[bi + 1].toInt() shl 8) or (bytes[bi].toInt() and 0xFF)).toShort().toInt()
                val a = abs(v)
                if (a > peak) peak = a
                s += maxOf(1, step / 4)
            }
            out[b] = (peak / 32768f).coerceIn(0f, 1f)
        }
        return out
    }

    fun waveformPcm24(bytes: ByteArray, len: Int, bins: Int = 32): FloatArray {
        val out = FloatArray(bins)
        val totalSamples = len / 3
        if (totalSamples <= 0) return out
        val step = maxOf(1, totalSamples / bins)
        for (b in 0 until bins) {
            val start = b * step
            val end = minOf(totalSamples, start + step)
            var peak = 0
            var s = start
            while (s < end) {
                val bi = s * 3
                val s24 = ((bytes[bi + 2].toInt() shl 16) or
                    ((bytes[bi + 1].toInt() and 0xFF) shl 8) or
                    (bytes[bi].toInt() and 0xFF))
                val a = abs(s24)
                if (a > peak) peak = a
                s += maxOf(1, step / 4)
            }
            out[b] = (peak / 8388608f).coerceIn(0f, 1f)
        }
        return out
    }

    fun waveformFloat(floats: FloatArray, count: Int = floats.size, bins: Int = 32): FloatArray {
        val out = FloatArray(bins)
        if (count <= 0) return out
        val step = maxOf(1, count / bins)
        for (b in 0 until bins) {
            val start = b * step
            val end = minOf(count, start + step)
            var peak = 0f
            var s = start
            while (s < end) {
                val a = abs(floats[s])
                if (a > peak) peak = a
                s += maxOf(1, step / 4)
            }
            out[b] = peak.coerceIn(0f, 1f)
        }
        return out
    }

    fun waveformPcmFloatBytes(bytes: ByteArray, len: Int, bins: Int = 32): FloatArray {
        val out = FloatArray(bins)
        val totalSamples = len / 4
        if (totalSamples <= 0) return out
        val bb = ByteBuffer.wrap(bytes, 0, totalSamples * 4).order(ByteOrder.LITTLE_ENDIAN)
        val step = maxOf(1, totalSamples / bins)
        for (b in 0 until bins) {
            val start = b * step
            val end = minOf(totalSamples, start + step)
            var peak = 0f
            var s = start
            while (s < end) {
                val a = abs(bb.getFloat(s * 4))
                if (a > peak) peak = a
                s += maxOf(1, step / 4)
            }
            out[b] = peak.coerceIn(0f, 1f)
        }
        return out
    }
}
