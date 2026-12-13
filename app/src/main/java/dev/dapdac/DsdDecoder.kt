package dev.dapdac

import java.io.RandomAccessFile
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure-Kotlin DSD64 / DSD128 (.dsf and .dff DSDIFF) container parser,
 * DoP v1.1 (<192 kHz -> 176.4 kHz 24-bit) frame packer, and
 * polyphase FIR DSD->PCM decimator (LUT-accelerated for realtime playback).
 */
data class DsdStreamInfo(
    val isDff: Boolean,
    val sampleRateDsd: Int,
    val channels: Int,
    val totalSamplesPerChannel: Long,
    val blockSizePerChannel: Int,
    val isLsbFirst: Boolean,
    val isInterleavedBytes: Boolean,
    val dataStartOffset: Long,
    val dataSizeBytes: Long,
    val id3Offset: Long,
    val isCompressedDst: Boolean
) {
    val dsdMultiple: Int get() = (sampleRateDsd / 44100).coerceAtLeast(1)
    val durationMs: Long
        get() = if (sampleRateDsd > 0) (totalSamplesPerChannel * 1000L) / sampleRateDsd else 0L
    val dopPcmRateHz: Int
        get() = sampleRateDsd / 16 // DSD64 (2,822,400) -> 176,400 Hz
}

object DsdContainerParser {
    private val BIT_REVERSE_TABLE = ByteArray(256) { v ->
        var b = v
        var rev = 0
        repeat(8) {
            rev = (rev shl 1) or (b and 1)
            b = b ushr 1
        }
        rev.toByte()
    }

    fun bitReverse(b: Byte): Byte = BIT_REVERSE_TABLE[b.toInt() and 0xFF]

    fun normalizeDsdBytesInPlace(bytes: ByteArray, off: Int, len: Int, isLsbFirst: Boolean) {
        if (!isLsbFirst) return
        val end = off + len
        for (i in off until end) {
            bytes[i] = BIT_REVERSE_TABLE[bytes[i].toInt() and 0xFF]
        }
    }

    fun parseHeader(bytes: ByteArray): DsdStreamInfo? {
        if (bytes.size < 64) return null
        val tag = ascii(bytes, 0, 4)
        return when (tag) {
            "DSD " -> parseDsfBytes(bytes)
            "FRM8" -> parseDffBytes(bytes)
            else -> null
        }
    }

    fun parseFile(raf: RandomAccessFile): DsdStreamInfo? {
        val magic = ByteArray(4)
        raf.seek(0)
        if (raf.read(magic) != 4) return null
        val tag = ascii(magic, 0, 4)
        return when (tag) {
            "DSD " -> parseDsfRaf(raf)
            "FRM8" -> parseDffRaf(raf)
            else -> null
        }
    }

    private fun parseDsfBytes(b: ByteArray): DsdStreamInfo? {
        if (b.size < 92) return null
        if (ascii(b, 0, 4) != "DSD ") return null
        val dsdChunkSize = u64Le(b, 4)
        if (dsdChunkSize < 28L || dsdChunkSize > b.size) return null
        val id3Offset = u64Le(b, 20)
        val fmtOff = dsdChunkSize.toInt()
        if (fmtOff + 52 > b.size || ascii(b, fmtOff, 4) != "fmt ") return null
        val fmtSize = u64Le(b, fmtOff + 4).toInt().coerceAtLeast(52)
        val formatId = u32Le(b, fmtOff + 16)
        if (formatId != 0) return null
        val channels = u32Le(b, fmtOff + 24).coerceIn(1, 2)
        val sampleRate = u32Le(b, fmtOff + 28)
        val bitsPerSample = u32Le(b, fmtOff + 32)
        val sampleCount = u64Le(b, fmtOff + 36)
        val blockSize = u32Le(b, fmtOff + 44).coerceIn(1, 65536)
        val dataOff = fmtOff + fmtSize
        if (dataOff + 12 > b.size || ascii(b, dataOff, 4) != "data") return null
        val dataChunkSize = u64Le(b, dataOff + 4)
        return DsdStreamInfo(
            isDff = false,
            sampleRateDsd = sampleRate,
            channels = channels,
            totalSamplesPerChannel = sampleCount,
            blockSizePerChannel = blockSize,
            isLsbFirst = bitsPerSample == 1,
            isInterleavedBytes = false,
            dataStartOffset = (dataOff + 12).toLong(),
            dataSizeBytes = (dataChunkSize - 12L).coerceAtLeast(0L),
            id3Offset = id3Offset,
            isCompressedDst = false
        )
    }

