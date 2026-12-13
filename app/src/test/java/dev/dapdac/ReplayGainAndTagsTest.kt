package dev.dapdac

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow

class ReplayGainAndTagsTest {

    @Test
    fun `vorbis comments parse both track and album replaygain and track numbers`() {
        val entries = listOf(
            "REPLAYGAIN_TRACK_GAIN=-6.40 dB",
            "REPLAYGAIN_TRACK_PEAK=0.987654",
            "REPLAYGAIN_ALBUM_GAIN=-7.25 dB",
            "REPLAYGAIN_ALBUM_PEAK=0.991234",
            "ALBUMARTIST=Daft Punk",
            "TRACKNUMBER=04/13",
            "DISCNUMBER=2/2"
        )
        val baos = ByteArrayOutputStream()
        fun writeLeInt(v: Int) {
            baos.write(v and 0xFF)
            baos.write((v ushr 8) and 0xFF)
            baos.write((v ushr 16) and 0xFF)
            baos.write((v ushr 24) and 0xFF)
        }
        val vendor = "reference libFLAC".toByteArray(Charsets.UTF_8)
        writeLeInt(vendor.size)
        baos.write(vendor)
        writeLeInt(entries.size)
        for (e in entries) {
            val b = e.toByteArray(Charsets.UTF_8)
            writeLeInt(b.size)
            baos.write(b)
        }

        val parsed = TagAndReplayGainParser.parseVorbisComments(baos.toByteArray())
        assertEquals(-6.40f, parsed.trackGainDb!!, 0.01f)
        assertEquals(0.987654f, parsed.trackPeak!!, 0.0001f)
        assertEquals(-7.25f, parsed.albumGainDb!!, 0.01f)
        assertEquals(0.991234f, parsed.albumPeak!!, 0.0001f)
        assertEquals("Daft Punk", parsed.albumArtist)
        assertEquals(4, parsed.trackNumber)
        assertEquals(2, parsed.discNumber)
    }

    @Test
    fun `id3v2_4 txxx utf8 and r128 gain values parse accurately`() {
        fun txxxFrame(key: String, value: String): ByteArray {
            val body = byteArrayOf(3) + key.toByteArray(Charsets.UTF_8) + byteArrayOf(0) + value.toByteArray(Charsets.UTF_8)
            val hdr = ByteArray(10)
            System.arraycopy("TXXX".toByteArray(Charsets.US_ASCII), 0, hdr, 0, 4)
            hdr[4] = ((body.size ushr 21) and 0x7F).toByte()
            hdr[5] = ((body.size ushr 14) and 0x7F).toByte()
            hdr[6] = ((body.size ushr 7) and 0x7F).toByte()
            hdr[7] = (body.size and 0x7F).toByte()
            return hdr + body
        }

        val frames = txxxFrame("REPLAYGAIN_ALBUM_GAIN", "-8.50 dB") +
            txxxFrame("R128_TRACK_GAIN", "-512") // -2.0 dB + 5.0 dB = +3.0 dB relative to RG2

        val id3Hdr = ByteArray(10)
        System.arraycopy("ID3".toByteArray(Charsets.US_ASCII), 0, id3Hdr, 0, 3)
        id3Hdr[3] = 4 // v2.4
        id3Hdr[6] = ((frames.size ushr 21) and 0x7F).toByte()
        id3Hdr[7] = ((frames.size ushr 14) and 0x7F).toByte()
        id3Hdr[8] = ((frames.size ushr 7) and 0x7F).toByte()
        id3Hdr[9] = (frames.size and 0x7F).toByte()

        val parsed = TagAndReplayGainParser.parseId3v2Tags(id3Hdr + frames)
        assertNotNull(parsed.albumGainDb)
        assertEquals(-8.50f, parsed.albumGainDb!!, 0.01f)
        assertNotNull(parsed.trackGainDb)
        assertEquals(3.0f, parsed.trackGainDb!!, 0.01f)
    }

    @Test
    fun `smart replaygain mode picks album when album sequence otherwise track and prevents clipping`() {
        val (offG, _) = TagAndReplayGainParser.resolveReplayGainDbAndPeak(ReplayGainMode.Off, -5f, 0.8f, -8f, 0.9f, true)
        assertNull(offG)

        val (smartSeq, _) = TagAndReplayGainParser.resolveReplayGainDbAndPeak(ReplayGainMode.Smart, -5f, 0.8f, -8f, 0.9f, true)
        assertEquals(-8f, smartSeq!!, 0.01f)

        val (smartShuffle, _) = TagAndReplayGainParser.resolveReplayGainDbAndPeak(ReplayGainMode.Smart, -5f, 0.8f, -8f, 0.9f, false)
        assertEquals(-5f, smartShuffle!!, 0.01f)

        // Peak protection: +12 dB gain with 0.9 peak should clamp multiplier <= 0.99 / 0.9
        val mult = TagAndReplayGainParser.computeLinearMultiplier(gainDb = 12f, peak = 0.9f, preampDb = 0f, preventClipping = true)
        assertEquals(0.99f / 0.9f, mult, 0.001f)

        val normalMult = TagAndReplayGainParser.computeLinearMultiplier(gainDb = -6f, peak = 0.5f, preampDb = 0f, preventClipping = true)
        assertEquals(10.0.pow(-6.0 / 20.0).toFloat(), normalMult, 0.001f)
    }
}
