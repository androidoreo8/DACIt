package dev.dapdac

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TreeMap
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Shared pure-JVM wire codec, fragment reassembler, and RFC 3550-style adaptive
 * jitter buffer for DACIt UDP audio transport.
 *
 * Keeps full backwards compatibility with legacy 18-byte MAGIC_UDP (0x44414333)
 * datagrams while supporting 26-byte MAGIC_UDP_FRAG (0x44414334) datagrams for
 * fragmented compressed frames (Opus/AAC/FLAC) and redundant CSD-0 config packets.
 */
object UdpWireCodec {
    const val LEGACY_HDR_SIZE = 18
    const val FRAG_HDR_SIZE = 26
    const val MAX_FRAG_PAYLOAD = 1200
    const val MAX_REASSEMBLED_BYTES = 131_072
    const val MAX_FRAG_COUNT = 128

    /** Wrap-safe signed modular difference (a - b) for 32-bit sequence numbers. */
    fun seqDiff(a: Int, b: Int): Int = a - b

    data class ParsedDatagram(
        val isExtended: Boolean,
        val streamId: Int,
        val seq: Int,
        val sampleRate: Int,
        val channels: Int,
        val encoding: Int,
        val flags: Int,
        val fragIdx: Int,
        val fragCount: Int,
        val totalFrameLen: Int,
        val payload: ByteArray
    ) {
        val isCodecConfig: Boolean get() = (flags and UDP_FLAG_CODEC_CONFIG) != 0
        val isKeyframe: Boolean get() = (flags and UDP_FLAG_KEYFRAME) != 0
        val isFragmented: Boolean get() = isExtended && fragCount > 1
    }

    fun buildLegacyPacket(
        streamId: Int,
        seq: Int,
        sampleRate: Int,
        channels: Int,
        encoding: Int,
        payload: ByteArray,
        off: Int = 0,
        len: Int = payload.size
    ): ByteArray {
        val out = ByteArray(LEGACY_HDR_SIZE + len)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(MAGIC_UDP)
        bb.putInt(streamId)
        bb.putInt(seq)
        bb.putInt(sampleRate)
        bb.put(channels.toByte())
        bb.put(encoding.toByte())
        System.arraycopy(payload, off, out, LEGACY_HDR_SIZE, len)
        return out
    }

    fun buildFragPackets(
        streamId: Int,
        frameSeq: Int,
        sampleRate: Int,
        channels: Int,
        encoding: Int,
        flags: Int,
        framePayload: ByteArray,
        off: Int = 0,
        len: Int = framePayload.size,
        maxFragPayload: Int = MAX_FRAG_PAYLOAD
    ): List<ByteArray> {
        val safeMax = maxFragPayload.coerceIn(64, 1400)
        val fragCount = maxOf(1, (len + safeMax - 1) / safeMax)
        require(fragCount <= MAX_FRAG_COUNT) { "Frame too large to fragment: $len bytes" }
        val packets = ArrayList<ByteArray>(fragCount)
        var pos = 0
        for (idx in 0 until fragCount) {
            val take = minOf(safeMax, len - pos)
            val pkt = ByteArray(FRAG_HDR_SIZE + take)
            val bb = ByteBuffer.wrap(pkt).order(ByteOrder.BIG_ENDIAN)
            bb.putInt(MAGIC_UDP_FRAG)
            bb.putInt(streamId)
            bb.putInt(frameSeq)
            bb.putInt(sampleRate)
            bb.put(channels.toByte())
            bb.put(encoding.toByte())
            bb.put((flags and 0xFF).toByte())
            bb.put((idx and 0xFF).toByte())
            bb.put((fragCount and 0xFF).toByte())
            bb.put(0.toByte()) // reserved
            bb.putInt(len)
            if (take > 0) {
                System.arraycopy(framePayload, off + pos, pkt, FRAG_HDR_SIZE, take)
            }
            packets.add(pkt)
            pos += take
        }
        return packets
    }