    private fun parseDsfRaf(raf: RandomAccessFile): DsdStreamInfo? {
        val hdr = ByteArray(512)
        raf.seek(0)
        val n = raf.read(hdr)
        if (n < 92) return null
        return parseDsfBytes(hdr.copyOf(n))
    }

    private fun parseDffBytes(b: ByteArray): DsdStreamInfo? {
        if (b.size < 48 || ascii(b, 0, 4) != "FRM8") return null
        if (ascii(b, 12, 4) != "DSD ") return null
        var pos = 16
        var rate = 2822400
        var channels = 2
        var isDst = false
        var dataOff = -1L
        var dataSize = 0L

        while (pos + 12 <= b.size) {
            val id = ascii(b, pos, 4)
            val chunkLen = u64Be(b, pos + 4)
            val bodyStart = pos + 12
            if (chunkLen < 0) break
            when (id) {
                "PROP" -> {
                    if (bodyStart + 4 <= b.size && ascii(b, bodyStart, 4) == "SND ") {
                        var sub = bodyStart + 4
                        val propEnd = minOf(b.size, (bodyStart + chunkLen).toInt())
                        while (sub + 12 <= propEnd) {
                            val sid = ascii(b, sub, 4)
                            val slen = u64Be(b, sub + 4).toInt().coerceAtLeast(0)
                            val sbody = sub + 12
                            when (sid) {
                                "FS  " -> if (sbody + 4 <= propEnd) rate = u32Be(b, sbody)
                                "CHNL" -> if (sbody + 2 <= propEnd) channels = u16Be(b, sbody).coerceIn(1, 2)
                                "CMPR" -> if (sbody + 4 <= propEnd) isDst = ascii(b, sbody, 4) == "DST "
                            }
                            sub = sbody + slen + (slen and 1)
                        }
                    }
                }
                "DSD " -> {
                    dataOff = bodyStart.toLong()
                    dataSize = chunkLen
                    break
                }
                "DST " -> {
                    isDst = true
                    dataOff = bodyStart.toLong()
                    dataSize = chunkLen
                    break
                }
            }
            val step = chunkLen + (chunkLen and 1L)
            if (bodyStart + step > Int.MAX_VALUE) break
            pos = (bodyStart + step).toInt()
        }
        if (dataOff < 0 || dataSize <= 0) return null
        val samplesPerCh = if (channels > 0) (dataSize * 8L) / channels else 0L
        return DsdStreamInfo(
            isDff = true,
            sampleRateDsd = rate,
            channels = channels,
            totalSamplesPerChannel = samplesPerCh,
            blockSizePerChannel = 1,
            isLsbFirst = false,
            isInterleavedBytes = true,
            dataStartOffset = dataOff,
            dataSizeBytes = dataSize,
            id3Offset = 0L,
            isCompressedDst = isDst
        )
    }

    private fun parseDffRaf(raf: RandomAccessFile): DsdStreamInfo? {
        val len = raf.length()
        if (len < 48) return null
        val head = ByteArray(minOf(len, 65536L).toInt())
        raf.seek(0)
        val n = raf.read(head)
        if (n < 48) return null
        parseDffBytes(head.copyOf(n))?.let { return it }

        // Handle huge DFF chunks where DSD body starts beyond 64 KiB
        if (ascii(head, 0, 4) != "FRM8" || ascii(head, 12, 4) != "DSD ") return null
        var pos = 16L
        var rate = 2822400
        var channels = 2
        var isDst = false
        val hdr12 = ByteArray(12)
        while (pos + 12 <= len) {
            raf.seek(pos)
            if (raf.read(hdr12) != 12) break
            val id = ascii(hdr12, 0, 4)
            val chunkLen = u64Be(hdr12, 4)
            val bodyStart = pos + 12
            if (id == "DSD " || id == "DST ") {
                if (id == "DST ") isDst = true
                val samplesPerCh = if (channels > 0) (chunkLen * 8L) / channels else 0L
                return DsdStreamInfo(
                    isDff = true,
                    sampleRateDsd = rate,
                    channels = channels,
                    totalSamplesPerChannel = samplesPerCh,
                    blockSizePerChannel = 1,
                    isLsbFirst = false,
                    isInterleavedBytes = true,
                    dataStartOffset = bodyStart,
                    dataSizeBytes = chunkLen,
                    id3Offset = 0L,
                    isCompressedDst = isDst
                )
            }
            if (id == "PROP" && chunkLen in 4..65536) {
                val propBuf = ByteArray(chunkLen.toInt())
                raf.seek(bodyStart)
                raf.readFully(propBuf)
                if (ascii(propBuf, 0, 4) == "SND ") {
                    var sub = 4
                    while (sub + 12 <= propBuf.size) {
                        val sid = ascii(propBuf, sub, 4)
                        val slen = u64Be(propBuf, sub + 4).toInt().coerceAtLeast(0)
                        val sbody = sub + 12
                        when (sid) {
                            "FS  " -> if (sbody + 4 <= propBuf.size) rate = u32Be(propBuf, sbody)
                            "CHNL" -> if (sbody + 2 <= propBuf.size) channels = u16Be(propBuf, sbody).coerceIn(1, 2)
                            "CMPR" -> if (sbody + 4 <= propBuf.size) isDst = ascii(propBuf, sbody, 4) == "DST "
                        }
                        sub = sbody + slen + (slen and 1)
                    }
                }
            }
            pos = bodyStart + chunkLen + (chunkLen and 1L)
        }
        return null
    }

