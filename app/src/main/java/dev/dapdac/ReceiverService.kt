package dev.dapdac

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.*
import java.io.DataInputStream
import java.net.ServerSocket
import kotlin.concurrent.thread

/** Runs on the DAP: accepts a stream and plays it through the DAP's DAC. */
class ReceiverService : Service() {
    @Volatile private var running = false
    private var server: ServerSocket? = null
    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        goForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, "Listening on port $PORT")
        if (!running) { running = true; thread { loop() } }
        return START_STICKY
    }

    private fun loop() {
        server = ServerSocket(PORT)
        while (running) {
            try {
                server!!.accept().use { s ->
                    s.tcpNoDelay = true
                    val d = DataInputStream(s.getInputStream().buffered(65536))
                    if (d.readInt() != MAGIC) return@use
                    play(d, d.readInt(), d.readInt())
                }
            } catch (e: Exception) { if (!running) break }
        }
    }

    private fun play(d: DataInputStream, rate: Int, ch: Int) {
        val mask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(min * 4) // raise multiplier if you hear dropouts
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY).build()
        val buf = ByteArray(4096)
        t.play()
        try { while (true) { d.readFully(buf); t.write(buf, 0, buf.size) } }
        catch (e: java.io.EOFException) {}
        finally { t.stop(); t.release() }
    }

    override fun onDestroy() { running = false; server?.close() }
}
