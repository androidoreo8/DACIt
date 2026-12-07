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

class ReceiverService : Service() {
    @Volatile private var running = false
    private var server: ServerSocket? = null
    private var disco: DatagramSocket? = null
    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        goForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, "Receiver running")
        val acc = i?.getParcelableExtra<UsbAccessory>("acc")
        if (acc != null) {
            Bus.rxStatus = "Switching to USB accessory…"
            running = false
            server?.close()
            server = null
            Thread.sleep(80)
            running = true
            Bus.rxOn = true
            Bus.rxStatus = "USB accessory received"
            thread { usbLoopRetry(acc) }
            return START_STICKY
        }
        if (!running) {
            running = true; Bus.rxOn = true
            Bus.rxStatus = "Network mode started"
            thread { discoveryLoop() }
            thread { loop() }
        } else {
            Bus.rxStatus = "Receiver already running (network mode)"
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
        if (Bus.rxStatus.startsWith("Waiting for a sender")) Bus.rxStatus = "Network listener stopped"
    }

    private fun usbLoopRetry(acc: UsbAccessory) {
        var attempt = 0
        while (running && attempt < 3) {
            attempt++
            try {
                usbOnce(acc)
                break
            } catch (e: Exception) {
                if (!running) break
                Bus.rxStatus = "USB error: ${e.message ?: "unknown"} — retrying (${attempt}/3)"
                Thread.sleep(500)
            }
        }
        Bus.rxStatus = "Waiting for a sender…"
    }

    private fun usbOnce(acc: UsbAccessory) {
        val pfd = getSystemService(UsbManager::class.java).openAccessory(acc) ?: run {
            Bus.rxStatus = "Failed to open USB accessory"
            return
        }
        pfd.use {
            val d = DataInputStream(FileInputStream(it.fileDescriptor).buffered(16384))
            Bus.rxStatus = "USB open, waiting for header…"
            if (d.readInt() != MAGIC) {
                Bus.rxStatus = "USB: bad magic, not our stream"
                return
            }
            Bus.rxStatus = "Playing over USB cable"
            play(d, d.readInt(), d.readInt())
        }
    }

    private fun play(d: DataInputStream, rate: Int, ch: Int) {
        Bus.rxStatus = "Playing: $rate Hz, $ch ch"
        val mask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val frame = 2 * ch
        val chunk = 1024 * frame
        val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(min * 12, chunk * 8))
            .build()
        val buf = ByteArray(chunk)
        var silentChunks = 0
        var playing = false
        try {
            t.write(ByteArray(chunk * 4), 0, chunk * 4)
            t.play()
            playing = true
            while (true) {
                var got = 0
                while (got < chunk) {
                    val n = d.read(buf, got, chunk - got)
                    if (n < 0) return
                    got += n
                }
                val isSilent = buf.all { it == 0.toByte() }
                if (isSilent) {
                    silentChunks++
                    if (silentChunks > 20 && playing) { t.pause(); playing = false }
                    if (!playing) continue
                } else {
                    if (!playing) {
                        t.play(); playing = true
                        t.write(ByteArray(chunk), 0, chunk)
                    }
                    silentChunks = 0
                }
                t.write(buf, 0, chunk)
            }
        } catch (e: java.io.EOFException) {
        } finally { t.stop(); t.release() }
    }

    override fun onDestroy() {
        running = false; Bus.rxOn = false; Bus.rxStatus = "Stopped"
        server?.close(); disco?.close()
    }
}
