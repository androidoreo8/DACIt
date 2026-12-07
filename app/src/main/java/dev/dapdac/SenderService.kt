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

/** Runs on the source phone: captures playback audio, optionally mutes local output, streams to the DAP. */
class SenderService : Service() {
    @Volatile private var running = false
    private var prevVol = -1
    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent, f: Int, id: Int): Int {
        goForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, "Streaming to receiver")
        val host = i.getStringExtra("host"); val usb = i.getStringExtra("usb")
        val mp = getSystemService(MediaProjectionManager::class.java)
            .getMediaProjection(i.getIntExtra("code", 0), i.getParcelableExtra<Intent>("data")!!)
        // NOTE: muting the source speaker also mutes the captured stream — Android limitation.
        if (i.getBooleanExtra("mute", true)) {
            val am = getSystemService(AudioManager::class.java)
            prevVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        }
        running = true; Bus.txOn = true; Bus.txStatus = "Connecting…"
        thread { stream(mp, host, usb); stopSelf() }
        return START_NOT_STICKY
    }

    private fun stream(mp: MediaProjection, host: String?, usb: String?) {
        val rate = 48000
        val chunk = rate / 100 * 4 // 10 ms of stereo 16-bit
        val cfg = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
        val rec = AudioRecord.Builder().setAudioPlaybackCaptureConfig(cfg)
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build())
            .setBufferSizeInBytes(chunk * 8).build()
        var end = "Stopped"
        var out: OutputStream? = null
        try {
            val o: OutputStream = if (usb != null)
                (UsbLink.open(this, usb) ?: throw IOException("usb"))
            else
                Socket(host, PORT).also { it.tcpNoDelay = true }.getOutputStream()
            out = o
            o.write(ByteBuffer.allocate(12).putInt(MAGIC).putInt(rate).putInt(2).array())
            Bus.txStatus = if (usb != null) "Streaming over USB cable" else "Streaming to $host"
            rec.startRecording()
            val buf = ByteArray(chunk)
            var last = System.nanoTime()
            while (running) {
                val n = rec.read(buf, 0, chunk, AudioRecord.READ_NON_BLOCKING)
                val now = System.nanoTime()
                if (n > 0) { o.write(buf, 0, n); last = now }
                else if (now - last > 10_000_000L) {
                    java.util.Arrays.fill(buf, 0); o.write(buf, 0, chunk); last = now
                } else Thread.sleep(1)
            }
        } catch (e: Exception) {
            if (running) end = "Couldn't reach the receiver"
        } finally {
            try { out?.close() } catch (_: Exception) {}
            rec.release(); mp.stop(); Bus.txStatus = end
        }
    }

    override fun onDestroy() {
        running = false; Bus.txOn = false
        if (prevVol >= 0) getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_MUSIC, prevVol, 0)
    }
}
