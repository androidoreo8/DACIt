package dev.dapdac

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.net.Socket
import kotlin.concurrent.thread

class SenderService : Service() {
    @Volatile private var running = false
    private var prevVol = -1
    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent, f: Int, id: Int): Int {
        goForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, "Streaming to receiver")
        val transport = runCatching { Transport.valueOf(i.getStringExtra("transport") ?: "USB") }.getOrDefault(Transport.USB)
        val host = i.getStringExtra("host"); val usb = i.getStringExtra("usb")
        val mp = getSystemService(MediaProjectionManager::class.java)
            .getMediaProjection(i.getIntExtra("code", 0), i.getParcelableExtra<Intent>("data")!!)
        if (i.getBooleanExtra("mute", true)) {
            val am = getSystemService(AudioManager::class.java)
            prevVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        }
        running = true; Bus.txOn = true; Bus.txStatus = "Connecting…"
        thread { reconnectLoop(mp, transport, host, usb); stopSelf() }
        return START_NOT_STICKY
    }

    /** Outer retry loop: keeps trying until the user presses Stop. */
    private fun reconnectLoop(mp: MediaProjection, transport: Transport, host: String?, usb: String?) {
        var attempt = 0
        while (running) {
            try {
                attempt++
                if (attempt > 1) Bus.txStatus = "Reconnecting… (attempt $attempt)"
                streamOnce(mp, transport, host, usb)
                // If streamOnce returned normally, the user stopped it.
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
        if (prevVol >= 0) getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_MUSIC, prevVol, 0)
    }
}
