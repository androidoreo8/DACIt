package dev.dapdac

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UsbUacParserTest {

    @Test
    fun `parses uac1 discrete and high rate descriptors plus feature unit`() {
        // Synthetic USB descriptor chain:
        // 1) Standard Interface Descriptor: Audio (0x01), AudioControl (0x01), proto 0x00 (UAC1)
        // 2) CS_INTERFACE Feature Unit (id=5, mute + vol bits = 0x03)
        // 3) Standard Interface Descriptor: Audio (0x01), AudioStreaming (0x02), proto 0x00
        // 4) CS_INTERFACE FORMAT_TYPE_I (subframe=3 => 24-bit, 3 discrete rates: 48k, 96k, 192k)
        val desc = byteArrayOf(
            // AudioControl Interface
            9, 0x04, 0, 0, 0, 0x01, 0x01, 0x00, 0,
            // CS Header UAC 1.00
            9, 0x24, 0x01, 0x00, 0x01, 0x1E, 0x00, 0x01, 0x01,
            // CS Feature Unit (len=9, id=5, source=1, ctrlSize=1, bmaControls[0]=0x03 mute+vol)
            9, 0x24, 0x06, 0x05, 0x01, 0x01, 0x03, 0x00, 0x00,
            // AudioStreaming Interface
            9, 0x04, 1, 1, 1, 0x01, 0x02, 0x00, 0,
            // FORMAT_TYPE I: len=17, type=0x01, ch=2, subframe=3 (24-bit), bitRes=24, samFreqType=3
            17, 0x24, 0x02, 0x01, 2, 3, 24, 3,
            // 48000 = 0x00BB80 LE
            0x80.toByte(), 0xBB.toByte(), 0x00,
            // 96000 = 0x017700 LE
            0x00, 0x77, 0x01,
            // 192000 = 0x02EE00 LE
            0x00, 0xEE.toByte(), 0x02
        )

        val info = UsbUacDriver.parseUsbAudioDescriptors(desc)
        assertFalse(info.isUac2)
        assertEquals(listOf(5), info.featureUnitIds)
        assertTrue(info.featureHasMute)
        assertTrue(info.featureHasVolume)
        assertEquals(24, info.maxBitDepth)
        assertEquals(listOf(48000, 96000, 192000), info.supportedRates)
        assertEquals(192000, info.maxSampleRateHz)
        assertTrue(info.supportsNativeDsdOrDopAlt)
    }

    @Test
    fun `parses uac2 clock source and feature unit controls`() {
        val desc = byteArrayOf(
            // AudioControl UAC2 (proto = 0x20)
            9, 0x04, 0, 0, 0, 0x01, 0x01, 0x20, 0,
            // CS Header UAC 2.00
            9, 0x24, 0x01, 0x00, 0x02, 0x08, 0x20, 0x00, 0x00,
            // UAC2 Clock Source (subType 0x0A, clockId=40)
            8, 0x24, 0x0A, 40, 0x03, 0x07, 0x00, 0x00,
            // UAC2 Feature Unit (subType 0x06, id=11, bmaControls[0]=0x0F mute+vol rw)
            10, 0x24, 0x06, 11, 1, 0x0F, 0x0F, 0x00, 0x00, 0x00,
            // AudioStreaming UAC2
            9, 0x04, 1, 1, 1, 0x01, 0x02, 0x20, 0,
            // UAC2 FORMAT_TYPE I (subslot=4, bitRes=32)
            6, 0x24, 0x02, 0x01, 4, 32
        )

        val info = UsbUacDriver.parseUsbAudioDescriptors(desc)
        assertTrue(info.isUac2)
        assertEquals(listOf(40), info.clockSourceIds)
        assertEquals(listOf(11), info.featureUnitIds)
        assertTrue(info.featureHasMute)
        assertTrue(info.featureHasVolume)
        assertEquals(32, info.maxBitDepth)
        assertEquals(384000, info.maxSampleRateHz)
        assertTrue(info.supportsNativeDsdOrDopAlt)
    }
}
