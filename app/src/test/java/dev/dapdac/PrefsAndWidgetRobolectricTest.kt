package dev.dapdac

import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrefsAndWidgetRobolectricTest {

    @Test
    fun `prefs persist direct transport and all v6 settings plus backup json roundtrip`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Bus.transport = Transport.DIRECT
        Bus.sampleRate = 384000
        Bus.bitDepth = 24
        Bus.senderAutoMatchRate = true
        Bus.rxUacEngineMode = UsbEngineMode.UacControl
        Bus.txRestoreVolumeOnStop = false
        Bus.localPlayerReplayGainMode = ReplayGainMode.Album
        Bus.localOutputTarget = LocalOutputTarget.ThisDevice
        Bus.mdnsEnabled = true

        val backupJson = Prefs.exportBackupJson(ctx)

        // Mutate state away before importing
        Bus.transport = Transport.USB
        Bus.sampleRate = 48000
        Bus.senderAutoMatchRate = false
        Bus.rxUacEngineMode = UsbEngineMode.AndroidHal
        Bus.localPlayerReplayGainMode = ReplayGainMode.Off
        Bus.localOutputTarget = LocalOutputTarget.Receiver
        Bus.mdnsEnabled = false
        Prefs.save(ctx)

        assertTrue(Prefs.importBackupJson(ctx, backupJson))
        assertEquals(Transport.DIRECT, Bus.transport)
        assertEquals(384000, Bus.sampleRate)
        assertEquals(24, Bus.bitDepth)
        assertTrue(Bus.senderAutoMatchRate)
        assertEquals(UsbEngineMode.UacControl, Bus.rxUacEngineMode)
        assertFalse(Bus.txRestoreVolumeOnStop)
        assertEquals(ReplayGainMode.Album, Bus.localPlayerReplayGainMode)
        assertEquals(LocalOutputTarget.ThisDevice, Bus.localOutputTarget)
        assertTrue(Bus.mdnsEnabled)
    }

    @Test
    fun `sender mute controller keeps volume safe by default and restores only on opt in clean stop`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val am = ctx.getSystemService(AudioManager::class.java)
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(10)
        val initialVol = (maxVol / 2).coerceAtLeast(5)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, initialVol, 0)

        Bus.mute = true
        Bus.muteMode = MuteMode.SessionAndMinVol
        Bus.txRestoreVolumeOnStop = false

        val ctrl = SenderMuteController(ctx)
        ctrl.start { false }
        assertTrue(am.getStreamVolume(AudioManager.STREAM_MUSIC) <= 1)

        // Default safety: clean stop must NOT blast speaker back up when txRestoreVolumeOnStop is false
        ctrl.stop(cleanStop = true)
        assertTrue(am.getStreamVolume(AudioManager.STREAM_MUSIC) <= 1)

        // Opt-in enabled: clean stop restores pre-mute volume; abrupt drop (cleanStop=false) keeps it muted
        am.setStreamVolume(AudioManager.STREAM_MUSIC, initialVol, 0)
        Bus.txRestoreVolumeOnStop = true
        ctrl.start { false }
        assertTrue(am.getStreamVolume(AudioManager.STREAM_MUSIC) <= 1)
        ctrl.stop(cleanStop = false)
        assertTrue(am.getStreamVolume(AudioManager.STREAM_MUSIC) <= 1)

        am.setStreamVolume(AudioManager.STREAM_MUSIC, initialVol, 0)
        ctrl.start { false }
        ctrl.stop(cleanStop = true)
        assertEquals(initialVol, am.getStreamVolume(AudioManager.STREAM_MUSIC))
    }

    @Test
    fun `widget refresh runs safely without crashing under robolectric context`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        DacItWidgetProvider.refreshAll(ctx)
    }
}
