package dev.dapdac

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.*
import android.media.audiofx.DynamicsProcessing
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.net.Socket
import kotlin.concurrent.thread

class SenderService : Service() {
    @Volatile private var running = false
    private var prevVol = -1
    private var muteEffect: DynamicsProcessing? = null
    private var effectSession = 0

    // Listener for the music player's session broadcast
    private val sessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION) return
            val sessionId = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0)
            val pkg = intent.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME) ?: return
            // Only mute if we don't already have an effect attached to this session
            if (sessionId != 0 && effectSession != sessionId) {
                attachMuteEffect(sessionId, pkg)
            }
        }
    }

    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent, f: Int, id: Int): Int {
        goForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, "Streaming to receiver")
        val transport = runCatching { Transport.valueOf(i.getStringExtra("transport") ?: "USB") }.getOrDefault(Transport.USB)
        val host = i.getStringExtra("host"); val usb = i.getStringExtra("usb")
        val mp = getSystemService(MediaProjectionManager::class.java)
            .getMediaProjection(i.getIntExtra("code", 0), i.getParcelableExtra<Intent>("data")!!)

        // Register for music player session broadcasts
        registerReceiver(sessionReceiver, IntentFilter(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION))

        // Fallback: if the user enabled the mute toggle, keep the old volume-zeroing behavior
        // as a safety net for apps that don't broadcast (games, YouTube, etc.).
        if (i.getBooleanExtra("mute", true)) {
            val am = getSystemService(AudioManager::class.java)
            prevVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            // Don't zero the volume here anymore. Let the effect handle it.
            // If the effect fails to attach (app didn't broadcast), the speaker stays loud.
            // That's the trade-off: apps that don't broadcast won't be muted.
        }

        running = true; Bus.txOn = true; Bus.txStatus = "Connecting…"
        thread { reconnectLoop(mp, transport, host, usb); stopSelf() }
        return START_NOT_STICKY
    }

    /** Attach a −200 dB DynamicsProcessing effect to the given session. */
    private fun attachMuteEffect(sessionId: Int, pkg: String) {
        try {
            // Release any previous effect
            muteEffect?.release()
            muteEffect = null

            val cfg = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2,      // channels (stereo)
                true,   // preEq in use
                0,      // no preEq bands
                true,   // mbc in use
                0,      // no mbc bands
                true,   // postEq in use
                0,      // no postEq bands
                true    // limiter in use
            ).build()

            val dp = DynamicsProcessing(0, sessionId, cfg)
            // Mute by slamming the input gain to -200 dB
            dp.setInputGain(-200f)
            dp.enabled = true
            muteEffect = dp
            effectSession = sessionId
            Bus.txStatus = "Muted $pkg (session $sessionId) — DAC still playing"
        } catch (e: Exception) {
            Bus.txStatus = "Couldn't mute $pkg: ${e.message}"
        }
    }

    private fun reconnectLoop(mp: MediaProjection, transport: Transport, host: String?, usb: String?) {
        var attempt = 0
        while (running) {
            try {
                attempt++
                if (attempt > 1) Bus.txStatus = "Reconnecting… (attempt $attempt)"
                streamOnce(mp, transport, host, usb)
                break
            } catch (e: Exception) {
                if (!running) break
                Bus.txStatus = "Connection lost — retrying in 2s (attempt $attempt)"
                Thread.sleep(2000)
            }
        }
        Bus.txStatus = "Stopped"
    }

    private fun streamOnce(mp: MediaProjection, transport: Transport, host: String?, usb: String?) {
        val rate = 48000
        val chunk = 1024 * 4
        val cfg = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
        val rec = AudioRecord.Builder().setAudioPlaybackCaptureConfig(cfg)
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build())
            .setBufferSizeInBytes(chunk * 16).build()
        var out: OutputStream? = null
        try {
            val o: OutputStream = if (transport == Transport.USB)
                (UsbLink.open(this, usb ?: throw IOException("usb")) ?: throw IOException("usb"))
            else
                Socket(host, PORT).also { it.tcpNoDelay = true }.getOutputStream()
            out = o
            o.write(ByteBuffer.allocate(12).putInt(MAGIC).putInt(rate).putInt(2).array())
            Bus.txStatus = when (transport) {
                Transport.USB -> "Streaming over USB cable"
                Transport.NETWORK -> "Streaming to $host"
                Transport.DIRECT -> "Streaming over Wi-Fi Direct ($host)"
                Transport.HOTSPOT -> "Streaming over hotspot ($host)"
            }
            rec.startRecording()
            val buf = ByteArray(chunk)
            while (running) {
                val n = rec.read(buf, 0, chunk)
                if (n > 0) o.write(buf, 0, n)
            }
        } finally {
            try { out?.close() } catch (_: Exception) {}
            rec.release()
        }
    }

    override fun onDestroy() {
        running = false; Bus.txOn = false
        try { unregisterReceiver(sessionReceiver) } catch (_: Exception) {}
        muteEffect?.release()
        muteEffect = null
        if (prevVol >= 0) getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_MUSIC, prevVol, 0)
    }
}