    fun parseDatagram(data: ByteArray, length: Int): ParsedDatagram? {
        if (length < LEGACY_HDR_SIZE) return null
        val bb = ByteBuffer.wrap(data, 0, length).order(ByteOrder.BIG_ENDIAN)
        val magic = bb.int
        return when (magic) {
            MAGIC_UDP -> {
                if (length <= LEGACY_HDR_SIZE) return null
                val streamId = bb.int
                val seq = bb.int
                val rate = bb.int.coerceIn(8000, 768000)
                val ch = (bb.get().toInt() and 0xFF).coerceIn(1, 2)
                val enc = bb.get().toInt() and 0xFF
                val payload = data.copyOfRange(LEGACY_HDR_SIZE, length)
                ParsedDatagram(
                    isExtended = false,
                    streamId = streamId,
                    seq = seq,
                    sampleRate = rate,
                    channels = ch,
                    encoding = enc,
                    flags = 0,
                    fragIdx = 0,
                    fragCount = 1,
                    totalFrameLen = payload.size,
                    payload = payload
                )
            }
            MAGIC_UDP_FRAG -> {
                if (length < FRAG_HDR_SIZE) return null
                val streamId = bb.int
                val seq = bb.int
                val rate = bb.int.coerceIn(8000, 768000)
                val ch = (bb.get().toInt() and 0xFF).coerceIn(1, 2)
                val enc = bb.get().toInt() and 0xFF
                val flags = bb.get().toInt() and 0xFF
                val fragIdx = bb.get().toInt() and 0xFF
                val fragCount = bb.get().toInt() and 0xFF
                bb.get() // reserved
                val totalLen = bb.int
                if (fragCount <= 0 || fragCount > MAX_FRAG_COUNT) return null
                if (fragIdx >= fragCount) return null
                if (totalLen < 0 || totalLen > MAX_REASSEMBLED_BYTES) return null
                val payload = data.copyOfRange(FRAG_HDR_SIZE, length)
                ParsedDatagram(
                    isExtended = true,
                    streamId = streamId,
                    seq = seq,
                    sampleRate = rate,
                    channels = ch,
                    encoding = enc,
                    flags = flags,
                    fragIdx = fragIdx,
                    fragCount = fragCount,
                    totalFrameLen = totalLen,
                    payload = payload
                )
            }
            else -> null
        }
    }
}

data class ReassembledFrame(
    val seq: Int,
    val flags: Int,
    val data: ByteArray
) {
    val isCodecConfig: Boolean get() = (flags and UDP_FLAG_CODEC_CONFIG) != 0
}

/**
 * Reassembles multi-datagram UDP frames (MAGIC_UDP_FRAG), tolerating out-of-order
 * and duplicate fragments and evicting stale incomplete frames on timeout.
 */
class UdpFragmentReassembler(
    private val timeoutMs: Long = 120L,
    private val maxInFlight: Int = 32
) {
    private class PendingFrame(
        val fragCount: Int,
        val totalLen: Int,
        val flags: Int,
        val createdAtMs: Long
    ) {
        val parts = arrayOfNulls<ByteArray>(fragCount)
        var receivedParts = 0
        var receivedBytes = 0
    }

    private val pending = LinkedHashMap<Int, PendingFrame>()
    var droppedFrames: Long = 0L
        private set

    fun offer(pkt: UdpWireCodec.ParsedDatagram, nowMs: Long = System.currentTimeMillis()): ReassembledFrame? {
        evictExpired(nowMs)
        if (!pkt.isFragmented) {
            return ReassembledFrame(pkt.seq, pkt.flags, pkt.payload)
        }
        val frame = pending.getOrPut(pkt.seq) {
            while (pending.size >= maxInFlight) {
                val it = pending.entries.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                    droppedFrames++
                } else break
            }
            PendingFrame(pkt.fragCount, pkt.totalFrameLen, pkt.flags, nowMs)
        }
        if (frame.fragCount != pkt.fragCount || frame.totalLen != pkt.totalFrameLen) {
            pending.remove(pkt.seq)
            droppedFrames++
            return null
        }
        if (frame.parts[pkt.fragIdx] == null) {
            frame.parts[pkt.fragIdx] = pkt.payload
            frame.receivedParts++
            frame.receivedBytes += pkt.payload.size
        }
        if (frame.receivedParts < frame.fragCount) return null

        pending.remove(pkt.seq)
        val merged = ByteArray(frame.totalLen)
        var pos = 0
        for (part in frame.parts) {
            if (part == null) {
                droppedFrames++
                return null
            }
            val copyLen = minOf(part.size, merged.size - pos)
            if (copyLen > 0) {
                System.arraycopy(part, 0, merged, pos, copyLen)
                pos += copyLen
            }
        }
        return ReassembledFrame(pkt.seq, frame.flags, merged)
    }

    fun evictExpired(nowMs: Long = System.currentTimeMillis()): Int {
        var evicted = 0
        val it = pending.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (nowMs - entry.value.createdAtMs > timeoutMs) {
                it.remove()
                droppedFrames++
                evicted++
            }
        }
        return evicted
    }

    fun clear() {
        pending.clear()
    }
}

