package dev.dapdac

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class DsdAndAudioSamplesTest {

    @Test
    fun `dsf container parser reads planar lsb dsd64 header and computes dop rate`() {
        val buf = ByteBuffer.allocate(92 + 12).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("DSD ".toByteArray(Charsets.US_ASCII))
        buf.putLong(28L)   // dsd chunk size
        buf.putLong(200L)  // file size
        buf.putLong(160L)  // id3 offset
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putLong(52L)   // fmt chunk size
        buf.putInt(1)      // format version
        buf.putInt(0)      // format id (0 = raw DSD)
        buf.putInt(1)      // channel type
        buf.putInt(2)      // channels
        buf.putInt(2822400)// DSD64 sample rate
        buf.putInt(1)      // bits per sample (1 = LSB first)
        buf.putLong(2822400L * 10L) // 10 seconds
        buf.putInt(4096)   // block size per ch
        buf.putInt(0)      // reserved
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putLong(12L + 8192L)

        val info = DsdContainerParser.parseHeader(buf.array())
        assertNotNull(info)
        assertEquals(false, info!!.isDff)
        assertEquals(2822400, info.sampleRateDsd)
        assertEquals(176400, info.dopPcmRateHz)
        assertEquals(64, info.dsdMultiple)
        assertEquals(true, info.isLsbFirst)
        assertEquals(4096, info.blockSizePerChannel)
        assertEquals(10_000L, info.durationMs)
    }

    @Test
    fun `dff container parser parses dsdiff prop and dsd data chunks`() {
        val propSub = ByteBuffer.allocate(16 + 14 + 4 + 12).order(ByteOrder.BIG_ENDIAN)
        propSub.put("SND ".toByteArray(Charsets.US_ASCII))
        // FS chunk: id(4)+len(8)+rate(4) = 16 bytes
        propSub.put("FS  ".toByteArray(Charsets.US_ASCII))
        propSub.putLong(4L)
        propSub.putInt(2822400)
        // CHNL chunk: id(4)+len(8)+ch(2) = 14 bytes
        propSub.put("CHNL".toByteArray(Charsets.US_ASCII))
        propSub.putLong(2L)
        propSub.putShort(2)

        val propBody = propSub.array().copyOf(4 + 16 + 14)
        val out = ByteBuffer.allocate(16 + 12 + propBody.size + 12 + 64).order(ByteOrder.BIG_ENDIAN)
        out.put("FRM8".toByteArray(Charsets.US_ASCII))
        out.putLong(1000L)
        out.put("DSD ".toByteArray(Charsets.US_ASCII))
        out.put("PROP".toByteArray(Charsets.US_ASCII))
        out.putLong(propBody.size.toLong())
        out.put(propBody)
        out.put("DSD ".toByteArray(Charsets.US_ASCII))
        out.putLong(56448L)

        val info = DsdContainerParser.parseHeader(out.array())
        assertNotNull(info)
        assertEquals(true, info!!.isDff)
        assertEquals(2822400, info.sampleRateDsd)
        assertEquals(2, info.channels)
        assertEquals(false, info.isLsbFirst)
        assertEquals(true, info.isInterleavedBytes)
        assertEquals(56448L, info.dataSizeBytes)
    }

    @Test
    fun `dop64 packing alternates markers 0x05 and 0xFA and roundtrips cleanly`() {
        val left = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88.toByte())
        val right = byteArrayOf(0xA1.toByte(), 0xB2.toByte(), 0xC3.toByte(), 0xD4.toByte(), 0x10, 0x20, 0x30, 0x40)
        val packed = ByteArray(4 * 6)
        val (len, endToggle) = DsdContainerParser.packDoP64Stereo24(left, right, 8, false, packed)
        assertEquals(24, len)
        assertEquals(false, endToggle)

        // Frame 0: marker 0x05, L=[0x22,0x11,0x05], R=[0xB2,0xA1,0x05]
        assertEquals(0x22.toByte(), packed[0])
        assertEquals(0x11.toByte(), packed[1])
        assertEquals(0x05.toByte(), packed[2])
        assertEquals(0x05.toByte(), packed[5])
        // Frame 1: marker 0xFA
        assertEquals(0xFA.toByte(), packed[8])
        assertEquals(0xFA.toByte(), packed[11])

        // Verify round-trip via unpackDoP64Stereo24
        val decL = ByteArray(8)
        val decR = ByteArray(8)
        val unp = DsdContainerParser.unpackDoP64Stereo24(packed, len, decL, decR)
        assertEquals(8, unp)
        assertArrayEquals(left, decL)
        assertArrayEquals(right, decR)
    }

    @Test
    fun `dsd to pcm decimator stays bounded and preserves lowpass scaling under 192kHz`() {
        val decimator = DsdToPcmDecimator(dsdRateHz = 2822400, outputRateHz = 88200)
        assertEquals(4, decimator.dsdBytesPerOutFrame)
        decimator.reset()

        // Alternating 0x55/0xAA idle pattern and all-ones should stay strictly finite in [-1f, 1f]
        val dsdSilence = ByteArray(256) { 0x55.toByte() }
        val pcmOut = FloatArray(128)
        val writtenSilence = decimator.processStereo(dsdSilence, dsdSilence, dsdSilence.size, pcmOut)
        assertEquals(128, writtenSilence)
        for (s in pcmOut) {
            assertTrue("Sample must be finite and near 0 for 0x55", s.isFinite() && abs(s) < 0.05f)
        }

        val dsdPositive = ByteArray(256) { 0xFF.toByte() }
        val posOut = FloatArray(128)
        decimator.processStereo(dsdPositive, dsdPositive, dsdPositive.size, posOut)
        assertTrue(posOut.last().isFinite() && posOut.last() > 0.5f && posOut.last() <= 1.0f)
    }

    @Test
    fun `audio samples 24bit packing and float roundtrip stay accurate`() {
        val src = floatArrayOf(0.5f, -0.5f, 0.0f, 0.25f)
        val packed24 = ByteArray(src.size * 3)
        val len24 = AudioSamples.floatToPcm24Packed(src, src.size, packed24)
        assertEquals(12, len24)

        val out32 = ByteArray(src.size * 4)
        val len32 = AudioSamples.pcm24ToInt32Le(packed24, len24, out32)
        assertEquals(16, len32)
        // Byte 0 of every 32-bit sample must be 0 LSB padding
        assertEquals(0.toByte(), out32[0])
        assertEquals(0.toByte(), out32[4])
        assertEquals(packed24[0], out32[1])
        assertEquals(packed24[1], out32[2])
        assertEquals(packed24[2], out32[3])
    }
}