    /**
     * Packs stereo MSB-first DSD64 bytes into DoP v1.1 24-bit packed LE wire bytes:
     * For each stereo frame (2 DSD bytes per channel), output 6 bytes:
     *   [L_b1, L_b0, marker, R_b1, R_b0, marker]
     * where marker alternates 0x05 and 0xFA on every stereo PCM sample.
     * Note: L_b0 is the earlier 8 DSD bits (placed in DoP middle byte [15:8]) and
     *       L_b1 is the later 8 DSD bits (placed in DoP lowest byte [7:0]).
     */
    fun packDoP64Stereo24(
        leftMsb: ByteArray,
        rightMsb: ByteArray,
        byteCount: Int,
        startToggle: Boolean,
        out24: ByteArray
    ): Pair<Int, Boolean> {
        val pairs = minOf(byteCount, leftMsb.size, rightMsb.size) / 2
        var toggle = startToggle
        var outPos = 0
        for (i in 0 until pairs) {
            val idx = i * 2
            val marker = if (toggle) 0xFA.toByte() else 0x05.toByte()
            toggle = !toggle

            out24[outPos++] = leftMsb[idx + 1]
            out24[outPos++] = leftMsb[idx]
            out24[outPos++] = marker

            out24[outPos++] = rightMsb[idx + 1]
            out24[outPos++] = rightMsb[idx]
            out24[outPos++] = marker
        }
        return outPos to toggle
    }

    /**
     * Unpacks DoP v1.1 24-bit packed LE frames back to stereo MSB-first DSD bytes
     * (so a receiver without DoP bit-perfect hardware can cleanly decimate to PCM).
     */
    fun unpackDoP64Stereo24(
        dop24: ByteArray,
        byteLen: Int,
        outLeftMsb: ByteArray,
        outRightMsb: ByteArray
    ): Int {
        val frames = byteLen / 6
        var outIdx = 0
        var p = 0
        for (i in 0 until frames) {
            val l1 = dop24[p]
            val l0 = dop24[p + 1]
            val r1 = dop24[p + 3]
            val r0 = dop24[p + 4]
            p += 6
            outLeftMsb[outIdx] = l0
            outLeftMsb[outIdx + 1] = l1
            outRightMsb[outIdx] = r0
            outRightMsb[outIdx + 1] = r1
            outIdx += 2
        }
        return outIdx
    }

    fun looksLikeDoP24Stereo(dop24: ByteArray, byteLen: Int): Boolean {
        val frames = byteLen / 6
        if (frames < 8) return false
        var prevL = (dop24[2].toInt() and 0xFF)
        if (prevL != 0x05 && prevL != 0xFA) return false
        var matches = 0
        val checkFrames = minOf(frames, 32)
        for (f in 1 until checkFrames) {
            val mL = dop24[f * 6 + 2].toInt() and 0xFF
            val mR = dop24[f * 6 + 5].toInt() and 0xFF
            val expected = if (prevL == 0x05) 0xFA else 0x05
            if (mL == expected && mR == expected) matches++
            prevL = mL
        }
        return matches >= checkFrames - 2
    }

    private fun ascii(b: ByteArray, off: Int, len: Int): String =
        String(b, off, len, Charsets.US_ASCII)

    private fun u16Be(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun u32Be(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)

    private fun u64Be(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) {
            v = (v shl 8) or (b[off + i].toLong() and 0xFFL)
        }
        return v
    }

