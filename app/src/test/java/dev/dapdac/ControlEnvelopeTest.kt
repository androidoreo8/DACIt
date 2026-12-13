package dev.dapdac

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ControlEnvelopeTest {

    @Test
    fun `encode and decode capabilities payload preserves high rate and flags`() {
        val cap = CapabilitiesPayload(
            os = "Windows",
            maxRateHz = 384000,
            supportedRates = listOf(44100, 48000, 96000, 176400, 192000, 384000),
            supportsBitPerfect = true,
            supportsUacControl = true,
            supportsDop = true,
            activeOutLabel = "Topping D90SE"
        )
        val frame = ControlEnvelope.encodeCapabilities(cap)
        assertEquals(CMD_EXT_PREFIX, frame[0].toInt() and 0xFF)
        assertEquals(EXT_CAPABILITIES, frame[1].toInt() and 0xFF)

        val decoded = ControlEnvelope.decodeCapabilities(frame.copyOfRange(6, frame.size))
        assertNotNull(decoded)
        assertEquals("Windows", decoded!!.os)
        assertEquals(384000, decoded.maxRateHz)
        assertTrue(decoded.supportedRates.contains(384000))
        assertTrue(decoded.supportsBitPerfect)
        assertTrue(decoded.supportsUacControl)
        assertTrue(decoded.supportsDop)
        assertEquals("Topping D90SE", decoded.activeOutLabel)
    }

    @Test
    fun `encode and decode rate negotiation and clock sync roundtrip`() {
        val req = RateNegotiatePayload(
            requestedRateHz = 192000,
            requestedBitDepth = 24,
            preferDoP = false,
            grantedRateHz = 192000,
            reason = "DAC match"
        )
        val reqFrame = ControlEnvelope.encodeRateNegotiate(req)
        val decReq = ControlEnvelope.decodeRateNegotiate(reqFrame.copyOfRange(6, reqFrame.size))
        assertNotNull(decReq)
        assertEquals(192000, decReq!!.requestedRateHz)
        assertEquals(24, decReq.requestedBitDepth)
        assertEquals(192000, decReq.grantedRateHz)

        val sync = ClockSyncPayload(senderClockNs = 9876543210L, targetDriftPpm = 12.5f, nominalRateHz = 176400)
        val syncFrame = ControlEnvelope.encodeClockSync(sync)
        val decSync = ControlEnvelope.decodeClockSync(syncFrame.copyOfRange(6, syncFrame.size))
        assertNotNull(decSync)
        assertEquals(9876543210L, decSync!!.senderClockNs)
        assertEquals(12.5f, decSync.targetDriftPpm, 0.01f)
        assertEquals(176400, decSync.nominalRateHz)
    }

    @Test
    fun `control stream parser separates single byte cmds from ext frames fed one byte at a time`() {
        val singles = mutableListOf<Int>()
        val extFrames = mutableListOf<Pair<Int, ByteArray>>()
        val parser = ControlStreamParser(
            onSingleByte = { singles.add(it) },
            onExtFrame = { type, payload -> extFrames.add(type to payload) }
        )

        val metaFrame = ControlEnvelope.encodeMeta(
            title = "Midnight",
            artist = "Tidal",
            album = "HiRes",
            sourceLabel = "LocalPlayer",
            durationMs = 240_000L,
            positionMs = 15_000L,
            isPlaying = true,
            artHash = "abc123"
        )
        val pingFrame = ControlEnvelope.encodePing(424242L)
        val pongFrame = ControlEnvelope.encodePong(424242L, 505050L)

        val stream = byteArrayOf(CMD_STATE_PLAYING.toByte()) +
            metaFrame +
            byteArrayOf(CMD_VOL_UP.toByte()) +
            pingFrame +
            pongFrame +
            byteArrayOf(CMD_STATE_PAUSED.toByte())

        // Feed byte-by-byte to simulate fragmented TCP / USB AOA reads
        for (b in stream) {
            parser.feed(b.toInt())
        }

        assertEquals(listOf(CMD_STATE_PLAYING, CMD_VOL_UP, CMD_STATE_PAUSED), singles)
        assertEquals(3, extFrames.size)
        assertEquals(EXT_META, extFrames[0].first)
        assertEquals(EXT_PING, extFrames[1].first)
        assertEquals(EXT_PONG, extFrames[2].first)

        val parsedMeta = ControlEnvelope.decodeMeta(extFrames[0].second)
        assertNotNull(parsedMeta)
        assertEquals("Midnight", parsedMeta!!.title)
        assertEquals("Tidal", parsedMeta.artist)
        assertEquals(424242L, ControlEnvelope.decodePing(extFrames[1].second))
        assertEquals(424242L to 505050L, ControlEnvelope.decodePong(extFrames[2].second))

        val artFrame = ControlEnvelope.encodeArt("h9", byteArrayOf(1, 2, 3, 4))
        val artDec = ControlEnvelope.decodeArt(artFrame.copyOfRange(6, artFrame.size))
        assertNotNull(artDec)
        assertEquals("h9", artDec!!.first)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), artDec.second)
    }
}
