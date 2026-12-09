package dev.dapdac

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.*
import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import androidx.core.content.ContextCompat
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.net.Socket
import kotlin.concurrent.thread

class SenderService : Service() {
    @Volatile private var running = false
    @Volatile private var destroying = false
    private var prevVol = -1
    private var mutedByUs = false
    private var muteEffect: DynamicsProcessing? = null
    private var effectSession = 0
    private var cmdReader: Thread? = null
    private var cmdSocket: Socket? = null
    private var projection: MediaProjection? = null
    @Volatile private var mutePoller: Thread? = null
    @Volatile private var activeTransport: Transport = Transport.USB
    @Volatile private var attempts = 0
    @Volatile private var lastMuteState = false

    private val sessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION) return
            val sessionId = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0)
            val pkg = intent.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME) ?: return
            if (sessionId != 0 && effectSession != sessionId) attachMuteEffect(sessionId, pkg)
        }
    }

    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent, f: Int, id: Int): Int {
        try {
            goForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, "Streaming to receiver")
            val transport = runCatching { Transport.valueOf(i.getStringExtra("transport") ?: "USB") }.getOrDefault(Transport.USB)
            activeTransport = transport
            val host = i.getStringExtra("host"); val usb = i.getStringExtra("usb")
            val rate = when (Bus.sampleRate) {
                48000, 32000, 24000, 16000 -> Bus.sampleRate
                else -> 48000
            }

            val mp: MediaProjection = try {
                getSystemService(MediaProjectionManager::class.java)
                    .getMediaProjection(i.getIntExtra("code", 0), i.getParcelableExtra<Intent>("data")!!)
            } catch (t: Throwable) {
                logCrash(this, t)
                Bus.txStatus = "Screen capture failed: ${t.message ?: t.javaClass.simpleName}"
                Bus.txOn = false
                stopSelf()
                return START_NOT_STICKY
            }

            try {
                projection = mp
                ContextCompat.registerReceiver(this, sessionReceiver,
                    IntentFilter(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION), ContextCompat.RECEIVER_EXPORTED)
            } catch (t: Throwable) { logCrash(this, t) }

            lastMuteState = Bus.mute
            if (i.getBooleanExtra("mute", true)) {
                applyVolumeMute()
                try { MediaControlListener.muteCurrentSession(this) } catch (t: Throwable) { logCrash(this, t) }
            }
            startMutePoller()

            Bus.senderCommandSink = { cmd -> thread(name = "cmd-send") { writeCommand(cmd) } }

            running = true; Bus.txOn = true; Bus.txStatus = "Connecting…"
            attempts = 0
            Bus.senderInfo = "${rate / 1000}.${(rate % 1000) / 100} kHz · ${transport.name} · starting"
            thread { try { reconnectLoop(mp, transport, host, usb, rate) } catch (t: Throwable) { logCrash(this, t) } finally { stopSelf() } }
        } catch (t: Throwable) {
            logCrash(this, t)
            Bus.txStatus = "Start failed: ${t.javaClass.simpleName}: ${t.message}"
            Bus.txOn = false
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun writeCommand(cmd: Int) {
        try {
            if (activeTransport == Transport.USB) {
                Bus.txStatus = "Sender-side remap is not available over USB (no reverse channel). Receiver-side remap still works."
                return
            }
            var waited = 0
            while ((cmdSocket == null || cmdSocket!!.isClosed) && waited < 5000 && running) {
                Thread.sleep(100); waited += 100
            }
            val socket = cmdSocket
            if (socket == null || socket.isClosed) {
                Bus.txStatus = "No command channel yet (not connected)"
                return
            }
            val o = socket.getOutputStream()
            o.write(cmd); o.flush()
            Bus.txStatus = "Sent CMD_$cmd → DAP"
        } catch (t: Throwable) {
            logCrash(this, t)
            Bus.txStatus = "Command write failed: ${t.javaClass.simpleName}: ${t.message ?: ""}"
        }
    }

    private fun applyVolumeMute() {
        try {
            val am = getSystemService(AudioManager::class.java)
            if (!mutedByUs) {
                prevVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                mutedByUs = true
            }
            if (am.getStreamVolume(AudioManager.STREAM_MUSIC) > 0) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            }
        } catch (t: Throwable) { logCrash(this, t) }
    }

    private fun startMutePoller() {
        if (mutePoller != null) return
        mutePoller = thread(name = "mute-poller") {
            while (running) {
                try {
                    if (Bus.mute) {
                        val am = getSystemService(AudioManager::class.java)
                        if (am.getStreamVolume(AudioManager.STREAM_MUSIC) > 0) applyVolumeMute()
                    }
                    // Re-apply DynamicsProcessing whenever the user flips mute on.
                    if (Bus.mute && !lastMuteState) {
                        try { MediaControlListener.muteCurrentSession(this@SenderService) } catch (_: Throwable) {}
                    }
                    lastMuteState = Bus.mute
                } catch (_: Throwable) {}
                Thread.sleep(100)
            }
        }
    }

    internal fun attachMuteEffect(sessionId: Int, pkg: String) {
        try {
            muteEffect?.release(); muteEffect = null
            val cfg = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2, true, 0, true, 0, true, 0, true
            ).setInputGainAllChannelsTo(-200f).build()
            val dp = DynamicsProcessing(0, sessionId, cfg)
            dp.enabled = true
            muteEffect = dp
            effectSession = sessionId
            Bus.txStatus = "Muted $pkg (session $sessionId) — DAC still playing"
        } catch (t: Throwable) {
            Bus.txStatus = "Session mute unavailable for $pkg: ${t.message ?: t.javaClass.simpleName}"
            try { muteEffect?.release() } catch (_: Throwable) {}
            muteEffect = null; effectSession = 0
        }
    }

    private fun reconnectLoop(mp: MediaProjection, transport: Transport, host: String?, usb: String?, rate: Int) {
        var attempt = 0
        val directFamily = transport == Transport.DIRECT || transport == Transport.HOTSPOT
        val maxAttempts = 30
        while (running && !destroying) {
            try {
                attempt++
                attempts = attempt
                if (mutedByUs || Bus.mute) applyVolumeMute()
                Bus.senderInfo = "${rate / 1000}.${(rate % 1000) / 100} kHz · ${transport.name} · attempt $attempt"
                if (attempt > 1) {
                    Bus.txStatus = if (directFamily) "Waiting for the DAP's listener… (attempt $attempt/$maxAttempts)"
                                    else "Reconnecting… (attempt $attempt/$maxAttempts)"
                }
                streamOnce(mp, transport, host, usb, rate)
                break
            } catch (e: java.net.ConnectException) {
                if (!running || destroying) break
                if (attempt >= maxAttempts) { Bus.txStatus = "Giving up after $maxAttempts attempts. Tap Start streaming again."; break }
                Bus.txStatus = if (directFamily) "Waiting for the DAP's listener… (attempt $attempt/$maxAttempts)"
                                else "Connection refused — is the DAP's receiver running? (attempt $attempt/$maxAttempts)"
                Thread.sleep(1500)
            } catch (t: Throwable) {
                if (!running || destroying) break
                if (attempt >= maxAttempts) { Bus.txStatus = "Giving up after $maxAttempts attempts. Tap Start streaming again."; break }
                Bus.txStatus = "Connection lost — retrying (attempt $attempt/$maxAttempts): ${t.javaClass.simpleName}"
                Thread.sleep(2000)
            }
        }
        if (!Bus.txStatus.startsWith("Giving up") && !destroying) Bus.txStatus = "Stopped"
    }

    private fun streamOnce(mp: MediaProjection, transport: Transport, host: String?, usb: String?, rate: Int) {
        val chunk = rate / 100 * 4
        val cfg = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
        val rec = try {
            AudioRecord.Builder().setAudioPlaybackCaptureConfig(cfg)
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build())
                .setBufferSizeInBytes(chunk * 16).build()
        } catch (t: Throwable) { throw IOException("AudioRecord init failed: ${t.message ?: t.javaClass.simpleName}") }

        var socket: Socket? = null
        var outStream: OutputStream? = null
        var inp: InputStream? = null
        var totalBytes = 0L
        try {
            if (transport == Transport.USB) {
                outStream = UsbLink.open(this, usb ?: throw IOException("no USB device name"))
                    ?: throw IOException("could not open the USB accessory")
            } else {
                val net = when (transport) {
                    Transport.HOTSPOT -> networkFor(this, host)
                    Transport.DIRECT -> networkFor(this, host, false)
                    else -> null
                }
                if (transport == Transport.HOTSPOT && net == null)
                    throw IOException("this phone isn't connected to the DAP's hotspot Wi-Fi (no route to $host)")
                val s = if (net != null) net.socketFactory.createSocket(host ?: throw IOException("no host"), PORT)
                        else Socket(host, PORT)
                s.tcpNoDelay = true
                socket = s; cmdSocket = s
                outStream = s.getOutputStream()
                inp = s.getInputStream()
            }

            (outStream as? UsbOut)?.let { inp = it.input() }
            val o: OutputStream = outStream ?: throw IOException("no output stream")
            o.write(ByteBuffer.allocate(16).putInt(MAGIC).putInt(rate).putInt(2).putInt(1).array())
            Bus.txStatus = when (transport) {
                Transport.USB -> "Streaming over USB cable"
                Transport.NETWORK -> "Streaming to $host"
                Transport.DIRECT -> "Streaming over Wi-Fi Direct ($host)"
                Transport.HOTSPOT -> "Streaming over hotspot ($host)"
            }

            if (cmdReader == null) {
                inp?.let { input ->
                    cmdReader = thread(name = "cmd-reader") {
                        val cmdBuf = ByteArray(1)
                        while (running && !destroying) {
                            try {
                                val n = input.read(cmdBuf)
                                if (n < 0) {
                                    // EOF: DAP closed the socket → treat as "DAP stopped."
                                    Bus.txStatus = "DAP stopped. Stopping."
                                    running = false
                                    stopSelf()
                                    break
                                }
                                if (n == 1) {
                                    val c = cmdBuf[0].toInt() and 0xFF
                                    if (c == CMD_SHUTDOWN) {
                                        Bus.txStatus = "DAP stopped. Stopping."
                                        running = false
                                        stopSelf()
                                        break
                                    }
                                    handleCommand(c)
                                }
                            } catch (_: IOException) {
                                // IOException on read → socket is gone → DAP stopped.
                                Bus.txStatus = "DAP stopped. Stopping."
                                running = false
                                stopSelf()
                                break
                            } catch (t: Throwable) { logCrash(this@SenderService, t); break }
                        }
                    }
                }
            }

            rec.startRecording()
            val buf = ByteArray(chunk)
            var lastData = System.nanoTime()
            var lastSilence = 0L
            var lastInfo = 0L
            while (running && !destroying) {
                val n = try { rec.read(buf, 0, chunk, AudioRecord.READ_NON_BLOCKING) } catch (_: Throwable) { -1 }
                if (n < 0) throw IOException("AudioRecord read failed")
                val now = System.nanoTime()
                if (n > 0) {
                    o.write(buf, 0, n)
                    totalBytes += n
                    lastData = now
                } else if (now - lastData > 250_000_000L && now - lastSilence >= 10_000_000L) {
                    java.util.Arrays.fill(buf, 0)
                    o.write(buf, 0, chunk)
                    totalBytes += chunk
                    lastSilence = now
                } else Thread.sleep(1)

                if (now - lastInfo > 1_000_000_000L) {
                    lastInfo = now
                    val kb = totalBytes / 1024
                    Bus.senderInfo = "${rate / 1000}.${(rate % 1000) / 100} kHz · ${transport.name} · ${kb} KiB · attempt $attempts"
                }
            }
        } finally {
            try { outStream?.close() } catch (_: Exception) {}
            try { rec.release() } catch (_: Exception) {}
            cmdReader?.interrupt(); cmdReader = null; cmdSocket = null
        }
    }

    private fun handleCommand(cmd: Int) {
        try {
            when (cmd) {
                CMD_PLAY -> Bus.txStatus = "Remote: play → ${runCatching { MediaControlListener.play() }.getOrDefault("error")}"
                CMD_PAUSE -> Bus.txStatus = "Remote: pause → ${runCatching { MediaControlListener.pause() }.getOrDefault("error")}"
                CMD_NEXT -> Bus.txStatus = "Remote: next → ${runCatching { MediaControlListener.next() }.getOrDefault("error")}"
                CMD_PREV -> Bus.txStatus = "Remote: prev → ${runCatching { MediaControlListener.prev() }.getOrDefault("error")}"
                CMD_VOL_UP, CMD_VOL_DOWN -> {
                    if (Bus.mute) {
                        Bus.txStatus = "Remote volume ignored (mute on; source silent)"
                    } else {
                        val am = getSystemService(AudioManager::class.java)
                        val dir = if (cmd == CMD_VOL_UP) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0)
                        Bus.txStatus = "Remote: source volume ${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}"
                    }
                }
                else -> Bus.txStatus = "Remote: unknown($cmd)"
            }
        } catch (t: Throwable) { logCrash(this, t) }
    }

    override fun onDestroy() {
        if (destroying) { try { super.onDestroy() } catch (_: Throwable) {}; return }
        destroying = true
        running = false
        Bus.txOn = false
        Bus.senderInfo = ""
        Bus.senderCommandSink = null
        try {
            val s = cmdSocket
            if (s != null && !s.isClosed) {
                thread { try { val o = s.getOutputStream(); o.write(CMD_SHUTDOWN); o.flush() } catch (_: Throwable) {} }
            }
        } catch (_: Throwable) {}
        try { mutePoller?.interrupt() } catch (_: Throwable) {}
        mutePoller = null
        try { unregisterReceiver(sessionReceiver) } catch (_: Throwable) {}
        // Intentionally do NOT release muteEffect or stop projection here — those have been the
        // native-abort candidates on Stop. Let the process teardown handle them.
        muteEffect = null
        try { cmdReader?.interrupt() } catch (_: Throwable) {}
        cmdReader = null
        val s = cmdSocket
        cmdSocket = null
        if (s != null) { thread { try { s.close() } catch (_: Throwable) {} } }
        projection = null
        restoreVolume()
        try { super.onDestroy() } catch (_: Throwable) {}
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        try { Bus.senderCommandSink = null } catch (_: Throwable) {}
        try { restoreVolume() } catch (_: Throwable) {}
        try { super.onTaskRemoved(rootIntent) } catch (_: Throwable) {}
    }

    private fun restoreVolume() {
        if (mutedByUs && prevVol >= 0) {
            try { getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_MUSIC, prevVol, 0) } catch (_: Throwable) {}
        }
        mutedByUs = false
    }
}
