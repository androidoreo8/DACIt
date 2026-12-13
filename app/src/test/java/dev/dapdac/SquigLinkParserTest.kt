package dev.dapdac

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SquigLinkParserTest {

    @Test
    fun `parses squig link preamp and pk lsc hsc filters`() {
        val raw = """
            # AutoEq profile
            Preamp: -4.8 dB
            Filter 1: ON LSC Fc 105 Hz Gain 4.5 dB Q 0.700
            Filter 2: ON PK Fc 1450 Hz Gain -3.2 dB Q 2.100
            Filter 3: OFF HSC Fc 8000 Hz Gain 2.0 dB Q 0.707
        """.trimIndent()

        val parsed = SquigLinkParser.parse(raw)
        assertNotNull(parsed)
        assertEquals(-4.8f, parsed!!.preampDb, 0.01f)
        assertEquals(3, parsed.filters.size)
        assertEquals("LSC", parsed.filters[0].type)
        assertTrue(parsed.filters[0].enabled)
        assertEquals(105f, parsed.filters[0].fcHz, 0.1f)
        assertEquals("PK", parsed.filters[1].type)
        assertEquals(-3.2f, parsed.filters[1].gainDb, 0.01f)
        assertEquals("HSC", parsed.filters[2].type)
        assertEquals(false, parsed.filters[2].enabled)

        val bq = SquigLinkParser.designBiquad("PK", 1000f, 6.0f, 1.41f, 192000)
        assertNotNull(bq)
        val gainAtCenter = bq!!.magnitudeDbAt(1000.0, 192000)
        assertEquals(6.0, gainAtCenter, 0.25)
    }
}
