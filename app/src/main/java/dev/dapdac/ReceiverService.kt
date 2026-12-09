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
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.*
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread
import kotlin.math.roundToInt

class ReceiverService : Service() {
    companion object {
        var instance: ReceiverService? = null
        private val commandQueue = ConcurrentLinkedQueue<Int>()
        fun sendCommandStatic(cmd: Int) { commandQueue.offer(cmd) }
    }

    @Volatile private var running = false
    @Volatile private var destroying = false
    private var server: ServerSocket? = null
    private var disco: DatagramSocket? = null
    @Volatile private var commandOut: OutputStream? = null
    private var activeSocket: Socket? = null

    override fun onCreate() { super.onCreate(); instance = this }
    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        try {
            goForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, "Receiver running")
            val acc = i?.getParcelableExtra<UsbAccessory>("acc")
            if (acc != null) {
                Bus.rxStatus = "Switching to USB accessory…"
                running = false
                server?.close(); server = null
                thread {
                    try {
                        Thread.sleep(80)
                        running = true
                        Bus.rxOn = true
                        Bus.rxStatus = "USB accessory received"
                        usbLoopRetry(acc)
                    } catch (t: Throwable) { logCrash(this@ReceiverService, t) }
                }
                return START_STICKY
            }
            if (!running) {
                running = true; Bus.rxOn = true
                Bus.rxStatus = "Network mode started"
                thread { try { discoveryLoop() } catch (t: Throwable) { logCrash(this@ReceiverService, t) } }
                thread { try { loop() } catch (t: Throwable) { logCrash(this@ReceiverService, t) } }
            } else {
                Bus.rxStatus = "Receiver already running (network mode)"
            }
        } catch (t: Throwable) {
            logCrash(this, t)
            Bus.rxStatus = "Start failed: ${t.javaClass.simpleName}: ${t.message}"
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
        var bound: ServerSocket? = null
        var tries = 0
        while (running && bound == null && tries < 20) {
            tries++
            try { bound = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(PORT)) } }
            catch (_: Exception) { if (!running) break; Bus.rxStatus = "Binding :$PORT… ($tries)"; Thread.sleep(150) }
        }
        if (bound == null) { Bus.rxStatus = "Could not bind :$PORT"; running = false; return }
        server = bound
        while (running) {
            Bus.rxStatus = "Waiting for a sender…"
            try {
                val s = server!!.accept()
                s.tcpNoDelay = true
                val d = DataInputStream(s.getInputStream().buffered(65536))
                val magic = d.readInt(); val rate = d.readInt(); val ch = d.readInt()
                try { d.readInt() } catch (_: Throwable) {}
                if (magic != MAGIC) { s.close(); continue }
                try { activeSocket?.close() } catch (_: Exception) {}
                activeSocket = s
                commandOut = s.getOutputStream()
                Bus.rxStatus = "Playing from ${s.inetAddress.hostAddress}"
                try { play(d, rate, ch) } catch (t: Throwable) { logCrash(this, t); Bus.rxStatus = "Play failed: ${t.javaClass.simpleName}: ${t.message}" }
            } catch (e: Exception) { if (!running) break }
        }
        try { activeSocket?.close() } catch (_: Exception) {}
        activeSocket = null; commandOut = null
        if (Bus.rxStatus.startsWith("Waiting for a sender")) Bus.rxStatus = "Network listener stopped"
    }

    private fun usbLoopRetry(acc: UsbAccessory) {
        var attempt = 0
        var failed = false
        while (running && attempt < 3) {
            attempt++
            try { usbOnce(acc); failed = false; break }
            catch (e: Exception) {
                if (!running) break
                failed = true
                Bus.rxStatus = "USB error: ${e.javaClass.simpleName}: ${e.message ?: ""} — retrying ($attempt/3)"
                Thread.sleep(500)
            }
        }
        if (failed) Bus.rxStatus += " — gave up, unplug and replug the cable"
        else if (Bus.rxStatus.startsWith("Playing")) Bus.rxStatus = "Waiting for a sender…"
    }

    private fun usbOnce(acc: UsbAccessory) {
        val pfd = getSystemService(UsbManager::class.java).openAccessory(acc) ?: run {
            Bus.rxStatus = "Failed to open USB accessory"; return
        }
        pfd.use {
            val stream = FileInputStream(it.fileDescriptor)
            val d = DataInputStream(AccStream(stream))
            Bus.rxStatus = "USB open, waiting for header…"
            val magic = d.readInt()
            val rate = d.readInt(); val ch = d.readInt()
            try { d.readInt() } catch (_: Throwable) {}
            if (magic != MAGIC) { Bus.rxStatus = "USB: bad magic"; return }
            commandOut = java.io.FileOutputStream(it.fileDescriptor)
            Bus.rxStatus = "Playing over USB cable"
            try { play(d, rate, ch) } finally { commandOut = null }
        }
    }

    private fun avail(d: DataInputStream) = try { d.available() } catch (e: IOException) { 0 }

    private fun play(d: DataInputStream, rate: Int, ch: Int) {
        val am = getSystemService(AudioManager::class.java)
        val mask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val frame = 2 * ch
        val burst = rate / 100
        val chunk = burst * frame
        val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)

        // Lower the DAP's media volume to ~10% of max so the stream doesn't blast.
        try {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val target = maxOf(1, (max * 0.10f).roundToInt())
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        } catch (t: Throwable) { logCrash(this, t) }

        // Request focus: pauses whatever local player was playing on the DAP.
        var focusOk = false
        try {
            @Suppress("DEPRECATION")
            val r = am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            focusOk = r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } catch (t: Throwable) { logCrash(this, t) }

        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(min * 4, chunk * 16))
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()

        val minFrames = maxOf(min / frame, 1)
        var lastLL = Bus.lowLatency
        var targetFrames = if (lastLL) minFrames else maxOf(minFrames * 2, burst * 3)
        if (targetFrames > t.bufferCapacityInFrames) targetFrames = t.bufferCapacityInFrames
        t.setBufferSizeInFrames(targetFrames)

        fun latencyMs(): Int = (t.bufferSizeInFrames.toLong() * 1000 / rate).toInt()
        fun info(drops: Int, underruns: Int): String =
            "${rate / 1000}.${(rate % 1000) / 100} kHz · $ch ch · 16-bit · buffer ${latencyMs()} ms" +
            " · underruns $underruns · drops $drops" + if (lastLL) " · low-latency" else ""

        Bus.rxStatus = "Playing: $rate Hz, $ch ch · buffer ${latencyMs()} ms"
        Bus.audioInfo = info(0, 0)

        val buf = ByteArray(chunk)
        var lastUnder = 0; var goodStreak = 0; var drops = 0; var shrinkAfter = 500
        try {
            t.write(ByteArray(chunk * 2), 0, chunk * 2)
            t.play()
            while (true) {
                var got = 0
                while (got < chunk) {
                    val n = d.read(buf, got, chunk - got)
                    if (n < 0) return
                    got += n
                }
                while (avail(d) > chunk * 20) { d.skipBytes(chunk); drops++ }
                t.write(buf, 0, chunk)

                val co = commandOut
                if (co != null) {
                    while (true) {
                        val cmd = commandQueue.poll() ?: break
                        try { co.write(cmd); co.flush(); Bus.rxStatus = "Command sent: $cmd" }
                        catch (t2: Throwable) {
                            Bus.rxStatus = "Command failed: ${t2.javaClass.simpleName}: ${t2.message ?: ""}"
                            commandOut = null; break
                        }
                    }
                } else if (commandQueue.isNotEmpty()) {
                    val n = commandQueue.size; commandQueue.clear()
                    Bus.rxStatus = "Commands unavailable on this transport ($n dropped)."
                }

                val nowLL = Bus.lowLatency
                if (nowLL != lastLL) {
                    lastLL = nowLL
                    val newTarget = if (nowLL) minFrames else maxOf(minFrames * 2, burst * 3)
                    t.setBufferSizeInFrames(minOf(newTarget, t.bufferCapacityInFrames))
                    goodStreak = 0
                    Bus.audioInfo = info(drops, lastUnder)
                }

                if (lastLL) {
                    val u = t.underrunCount
                    if (u != lastUnder) { lastUnder = u; Bus.audioInfo = info(drops, u) }
                } else {
                    val u = t.underrunCount
                    if (u != lastUnder) {
                        lastUnder = u; goodStreak = 0
                        shrinkAfter = minOf(shrinkAfter * 2, 6000)
                        val cur = t.bufferSizeInFrames
                        val grown = minOf(cur + burst * 2, t.bufferCapacityInFrames)
                        if (grown > cur) t.setBufferSizeInFrames(grown)
                        Bus.audioInfo = info(drops, u) + " (grew)"
                    } else if (++goodStreak > shrinkAfter) {
                        goodStreak = 0
                        val cur = t.bufferSizeInFrames
                        val smaller = maxOf(cur - burst, minFrames)
                        if (smaller < cur) { t.setBufferSizeInFrames(smaller); Bus.audioInfo = info(drops, lastUnder) }
                    }
                }
            }
        } catch (e: java.io.EOFException) {
        } finally {
            Bus.audioInfo = ""
            try { t.stop(); t.release() } catch (_: Throwable) {}
            // Pause whatever's playing locally (mimic wired-unplug), then release focus.
            try { MediaControlListener.pause() } catch (_: Throwable) {}
            if (focusOk) { try { am.abandonAudioFocus(null) } catch (_: Throwable) {} }
        }
    }

    override fun onDestroy() {
        if (destroying) { try { super.onDestroy() } catch (_: Throwable) {}; return }
        destroying = true
        try {
            instance = null
            running = false; Bus.rxOn = false; Bus.rxStatus = "Stopped"; Bus.audioInfo = ""
            try {
                val co = commandOut
                if (co != null) { co.write(CMD_SHUTDOWN); co.flush() }
            } catch (_: Throwable) {}
            try { server?.close() } catch (_: Exception) {}
            try { disco?.close() } catch (_: Exception) {}
            commandOut = null
            try { activeSocket?.close() } catch (_: Exception) {}
            activeSocket = null
        } catch (t: Throwable) { logCrash(this, t) }
        try { super.onDestroy() } catch (_: Throwable) {}
    }
}

class AccStream(private val fis: FileInputStream) : InputStream() {
    private val buf = ByteArray(16384)
    private var pos = 0
    private var end = 0
    private fun fill(): Boolean {
        val n = fis.read(buf, 0, buf.size)
        if (n <= 0) return false
        pos = 0; end = n; return true
    }
    override fun read(): Int { if (pos >= end && !fill()) return -1; return buf[pos++].toInt() and 0xFF }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (pos >= end && !fill()) return -1
        val n = minOf(len, end - pos)
        System.arraycopy(buf, pos, b, off, n); pos += n
        return n
    }
    override fun available() = end - pos
    override fun close() = fis.close()
}