data class JitterBufferStats(
    val receivedCount: Long,
    val lostCount: Long,
    val reorderedCount: Long,
    val concealedFrames: Long,
    val jitterMs: Float,
    val targetBufferMs: Float,
    val packetLossPct: Float
)

data class EmittedFrame(
    val data: ByteArray,
    val concealed: Boolean
)

/**
 * Wrap-safe adaptive jitter buffer with RFC 3550-style EWMA interarrival jitter tracking
 * and configurable target depth driven by [BufferMode].
 */
class AdaptiveJitterBuffer(
    private val encoding: Int,
    private val sampleRate: Int,
    private val channels: Int,
    private val maxQueueFrames: Int = 96
) {
    private val seqComparator = Comparator<Int> { a, b -> UdpWireCodec.seqDiff(a, b) }
    private val reorderMap = TreeMap<Int, ByteArray>(seqComparator)

    private var initializedSeq = false
    private var nextExpectedSeq = 0
    private var highestSeenSeq = 0
    private var lastArrivalMs = -1L
    private var lastFrameDurationMs = 10f
    private var jitterMs = 2f
    private var gapWaitStartMs = 0L
    private var consecutiveLosses = 0
    private var lastGoodFrame: ByteArray? = null

    var receivedCount: Long = 0L
        private set
    var lostCount: Long = 0L
        private set
    var reorderedCount: Long = 0L
        private set
    var concealedFrames: Long = 0L
        private set

    fun offer(seq: Int, payload: ByteArray, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!initializedSeq) {
            initializedSeq = true
            nextExpectedSeq = seq
            highestSeenSeq = seq
            lastArrivalMs = nowMs
            reorderMap[seq] = payload
            updateFrameDurationEstimate(payload.size)
            return true
        }

        // Update RFC 3550-inspired EWMA jitter using interarrival delta vs nominal frame spacing
        if (lastArrivalMs >= 0L) {
            val arrivalDelta = (nowMs - lastArrivalMs).coerceAtLeast(0L).toFloat()
            val seqDelta = UdpWireCodec.seqDiff(seq, highestSeenSeq)
            val expectedDelta = if (seqDelta > 0) seqDelta * lastFrameDurationMs else lastFrameDurationMs
            val d = abs(arrivalDelta - expectedDelta).coerceAtMost(200f)
            jitterMs += (d - jitterMs) / 16f
        }
        lastArrivalMs = nowMs
        updateFrameDurationEstimate(payload.size)

        val relToExpected = UdpWireCodec.seqDiff(seq, nextExpectedSeq)
        if (relToExpected < 0) {
            // Too late — already played or concealed
            return false
        }
        val relToHighest = UdpWireCodec.seqDiff(seq, highestSeenSeq)
        if (relToHighest < 0) {
            reorderedCount++
        } else {
            highestSeenSeq = seq
        }

        reorderMap[seq] = payload
        while (reorderMap.size > maxQueueFrames) {
            val dropped = reorderMap.pollFirstEntry() ?: break
            val diff = UdpWireCodec.seqDiff(dropped.key, nextExpectedSeq)
            if (diff >= 0) {
                nextExpectedSeq = dropped.key + 1
                lostCount++
            }
        }
        return true
    }

    fun computeTargetBufferMs(bufferMode: BufferMode, customBufferMs: Int): Float {
        return when (bufferMode) {
            BufferMode.UltraLow -> (jitterMs * 2f + 6f).coerceIn(10f, 20f)
            BufferMode.Auto -> ceil((jitterMs * 3f + 8f).toDouble()).toFloat().coerceIn(12f, 140f)
            BufferMode.Custom -> customBufferMs.coerceIn(10, 200).toFloat()
        }
    }

    /**
     * Pulls the next frame if available or conceals a lost slot once the adaptive
     * gap-wait deadline or buffer depth threshold is exceeded.
     */
    fun pollNext(
        nowMs: Long,
        bufferMode: BufferMode,
        customBufferMs: Int
    ): EmittedFrame? {
        if (!initializedSeq) return null
        val targetMs = computeTargetBufferMs(bufferMode, customBufferMs)
        val exact = reorderMap.remove(nextExpectedSeq)
        if (exact != null) {
            nextExpectedSeq++
            gapWaitStartMs = 0L
            consecutiveLosses = 0
            receivedCount++
            lastGoodFrame = exact
            return EmittedFrame(exact, concealed = false)
        }

        if (reorderMap.isEmpty()) {
            return null
        }

        val earliest = reorderMap.firstKey()
        val diff = UdpWireCodec.seqDiff(earliest, nextExpectedSeq)
        if (diff < 0) {
            reorderMap.remove(earliest)
            return null
        }

        if (gapWaitStartMs == 0L) {
            gapWaitStartMs = nowMs
        }
        val waitedMs = nowMs - gapWaitStartMs
        val depthFramesThreshold = maxOf(3, (targetMs / lastFrameDurationMs.coerceAtLeast(4f)).toInt() + 1)

        if (waitedMs >= targetMs.toLong() || reorderMap.size >= depthFramesThreshold) {
            lostCount++
            consecutiveLosses++
            nextExpectedSeq++
            gapWaitStartMs = 0L
            val plc = concealPacketLoss()
            if (plc != null) {
                concealedFrames++
                return EmittedFrame(plc, concealed = true)
            }
        }
        return null
    }

    fun stats(bufferMode: BufferMode, customBufferMs: Int): JitterBufferStats {
        val total = receivedCount + lostCount
        val lossPct = if (total > 0L) (lostCount.toFloat() * 100f) / total.toFloat() else 0f
        return JitterBufferStats(
            receivedCount = receivedCount,
            lostCount = lostCount,
            reorderedCount = reorderedCount,
            concealedFrames = concealedFrames,
            jitterMs = jitterMs,
            targetBufferMs = computeTargetBufferMs(bufferMode, customBufferMs),
            packetLossPct = lossPct
        )
    }

    fun bufferedFrameCount(): Int = reorderMap.size

    fun clear() {
        reorderMap.clear()
        initializedSeq = false
        gapWaitStartMs = 0L
        consecutiveLosses = 0
        lastGoodFrame = null
    }

    private fun updateFrameDurationEstimate(payloadSize: Int) {
        if (payloadSize <= 0) return
        val bytesPerSec = when (encoding) {
            ENC_PCM_FLOAT -> sampleRate * channels * 4
            ENC_PCM_24, ENC_DOP_64 -> sampleRate * channels * 3
            ENC_PCM_16 -> sampleRate * channels * 2
            else -> 0
        }
        if (bytesPerSec > 0) {
            val ms = (payloadSize * 1000f) / bytesPerSec.toFloat()
            if (ms in 1f..100f) {
                lastFrameDurationMs = lastFrameDurationMs * 0.8f + ms * 0.2f
            }
        } else {
            lastFrameDurationMs = 20f
        }
    }

    private fun concealPacketLoss(): ByteArray? {
        if (encoding != ENC_PCM_16 && encoding != ENC_PCM_24 && encoding != ENC_PCM_FLOAT) {
            // Compressed decoders cannot consume raw decayed PCM; return null so decoder skips cleanly
            return null
        }
        val prev = lastGoodFrame ?: return null
        if (consecutiveLosses > 6) {
            return ByteArray(prev.size)
        }
        val decay = when (consecutiveLosses) {
            1 -> 0.65f
            2 -> 0.40f
            3 -> 0.22f
            else -> 0.10f
        }
        return attenuatePcmBytes(prev, encoding, decay)
    }
}

