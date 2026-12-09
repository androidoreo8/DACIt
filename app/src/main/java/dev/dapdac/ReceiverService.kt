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
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread

class ReceiverService : Service() {
    companion object {
        var instance: ReceiverService? = null
        private val commandQueue = ConcurrentLinkedQueue<Int>()
        fun sendCommandStatic(cmd: Int) { commandQueue.offer(cmd) }
    }

    @Volatile private var running = false
    private var server: ServerSocket? = null
    private var disco: DatagramSocket? = null
    @Volatile private var commandOut: OutputStream? = null
    private var activeSocket: Socket? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        goForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, "Receiver running")
        val acc = i?.getParcelableExtra<UsbAccessory>("acc")
        if (acc != null) {
            Bus.rxStatus = "Switching to USB accessory…"
            running = false
            server?.close()
            server = null
            thread {
                Thread.sleep(80)
                running = true
                Bus.rxOn = true
                Bus.rxStatus = "USB accessory received"
                usbLoopRetry(acc)
            }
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
        var bound: ServerSocket? = null
        var tries = 0
        while (running && bound == null && tries < 20) {
            tries++
            try {
                bound = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(PORT)) }
            } catch (e: Exception) {
                if (!running) break
                Bus.rxStatus = "Binding :$PORT… (attempt $tries)"
                Thread.sleep(150)
            }
        }
        if (bound == null) {
            Bus.rxStatus = "Could not bind :$PORT — is another receiver running?"
            running = false
            return
        }
        server = bound
        while (running) {
            Bus.rxStatus = "Waiting for a sender…"
            try {
                val s = server!!.accept()
                s.tcpNoDelay = true
                val d = DataInputStream(s.getInputStream().buffered(65536))
                val magic = d.readInt()
                val rate = d.readInt()
                val ch = d.readInt()
                d.readInt() // cmd protocol version; network path doesn't use the carrier
                if (magic != MAGIC) { s.close(); continue }
                try { activeSocket?.close() } catch (_: Exception) {}
                activeSocket = s
                commandOut = s.getOutputStream()
                Bus.rxStatus = "Playing from ${s.inetAddress.hostAddress}"
                try {
                    play(d, rate, ch, usbCarrier = false)
                } catch (t: Throwable) {
                    Bus.rxStatus = "Play failed: ${t.javaClass.simpleName}: ${t.message ?: "no message"}"
                }
            } catch (e: Exception) { if (!running) break }
        }
        try { activeSocket?.close() } catch (_: Exception) {}
        activeSocket = null
        commandOut = null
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
                Bus.rxStatus = "USB error: ${e.javaClass.simpleName}: ${e.message ?: "no message"} — retrying ($attempt/3)"
                Thread.sleep(500)
            }
        }
        if (failed) Bus.rxStatus += " — gave up, unplug and replug the cable"
        else if (Bus.rxStatus.startsWith("Playing")) Bus.rxStatus = "Waiting for a sender…"
    }

    private fun usbOnce(acc: UsbAccessory) {
        val pfd = getSystemService(UsbManager::class.java).openAccessory(acc) ?: run {
            Bus.rxStatus = "Failed to open USB accessory"
            return
        }
        pfd.use {
            val stream = FileInputStream(it.fileDescriptor)
            val d = DataInputStream(AccStream(stream))
            Bus.rxStatus = "USB open, waiting for header…"
            val magic = d.readInt()
            val rate = d.readInt()
            val ch = d.readInt()
            val ver = try { d.readInt() } catch (_: Throwable) { 0 }
            if (magic != MAGIC) {
                Bus.rxStatus = "USB: bad magic, not our stream"
                return
            }
            val carrier = ver >= CMD_PROTO_VERSION
            commandOut = java.io.FileOutputStream(it.fileDescriptor)
            Bus.rxStatus = "Playing over USB cable" + if (carrier) " (commands enabled)" else ""
            try { play(d, rate, ch, usbCarrier = carrier) } finally { commandOut = null }
        }
    }

    private fun avail(d: DataInputStream) = try { d.available() } catch (e: IOException) { 0 }

    private fun play(d: DataInputStream, rate: Int, ch: Int, usbCarrier: Boolean) {
        val mask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val frame = 2 * ch
        val burst = rate / 100
        val chunk = burst * frame
        val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)

        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(min * 4, chunk * 16))
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()

        val minFrames = maxOf(min / frame, 1)
        var lastAppliedLowLatency = Bus.lowLatency
        var targetFrames = if (lastAppliedLowLatency) minFrames else maxOf(minFrames * 2, burst * 3)
        if (targetFrames > t.bufferCapacityInFrames) targetFrames = t.bufferCapacityInFrames
        t.setBufferSizeInFrames(targetFrames)

        fun latencyMs(): Int = (t.bufferSizeInFrames.toLong() * 1000 / rate).toInt()
        fun info(drops: Int, underruns: Int): String =
            "${rate / 1000}.${(rate % 1000) / 100} kHz · $ch ch · 16-bit · buffer ${latencyMs()} ms" +
            " · underruns $underruns · drops $drops" +
            if (lastAppliedLowLatency) " · low-latency" else ""

        Bus.rxStatus = "Playing: $rate Hz, $ch ch · buffer ${latencyMs()} ms"
        Bus.audioInfo = info(0, 0)

        val buf = ByteArray(chunk)
        var lastUnder = 0
        var goodStreak = 0
        var drops = 0
        var shrinkAfter = 500
        var cmdsSeen = 0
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

                // USB command carrier: peek the first 4 bytes of this chunk.
                var isCommandChunk = false
                if (usbCarrier && chunk >= 5) {
                    val b0 = buf[0].toInt() and 0xFF
                    val b1 = buf[1].toInt() and 0xFF
                    val b2 = buf[2].toInt() and 0xFF
                    val b3 = buf[3].toInt() and 0xFF
                    if (b0 == 0x44 && b1 == 0x41 && b2 == 0x43 && b3 == 0x43) {
                        // CMD_MAGIC (0x44414343) = 'D','A','C','C'
                        val cmd = buf[4].toInt() and 0xFF
                        isCommandChunk = true
                        cmdsSeen++
                        dispatchIncomingCommand(cmd)
                    }
                }

                if (!isCommandChunk) {
                    while (avail(d) > chunk * 20) { d.skipBytes(chunk); drops++ }
                    t.write(buf, 0, chunk)
                }

                val co = commandOut
                if (co != null) {
                    while (true) {
                        val cmd = commandQueue.poll() ?: break
                        try {
                            co.write(cmd)
                            co.flush()
                            Bus.rxStatus = "Command sent: $cmd"
                        } catch (t2: Throwable) {
                            Bus.rxStatus = "Command failed: ${t2.javaClass.simpleName}: ${t2.message ?: "no message"}"
                            commandOut = null
                            break
                        }
                    }
                } else if (commandQueue.isNotEmpty()) {
                    val n = commandQueue.size
                    commandQueue.clear()
                    Bus.rxStatus = "Commands unavailable on this transport ($n dropped)."
                }

                val nowLow = Bus.lowLatency
                if (nowLow != lastAppliedLowLatency) {
                    lastAppliedLowLatency = nowLow
                    val newTarget = if (nowLow) minFrames else maxOf(minFrames * 2, burst * 3)
                    t.setBufferSizeInFrames(minOf(newTarget, t.bufferCapacityInFrames))
                    goodStreak = 0
                    Bus.audioInfo = info(drops, lastUnder)
                }

                if (lastAppliedLowLatency) {
                    val u = t.underrunCount
                    if (u != lastUnder) {
                        lastUnder = u
                        Bus.audioInfo = info(drops, u)
                    }
                } else {
                    val u = t.underrunCount
                    if (u != lastUnder) {
                        lastUnder = u
                        goodStreak = 0
                        shrinkAfter = minOf(shrinkAfter * 2, 6000)
                        val current = t.bufferSizeInFrames
                        val grown = minOf(current + burst * 2, t.bufferCapacityInFrames)
                        if (grown > current) t.setBufferSizeInFrames(grown)
                        Bus.audioInfo = info(drops, u) + " (grew)"
                    } else if (++goodStreak > shrinkAfter) {
                        goodStreak = 0
                        val current = t.bufferSizeInFrames
                        val smaller = maxOf(current - burst, minFrames)
                        if (smaller < current) {
                            t.setBufferSizeInFrames(smaller)
                            Bus.audioInfo = info(drops, lastUnder)
                        }
                    }
                }
            }
        } catch (e: java.io.EOFException) {
        } finally {
            Bus.audioInfo = ""
            t.stop(); t.release()
        }
    }

    /** A command arrived from the sender over the USB carrier. Act on it locally. */
    private fun dispatchIncomingCommand(cmd: Int) {
        when (cmd) {
            CMD_VOL_UP, CMD_VOL_DOWN -> {
                try {
                    val am = getSystemService(AudioManager::class.java)
                    val dir = if (cmd == CMD_VOL_UP) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0)
                    Bus.rxStatus = "Forward volume: ${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}"
                } catch (t: Throwable) {
                    Bus.rxStatus = "Forward volume failed: ${t.javaClass.simpleName}"
                }
            }
            CMD_PLAY -> Bus.rxStatus = "Forward play → ${runCatching { MediaControlListener.play() }.getOrDefault("no controller")}"
            CMD_PAUSE -> Bus.rxStatus = "Forward pause → ${runCatching { MediaControlListener.pause() }.getOrDefault("no controller")}"
            CMD_NEXT -> Bus.rxStatus = "Forward next → ${runCatching { MediaControlListener.next() }.getOrDefault("no controller")}"
            CMD_PREV -> Bus.rxStatus = "Forward prev → ${runCatching { MediaControlListener.prev() }.getOrDefault("no controller")}"
            else -> Bus.rxStatus = "Forward unknown($cmd)"
        }
    }

    override fun onDestroy() {
        instance = null
        running = false; Bus.rxOn = false; Bus.rxStatus = "Stopped"; Bus.audioInfo = ""
        try { server?.close() } catch (_: Exception) {}
        try { disco?.close() } catch (_: Exception) {}
        commandOut = null
        try { activeSocket?.close() } catch (_: Exception) {}
        activeSocket = null
        super.onDestroy()
    }
}

class AccStream(private val fis: java.io.FileInputStream) : InputStream() {
    private val buf = ByteArray(16384)
    private var pos = 0
    private var end = 0
    private fun fill(): Boolean {
        val n = fis.read(buf, 0, buf.size)
        if (n <= 0) return false
        pos = 0; end = n; return true
    }
    override fun read(): Int {
        if (pos >= end && !fill()) return -1
        return buf[pos++].toInt() and 0xFF
    }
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
