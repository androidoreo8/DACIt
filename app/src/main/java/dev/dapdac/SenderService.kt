package dev.dapdac

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import java.io.DataOutputStream
import java.net.Socket
import kotlin.concurrent.thread

/** Runs on the source Android device: captures playback audio and sends it to the DAP. */
class SenderService : Service() {
    @Volatile private var running = false
    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent, f: Int, id: Int): Int {
        goForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, "Streaming to DAP")
        val host = i.getStringExtra("host")!!
        val mp = getSystemService(MediaProjectionManager::class.java)
            .getMediaProjection(i.getIntExtra("code", 0), i.getParcelableExtra<Intent>("data")!!)
        running = true
        thread { stream(mp, host); stopSelf() }
        return START_NOT_STICKY
    }

    private fun stream(mp: MediaProjection, host: String) {
        val rate = 48000
        val cfg = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
        val rec = AudioRecord.Builder().setAudioPlaybackCaptureConfig(cfg)
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build())
            .setBufferSizeInBytes(16384).build()
        try {
            Socket(host, PORT).use { s ->
                s.tcpNoDelay = true
                val o = DataOutputStream(s.getOutputStream())
                o.writeInt(MAGIC); o.writeInt(rate); o.writeInt(2); o.flush()
                rec.startRecording()
                val buf = ByteArray(4096)
                while (running) { val n = rec.read(buf, 0, buf.size); if (n > 0) o.write(buf, 0, n) }
            }
        } catch (e: Exception) {
        } finally { rec.release(); mp.stop() }
    }

    override fun onDestroy() { running = false }
}