internal fun attenuatePcmBytes(src: ByteArray, enc: Int, gain: Float): ByteArray {
    val out = ByteArray(src.size)
    when (enc) {
        ENC_PCM_16 -> {
            var i = 0
            while (i + 1 < src.size) {
                val s = ((src[i + 1].toInt() shl 8) or (src[i].toInt() and 0xFF)).toShort().toInt()
                val v = (s * gain).toInt().coerceIn(-32768, 32767)
                out[i] = (v and 0xFF).toByte()
                out[i + 1] = ((v shr 8) and 0xFF).toByte()
                i += 2
            }
        }
        ENC_PCM_24 -> {
            var i = 0
            while (i + 2 < src.size) {
                val s24 = (src[i + 2].toInt() shl 16) or
                    ((src[i + 1].toInt() and 0xFF) shl 8) or
                    (src[i].toInt() and 0xFF)
                val v = (s24 * gain).toInt().coerceIn(-8388608, 8388607)
                out[i] = (v and 0xFF).toByte()
                out[i + 1] = ((v shr 8) and 0xFF).toByte()
                out[i + 2] = ((v shr 16) and 0xFF).toByte()
                i += 3
            }
        }
        ENC_PCM_FLOAT -> {
            val inBb = ByteBuffer.wrap(src).order(ByteOrder.LITTLE_ENDIAN)
            val outBb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
            val count = src.size / 4
            repeat(count) {
                outBb.putFloat(inBb.getFloat() * gain)
            }
        }
    }
    return out
}
