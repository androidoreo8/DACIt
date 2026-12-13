package dev.dapdac

import org.junit.Assert.assertEquals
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
