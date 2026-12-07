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
        val chunk = 1024 * 4  // 1024 frames of stereo 16-bit = one full block
        val cfg = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
        val rec = AudioRecord.Builder().setAudioPlaybackCaptureConfig(cfg)
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build())
            .setBufferSizeInBytes(chunk * 4).build()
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
            while (running) {
                val n = rec.read(buf, 0, chunk)   // blocking: always a full chunk
                if (n > 0) o.write(buf, 0, n)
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
