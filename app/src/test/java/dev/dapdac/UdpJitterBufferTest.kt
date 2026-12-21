package dev.dapdac

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UdpJitterBufferTest {

    @Test
    fun `udp header encoding and sample rate above 96khz decode accurately`() {
        val rate = 384000
        val streamId = 0x12345678
        val seq = 42
        val hdr = ByteBuffer.allocate(18)
            .putInt(MAGIC_UDP)
            .putInt(streamId)
            .putInt(seq)
            .putInt(rate)
            .put(2.toByte())
            .put(ENC_PCM_24.toByte())
            .array()

        val readBb = ByteBuffer.wrap(hdr)
        assertEquals(MAGIC_UDP, readBb.int)
        assertEquals(streamId, readBb.int)
        assertEquals(seq, readBb.int)
        assertEquals(384000, readBb.int)
        assertEquals(2, readBb.get().toInt())
        assertEquals(ENC_PCM_24, readBb.get().toInt())
    }

    @Test
    fun `legacy MAGIC_UDP packet parses through UdpWireCodec for v6 compatibility`() {
        val payload = ByteArray(16) { (it + 1).toByte() }
        val pkt = UdpWireCodec.buildLegacyPacket(
            streamId = 77,
            seq = 123,
            sampleRate = 96000,
            channels = 2,
            encoding = ENC_PCM_16,
            payload = payload
        )
        val parsed = UdpWireCodec.parseDatagram(pkt, pkt.size)
        assertNotNull(parsed)
        assertFalse(parsed!!.isExtended)
        assertFalse(parsed.isFragmented)
        assertEquals(77, parsed.streamId)
        assertEquals(123, parsed.seq)
        assertEquals(96000, parsed.sampleRate)
        assertEquals(2, parsed.channels)
        assertEquals(ENC_PCM_16, parsed.encoding)
        assertArrayEquals(payload, parsed.payload)
    }

    @Test
    fun `seqDiff handles 32-bit wrap around cleanly`() {
        assertTrue(UdpWireCodec.seqDiff(Int.MIN_VALUE, Int.MAX_VALUE) > 0)
        assertEquals(1, UdpWireCodec.seqDiff(Int.MIN_VALUE, Int.MAX_VALUE))
        assertEquals(-1, UdpWireCodec.seqDiff(Int.MAX_VALUE, Int.MIN_VALUE))
        assertEquals(3, UdpWireCodec.seqDiff(Int.MIN_VALUE + 2, Int.MAX_VALUE))
    }

    @Test
    fun `fragmented MAGIC_UDP_FRAG reassembles out of order and ignores duplicates`() {
        val bigFrame = ByteArray(3100) { (it % 251).toByte() }
        val frags = UdpWireCodec.buildFragPackets(
            streamId = 999,
            frameSeq = 10,
            sampleRate = 48000,
            channels = 2,
            encoding = ENC_OPUS,
            flags = UDP_FLAG_KEYFRAME,
            framePayload = bigFrame,
            maxFragPayload = 1200
        )
        assertEquals(3, frags.size)

        val reassembler = UdpFragmentReassembler(timeoutMs = 150L)
        val p2 = UdpWireCodec.parseDatagram(frags[2], frags[2].size)!!
        val p0 = UdpWireCodec.parseDatagram(frags[0], frags[0].size)!!
        val p1 = UdpWireCodec.parseDatagram(frags[1], frags[1].size)!!

        assertNull(reassembler.offer(p2, nowMs = 1000L))
        assertNull(reassembler.offer(p2, nowMs = 1005L)) // duplicate
        assertNull(reassembler.offer(p0, nowMs = 1010L))
        val done = reassembler.offer(p1, nowMs = 1015L)
        assertNotNull(done)
        assertEquals(10, done!!.seq)
        assertArrayEquals(bigFrame, done.data)
        assertEquals(0L, reassembler.droppedFrames)
    }

    @Test
    fun `fragment reassembler evicts incomplete expired frame`() {
        val bigFrame = ByteArray(2500) { 0x42 }
        val frags = UdpWireCodec.buildFragPackets(
            streamId = 1,
            frameSeq = 5,
            sampleRate = 48000,
            channels = 2,
            encoding = ENC_AAC,
            flags = 0,
            framePayload = bigFrame,
            maxFragPayload = 1200
        )
        val reassembler = UdpFragmentReassembler(timeoutMs = 100L)
        val p0 = UdpWireCodec.parseDatagram(frags[0], frags[0].size)!!
        assertNull(reassembler.offer(p0, nowMs = 100L))
        assertEquals(1, reassembler.evictExpired(nowMs = 250L))
        assertEquals(1L, reassembler.droppedFrames)
    }

    @Test
    fun `adaptive jitter buffer reorders across wrap around and conceals lost PCM`() {
        val jb = AdaptiveJitterBuffer(ENC_PCM_16, 48000, 2)
        val s0 = byteArrayOf(0x00, 0x20, 0x00, 0x20)
        val s1 = byteArrayOf(0x00, 0x30, 0x00, 0x30)
        val s2 = byteArrayOf(0x00, 0x40, 0x00, 0x40)

        // Wrap around Int.MAX_VALUE -> Int.MIN_VALUE -> Int.MIN_VALUE + 1
        jb.offer(Int.MAX_VALUE, s0, nowMs = 100L)
        jb.offer(Int.MIN_VALUE + 1, s2, nowMs = 110L) // out of order
        jb.offer(Int.MIN_VALUE, s1, nowMs = 115L)

        val e0 = jb.pollNext(120L, BufferMode.Auto, 40)
        val e1 = jb.pollNext(120L, BufferMode.Auto, 40)
        val e2 = jb.pollNext(120L, BufferMode.Auto, 40)

        assertNotNull(e0); assertFalse(e0!!.concealed); assertArrayEquals(s0, e0.data)
        assertNotNull(e1); assertFalse(e1!!.concealed); assertArrayEquals(s1, e1.data)
        assertNotNull(e2); assertFalse(e2!!.concealed); assertArrayEquals(s2, e2.data)
        assertTrue(jb.reorderedCount >= 1L)

        // Drop one packet (Int.MIN_VALUE + 2) and send +3 to trigger PLC after target wait
        val s4 = byteArrayOf(0x00, 0x50, 0x00, 0x50)
        jb.offer(Int.MIN_VALUE + 3, s4, nowMs = 130L)
        assertNull(jb.pollNext(131L, BufferMode.UltraLow, 15))
        val concealed = jb.pollNext(200L, BufferMode.UltraLow, 15)
        assertNotNull(concealed)
        assertTrue(concealed!!.concealed)
        assertEquals(1L, jb.concealedFrames)
        assertEquals(1L, jb.lostCount)

        val ulTarget = jb.computeTargetBufferMs(BufferMode.UltraLow, 40)
        val customTarget = jb.computeTargetBufferMs(BufferMode.Custom, 65)
        assertTrue(ulTarget in 10f..20f)
        assertEquals(65f, customTarget, 0.01f)
    }

    @Test
    fun `EXT_CODEC_CONFIG round trips through ControlEnvelope`() {
        val csd = byteArrayOf(0x4F, 0x70, 0x75, 0x73, 0x48, 0x65, 0x61, 0x64)
        val frame = ControlEnvelope.encodeCodecConfig(CodecConfigPayload(ENC_OPUS, 48000, 1, csd))
        var decoded: CodecConfigPayload? = null
        val parser = ControlStreamParser(
            onSingleByte = {},
            onExtFrame = { type, payload ->
                if (type == EXT_CODEC_CONFIG) {
                    decoded = ControlEnvelope.decodeCodecConfig(payload)
                }
            }
        )
        parser.feedBytes(frame)
        assertNotNull(decoded)
        assertEquals(ENC_OPUS, decoded!!.encodingCode)
        assertEquals(48000, decoded!!.sampleRateHz)
        assertEquals(1, decoded!!.channels)
        assertArrayEquals(csd, decoded!!.csd0)
    }

    @Test
    fun `audio hal helper generates high rates up to 768k and skips 96k ceiling`() {
        val rates192 = AudioHalHelper.ratesUpTo(192000)
        assertTrue(rates192.contains(176400))
        assertTrue(rates192.contains(192000))
        assertEquals(192000, rates192.last())

        val rates384 = AudioHalHelper.ratesUpTo(384000)
        assertTrue(rates384.contains(352800))
        assertTrue(rates384.contains(384000))
        assertEquals(384000, rates384.last())

        val rates768 = AudioHalHelper.ratesUpTo(768000)
        assertEquals(listOf(44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 705600, 768000), rates768)

        assertEquals(176400, AudioHalHelper.pickBestMixerSampleRate(176400, null))
        assertEquals(384000, AudioHalHelper.pickBestMixerSampleRate(384000, null))
        assertEquals(768000, AudioHalHelper.pickBestMixerSampleRate(768000, null))
        assertEquals(48000, AudioHalHelper.pickBestMixerSampleRate(12345, null))
    }
}
