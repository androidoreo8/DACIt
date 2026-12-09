package dev.dapdac

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.*
import android.media.session.MediaSession
import android.os.Build
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import androidx.core.app.NotificationCompat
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
        const val ACTION_TOGGLE = "dev.dapdac.RX_TOGGLE"
        const val ACTION_NEXT = "dev.dapdac.RX_NEXT"
        const val ACTION_PREV = "dev.dapdac.RX_PREV"
        const val ACTION_END = "dev.dapdac.RX_END"
    }

    @Volatile private var running = false
    @Volatile private var destroying = false
    private var server: ServerSocket? = null
    private var cmdServer: ServerSocket? = null
    private var disco: DatagramSocket? = null
    @Volatile private var commandOut: OutputStream? = null
    private var activeSocket: Socket? = null
    @Volatile private var cmdIn: InputStream? = null
    @Volatile private var cmdSocketClient: Socket? = null
    private var mediaSession: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        mediaSession = MediaSession(this, "DACItRx").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { sendStreamOpcode(CMD_RESUME_STREAM); Bus.rxPaused = false }
                override fun onPause() { sendStreamOpcode(CMD_PAUSE_STREAM); Bus.rxPaused = true }
                override fun onSkipToNext() { forwardCommand(CMD_NEXT) }
                override fun onSkipToPrevious() { forwardCommand(CMD_PREV) }
                override fun onStop() { stopSelf() }
            })
            isActive = true
        }
    }
    override fun onBind(i: Intent?) = null

    private fun sendStreamOpcode(cmd: Int) {
        try {
            val co = commandOut ?: return
            co.write(cmd); co.flush()
        } catch (_: Throwable) {}
        updateNotification()
    }

    private fun forwardCommand(cmd: Int) {
        try {
            val co = commandOut ?: return
            co.write(cmd); co.flush()
        } catch (_: Throwable) {}
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        try {
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel("dac", "DACIt", NotificationManager.IMPORTANCE_LOW))
            goForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, "Receiver running")
            updateNotification()

            when (i?.action) {
                ACTION_TOGGLE -> {
                    if (Bus.rxPaused) { sendStreamOpcode(CMD_RESUME_STREAM); Bus.rxPaused = false }
                    else { sendStreamOpcode(CMD_PAUSE_STREAM); Bus.rxPaused = true }
                    return START_STICKY
                }
                ACTION_NEXT -> { forwardCommand(CMD_NEXT); return START_STICKY }
                ACTION_PREV -> { forwardCommand(CMD_PREV); return START_STICKY }
                ACTION_END -> { stopSelf(); return START_STICKY }
            }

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
                thread { try { cmdLoop() } catch (t: Throwable) { logCrash(this@ReceiverService, t) } }
            } else {
                Bus.rxStatus = "Receiver already running (network mode)"
            }
        } catch (t: Throwable) {
            logCrash(this, t)
            Bus.rxStatus = "Start failed: ${t.javaClass.simpleName}: ${t.message}"
        }
        return START_STICKY
    }

    private fun updateNotification() {
        fun pi(action: String, code: Int): PendingIntent = PendingIntent.getService(this, code,
            Intent(this, ReceiverService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val toggleIcon = if (Bus.rxPaused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause
        val builder = NotificationCompat.Builder(this, "dac")
            .setContentTitle("DACIt receiver")
            .setContentText(if (Bus.rxPaused) "Stream paused" else Bus.rxStatus)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(android.R.drawable.ic_media_previous, null, pi(ACTION_PREV, 11))
            .addAction(toggleIcon, null, pi(ACTION_TOGGLE, 12))
            .addAction(android.R.drawable.ic_media_next, null, pi(ACTION_NEXT, 14))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, null, pi(ACTION_END, 15))
            .setOngoing(true)
            .setStyle(NotificationCompat.MediaStyle()
                .setMediaSession(mediaSession?.sessionToken)
                .setShowActionsInCompactView(0, 1, 2))
        try {
            getSystemService(NotificationManager::class.java).notify(2, builder.build())
        } catch (_: Throwable) {}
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

    private fun cmdLoop() {
        var bound: ServerSocket? = null
        var tries = 0
        while (running && bound == null && tries < 20) {
            tries++
            try { bound = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(CMD_PORT)) } }
            catch (_: Exception) { if (!running) break; try { Thread.sleep(150) } catch (_: InterruptedException) { return } }
        }
        if (bound == null) return
        cmdServer = bound
        while (running) {
            try {
                val s = bound.accept()
                s.tcpNoDelay = true
                cmdSocketClient = s
                cmdIn = s.getInputStream()
                val cmdBuf = ByteArray(1)
                while (running) {
                    val n = cmdIn?.read(cmdBuf) ?: -1
                    if (n < 0) break
                    if (n == 1) {
                        val c = cmdBuf[0].toInt() and 0xFF
                        if (c == CMD_SHUTDOWN) {
                            Bus.rxStatus = "Sender stopped"
                            running = false
                            stopSelf()
                            break
                        }
                        handleIncoming(c)
                    }
                }
                try { s.close() } catch (_: Throwable) {}
                cmdIn = null
                cmdSocketClient = null
            } catch (_: InterruptedException) { return }
            catch (_: Exception) { if (!running) break }
        }
    }

    private fun handleIncoming(cmd: Int) {
        when (cmd) {
            CMD_VOL_UP -> {
                try {
                    val am = getSystemService(AudioManager::class.java)
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
                    Bus.rxStatus = "Forward volume: ${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}"
                } catch (_: Throwable) {}
            }
            CMD_VOL_DOWN -> {
                try {
                    val am = getSystemService(AudioManager::class.java)
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
                    Bus.rxStatus = "Forward volume: ${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}"
                } catch (_: Throwable) {}
            }
            else -> {}
        }
    }

    private fun loop() {
        var bound: ServerSocket? = null
        var tries = 0
        while (running && bound == null && tries < 20) {
            tries++
            try { bound = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(PORT)) } }
            catch (_: Exception) { if (!running) break; Bus.rxStatus = "Binding :$PORT… ($tries)"; try { Thread.sleep(150) } catch (_: InterruptedException) { return } }
        }
        if (bound == null) { Bus.rxStatus = "Could not bind :$PORT"; running = false; return }
        server = bound
        while (running) {
            Bus.rxStatus = "Waiting for a sender…"
            updateNotification()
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
                updateNotification()
                try { play(d, rate, ch) } catch (t: Throwable) { logCrash(this, t); Bus.rxStatus = "Play failed: ${t.javaClass.simpleName}: ${t.message}" }
                Bus.rxOn = false
                Bus.rxPaused = false
                Bus.rxStatus = "Sender stopped"
                Bus.audioInfo = ""
                updateNotification()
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
                try { Thread.sleep(500) } catch (_: InterruptedException) { return }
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
            updateNotification()
            try { play(d, rate, ch) } finally { commandOut = null }
        }
    }

    private fun avail(d: DataInputStream) = try { d.available() } catch (e: IOException) { 0 }

    private fun play(d: DataInputStream, rate: Int, ch: Int) {
        Bus.txStatus = Bus.txStatus // no-op
        Bus.rxStatus = "play start · rate=$rate ch=$ch"
        val am = getSystemService(AudioManager::class.java)
        val mask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val frame = 2 * ch
        val burst = rate / 100
        val chunk = burst * frame
        val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)

        try {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val target = maxOf(1, (max * 0.10f).roundToInt())
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        } catch (t: Throwable) { logCrash(this, t) }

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
        updateNotification()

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
            try { MediaControlListener.pause() } catch (_: Throwable) {}
            if (focusOk) { try { am.abandonAudioFocus(null) } catch (_: Throwable) {} }
        }
    }

    override fun onDestroy() {
        if (destroying) { try { super.onDestroy() } catch (_: Throwable) {}; return }
        destroying = true
        try {
            instance = null
            running = false; Bus.rxOn = false; Bus.rxPaused = false; Bus.rxStatus = "Stopped"; Bus.audioInfo = ""
            try {
                val co = commandOut
                if (co != null) {
                    thread { try { co.write(CMD_SHUTDOWN); co.flush() } catch (_: Throwable) {} }
                    try { Thread.sleep(50) } catch (_: InterruptedException) {}
                }
            } catch (_: Throwable) {}
            try { server?.close() } catch (_: Exception) {}
            try { cmdServer?.close() } catch (_: Exception) {}
            try { disco?.close() } catch (_: Exception) {}
            try { cmdSocketClient?.close() } catch (_: Exception) {}
            commandOut = null
            try { activeSocket?.close() } catch (_: Exception) {}
            activeSocket = null
            try { mediaSession?.release() } catch (_: Throwable) {}
            mediaSession = null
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
