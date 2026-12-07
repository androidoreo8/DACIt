package dev.dapdac

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.*
import android.os.Build
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import java.io.DataInputStream
import java.io.FileInputStream
import java.net.*
import kotlin.concurrent.thread

/** Runs on the DAP: plays the incoming stream through its DAC. */
class ReceiverService : Service() {
    @Volatile private var running = false
    private var server: ServerSocket? = null
    private var disco: DatagramSocket? = null
    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        goForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, "Receiver running")
        val acc = i?.getParcelableExtra<UsbAccessory>("acc")
        if (!running) {
            running = true; Bus.rxOn = true
            if (acc == null) {
                Bus.rxStatus = "Network mode started"
                thread { discoveryLoop() }
                thread { loop() }
            } else {
                Bus.rxStatus = "USB accessory received at startup"
                thread { usbLoop(acc) }
            }
        } else if (acc != null) {
            Bus.rxStatus = "USB accessory received (service already running)"
            thread { usbLoop(acc) }
        } else {
            Bus.rxStatus = "Start command with no USB accessory (network only)"
        }
        return START_STICKY
    }

    private fun discoveryLoop() {
        try {
            val s = DatagramSocket(DISCO_PORT); disco = s
            val buf = ByteArray(64)
            while (running) {
                val p = DatagramPacket(buf, buf.size); s.receive(p)
                if (String(p.data, 0, p.length) == "DAPDAC?") {
                    val r = "DAPDAC!${Build.MODEL}".toByteArray()
                    s.send(DatagramPacket(r, r.size, p.address, p.port))
                }
            }
        } catch (_: Exception) {}
    }

    private fun loop() {
        server = ServerSocket(PORT)
        while (running) {
            Bus.rxStatus = "Waiting for a sender…"
            try {
                server!!.accept().use { s ->
                    s.tcpNoDelay = true
                    val d = DataInputStream(s.getInputStream().buffered(65536))
                    if (d.readInt() != MAGIC) return@use
                    Bus.rxStatus = "Playing from ${s.inetAddress.hostAddress}"
                    play(d, d.readInt(), d.readInt())
                }
            } catch (e: Exception) { if (!running) break }
        }
    }

    private fun usbLoop(acc: UsbAccessory) {
        val pfd = getSystemService(UsbManager::class.java).openAccessory(acc) ?: run {
            Bus.rxStatus = "Failed to open USB accessory"
            return
        }
        try {
            pfd.use {
                val d = DataInputStream(FileInputStream(it.fileDescriptor).buffered(16384))
                if (d.readInt() != MAGIC) {
                    Bus.rxStatus = "USB: bad magic, not our stream"
                    return
                }
                Bus.rxStatus = "Playing over USB cable"
                play(d, d.readInt(), d.readInt())
            }
        } catch (e: Exception) {
            Bus.rxStatus = "USB error: ${e.message ?: e::class.simpleName}"
        }
        Bus.rxStatus = "Waiting for a sender…"
    }

    private fun avail(d: DataInputStream) = try { d.available() } catch (e: java.io.IOException) { 0 }

    private fun play(d: DataInputStream, rate: Int, ch: Int) {
        Bus.rxStatus = "Playing: $rate Hz, $ch ch"
        val mask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val frame = 2 * ch
        val burst = rate / 100 // 10 ms in frames
        val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(min, burst * frame * 64)) // bigger buffer = fewer dropouts
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY).build()
        t.setBufferSizeInFrames(minOf(maxOf(min / frame, burst * 3), t.getBufferCapacityInFrames()))
        val buf = ByteArray(burst * frame)
        var under = 0
        try {
            t.write(ByteArray(buf.size * 2), 0, buf.size * 2)
            t.play()
            while (true) {
                d.readFully(buf)
                while (avail(d) > buf.size * 20) d.skipBytes(buf.size)
                t.write(buf, 0, buf.size)
                val u = t.getUnderrunCount()
                if (u != under) {
                    under = u
                    t.setBufferSizeInFrames(minOf(t.getBufferSizeInFrames() + burst, t.getBufferCapacityInFrames()))
                }
            }
        } catch (e: java.io.EOFException) {
        } finally { t.stop(); t.release() }
    }

    override fun onDestroy() {
        running = false; Bus.rxOn = false; Bus.rxStatus = "Stopped"
        server?.close(); disco?.close()
    }
}