    private fun u32Le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun u64Le(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 7 downTo 0) {
            v = (v shl 8) or (b[off + i].toLong() and 0xFFL)
        }
        return v
    }
}

/**
 * Polyphase Blackman-Harris windowed-sinc DSD -> Stereo Float PCM decimator.
 * Converts 1-bit MSB-first DSD64 (2.8224 MHz) or DSD128 (5.6448 MHz) streams to
 * 44.1 / 88.2 / 176.4 kHz stereo PCM with +6 dB Scarlet Book headroom compensation
 * so modulated 50% DSD peaks sit cleanly at ~0 dBFS without clipping.
 */
class DsdToPcmDecimator(
    dsdRateHz: Int,
    val outputRateHz: Int
) {
    private val decimationRatio = (dsdRateHz / outputRateHz).coerceIn(16, 128)
    val dsdBytesPerOutFrame: Int = (decimationRatio / 8).coerceAtLeast(2)

    // 64-tap windowed sinc FIR grouped into 8 bytes (64 DSD bits) via precomputed 8x256 LUT
    private val windowBytes = 8
    private val totalTaps = windowBytes * 8
    private val lut = Array(windowBytes) { FloatArray(256) }

    private val ringL = ByteArray(windowBytes)
    private val ringR = ByteArray(windowBytes)
    private var ringIdx = 0

    init {
        val cutoff = (0.42 / decimationRatio.toDouble()).coerceIn(0.002, 0.25)
        val taps = DoubleArray(totalTaps)
        val mid = (totalTaps - 1) * 0.5
        var sumAbs = 0.0
        for (i in 0 until totalTaps) {
            val n = i - mid
            val sinc = if (n == 0.0) 2.0 * cutoff else sin(2.0 * PI * cutoff * n) / (PI * n)
            // 4-term Blackman-Harris window for deep ultrasonic noise attenuation
            val ratio = i.toDouble() / (totalTaps - 1).toDouble()
            val w = 0.35875 -
                0.48829 * cos(2.0 * PI * ratio) +
                0.14128 * cos(4.0 * PI * ratio) -
                0.01168 * cos(6.0 * PI * ratio)
            taps[i] = sinc * w
            sumAbs += taps[i]
        }
        // DSD64 nominal peak modulation is 0.5 (-6 dB vs square wave); scale by 1.85x safely
        val norm = if (sumAbs > 1e-9) 1.85 / sumAbs else 1.0
        for (i in 0 until totalTaps) taps[i] *= norm

        for (byteGroup in 0 until windowBytes) {
            val baseTap = byteGroup * 8
            for (v in 0 until 256) {
                var acc = 0.0
                for (bit in 0 until 8) {
                    val isOne = ((v ushr (7 - bit)) and 1) == 1
                    acc += if (isOne) taps[baseTap + bit] else -taps[baseTap + bit]
                }
                lut[byteGroup][v] = acc.toFloat()
            }
        }
    }

    fun reset() {
        ringL.fill(0x55.toByte()) // DSD idle alternating pattern ~ 0 DC
        ringR.fill(0x55.toByte())
        ringIdx = 0
    }

    /**
     * Converts [byteCount] MSB-first DSD bytes per channel into interleaved stereo float PCM
     * in [outInterleaved] (2 floats per output frame). Returns total float values written (frames * 2).
     */
    fun processStereo(
        leftMsb: ByteArray,
        rightMsb: ByteArray,
        byteCount: Int,
        outInterleaved: FloatArray
    ): Int {
        val step = dsdBytesPerOutFrame
        val frames = minOf(byteCount, leftMsb.size, rightMsb.size) / step
        var outPos = 0
        for (f in 0 until frames) {
            val base = f * step
            for (b in 0 until step) {
                ringIdx = (ringIdx + 1) and 7
                ringL[ringIdx] = leftMsb[base + b]
                ringR[ringIdx] = rightMsb[base + b]
            }
            var accL = 0f
            var accR = 0f
            var rIdx = ringIdx
            for (g in 0 until windowBytes) {
                accL += lut[g][ringL[rIdx].toInt() and 0xFF]
                accR += lut[g][ringR[rIdx].toInt() and 0xFF]
                rIdx = (rIdx - 1) and 7
            }
            outInterleaved[outPos++] = accL.coerceIn(-1f, 1f)
            outInterleaved[outPos++] = accR.coerceIn(-1f, 1f)
        }
        return outPos
    }
}
