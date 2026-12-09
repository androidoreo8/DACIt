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
    private var prevVol = -1
    private var mutedByUs = false
    private var muteEffect: DynamicsProcessing? = null
    private var effectSession = 0
    private var cmdReader: Thread? = null
    private var cmdSocket: Socket? = null
    private var projection: MediaProjection? = null
    @Volatile private var mutePoller: Thread? = null
    @Volatile private var commandOut: OutputStream? = null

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
        goForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, "Streaming to receiver")
        val transport = runCatching { Transport.valueOf(i.getStringExtra("transport") ?: "USB") }.getOrDefault(Transport.USB)
        val host = i.getStringExtra("host"); val usb = i.getStringExtra("usb")
        val rate = when (Bus.sampleRate) {
            48000, 32000, 24000, 16000 -> Bus.sampleRate
            else -> 48000
        }

        val mp: MediaProjection = try {
            getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(i.getIntExtra("code", 0), i.getParcelableExtra<Intent>("data")!!)
        } catch (t: Throwable) {
            Bus.txStatus = "Screen capture failed: ${t.message ?: t.javaClass.simpleName}"
            Bus.txOn = false
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            projection = mp
            ContextCompat.registerReceiver(this, sessionReceiver,
                IntentFilter(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION), ContextCompat.RECEIVER_EXPORTED)
        } catch (t: Throwable) {
            Bus.txStatus = "Mute unavailable: ${t.message ?: t.javaClass.simpleName}"
        }

        if (i.getBooleanExtra("mute", true)) {
            applyVolumeMute()
            MediaControlListener.muteCurrentSession(this)
            startMutePoller()
        }

        // Bridge for MainActivity to push media commands into the open socket.
        Bus.senderCommandSink = { cmd -> writeCommand(cmd) }

        running = true; Bus.txOn = true; Bus.txStatus = "Connecting…"
        thread { reconnectLoop(mp, transport, host, usb, rate); stopSelf() }
        return START_NOT_STICKY
    }

    private fun writeCommand(cmd: Int) {
        val co = commandOut ?: run {
            Bus.txStatus = "No command channel yet (not connected)"
            return
        }
        try {
            co.write(cmd); co.flush()
            Bus.txStatus = "Sent CMD_$cmd → DAP"
        } catch (t: Throwable) {
            Bus.txStatus = "Command write failed: ${t.javaClass.simpleName}: ${t.message ?: ""}"
            commandOut = null
        }
    }

    private fun applyVolumeMute() {
        try {
            val am = getSystemService(AudioManager::class.java)
            if (!mutedByUs) {
                prevVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                mutedByUs = true
            }
            if (am.getStreamVolume(AudioManager.STREAM_MUSIC) > 1) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, 1, 0)
            }
        } catch (t: Throwable) {
            Bus.txStatus = "Volume mute failed: ${t.javaClass.simpleName}: ${t.message ?: ""}"
        }
    }

    private fun startMutePoller() {
        if (mutePoller != null) return
        mutePoller = thread(name = "mute-poller") {
            val am = getSystemService(AudioManager::class.java)
            while (running) {
                try {
                    // Hard-lock: any app or user can raise the slider; clamp back on every tick.
                    if (Bus.mute && am.getStreamVolume(AudioManager.STREAM_MUSIC) > 1) applyVolumeMute()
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
        while (running) {
            try {
                attempt++
                if (mutedByUs || Bus.mute) applyVolumeMute()
                if (attempt > 1) {
                    Bus.txStatus = if (directFamily) "Waiting for the DAP's listener… (attempt $attempt/$maxAttempts)"
                                    else "Reconnecting… (attempt $attempt/$maxAttempts)"
                }
                streamOnce(mp, transport, host, usb, rate)
                break
            } catch (e: java.net.ConnectException) {
                if (!running) break
                if (attempt >= maxAttempts) { Bus.txStatus = "Giving up after $maxAttempts attempts. Tap Start streaming again."; break }
                Bus.txStatus = if (directFamily) "Waiting for the DAP's listener… (attempt $attempt/$maxAttempts)"
                                else "Connection refused — is the DAP's receiver running? (attempt $attempt/$maxAttempts)"
                Thread.sleep(1500)
            } catch (e: Exception) {
                if (!running) break
                if (attempt >= maxAttempts) { Bus.txStatus = "Giving up after $maxAttempts attempts. Tap Start streaming again."; break }
                Bus.txStatus = "Connection lost — retrying (attempt $attempt/$maxAttempts): ${e.javaClass.simpleName}"
                Thread.sleep(2000)
            }
        }
        if (Bus.txStatus.startsWith("Giving up")) { Bus.txOn = false; stopSelf() } else Bus.txStatus = "Stopped"
    }

    private fun streamOnce(mp: MediaProjection, transport: Transport, host: String?, usb: String?, rate: Int) {
        val chunk = rate / 100 * 4
        val cfg = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
        val rec = AudioRecord.Builder().setAudioPlaybackCaptureConfig(cfg)
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build())
            .setBufferSizeInBytes(chunk * 16).build()

        var socket: Socket? = null
        var outStream: OutputStream? = null
        var inp: InputStream? = null
        try {
            if (transport == Transport.USB) {
                outStream = UsbLink.open(this, usb ?: throw IOException("no USB device name"))
                    ?: throw IOException("could not open the USB accessory")
            } else {
                val net = when (transport) { Transport.HOTSPOT -> networkFor(this, host); Transport.DIRECT -> networkFor(this, host, false); else -> null }
                if (transport == Transport.HOTSPOT && net == null)
                    throw IOException("this phone isn't connected to the DAP's hotspot Wi-Fi (no route to $host)")
                val s = if (net != null) net.socketFactory.createSocket(host ?: throw IOException("no host"), PORT) else Socket(host, PORT)
                s.tcpNoDelay = true
                socket = s; cmdSocket = s
                outStream = s.getOutputStream()
                inp = s.getInputStream()
            }

            (outStream as? UsbOut)?.let { inp = it.input() }
            val o: OutputStream = outStream ?: throw IOException("no output stream")
            commandOut = o
            o.write(ByteBuffer.allocate(12).putInt(MAGIC).putInt(rate).putInt(2).array())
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
                        while (running) {
                            try {
                                val n = input.read(cmdBuf)
                                if (n < 0) break
                                if (n == 1) handleCommand(cmdBuf[0].toInt() and 0xFF)
                            } catch (_: IOException) { break }
                        }
                    }
                }
            }

            rec.startRecording()
            val buf = ByteArray(chunk)
            var lastData = System.nanoTime()
            var lastSilence = 0L
            while (running) {
                val n = rec.read(buf, 0, chunk, AudioRecord.READ_NON_BLOCKING)
                val now = System.nanoTime()
                if (n > 0) { o.write(buf, 0, n); lastData = now }
                else if (now - lastData > 250_000_000L && now - lastSilence >= 10_000_000L) {
                    java.util.Arrays.fill(buf, 0); o.write(buf, 0, chunk); lastSilence = now
                } else Thread.sleep(1)
            }
        } finally {
            try { outStream?.close() } catch (_: Exception) {}
            rec.release()
            commandOut = null
            cmdReader?.interrupt(); cmdReader = null; cmdSocket = null
        }
    }

    private fun handleCommand(cmd: Int) {
        when (cmd) {
            CMD_PLAY -> Bus.txStatus = "Remote: play → ${MediaControlListener.play()}"
            CMD_PAUSE -> Bus.txStatus = "Remote: pause → ${MediaControlListener.pause()}"
            CMD_NEXT -> Bus.txStatus = "Remote: next → ${MediaControlListener.next()}"
            CMD_PREV -> Bus.txStatus = "Remote: prev → ${MediaControlListener.prev()}"
            CMD_VOL_UP, CMD_VOL_DOWN -> {
                val am = getSystemService(AudioManager::class.java)
                val dir = if (cmd == CMD_VOL_UP) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0)
                // If mute is on, don't let the DAP raise the phone volume: clamp immediately.
                if (Bus.mute) applyVolumeMute()
                Bus.txStatus = "Remote: source volume ${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}"
            }
            else -> Bus.txStatus = "Remote: unknown($cmd)"
        }
    }

    override fun onDestroy() {
        running = false; Bus.txOn = false
        Bus.senderCommandSink = null
        mutePoller?.interrupt(); mutePoller = null
        try { unregisterReceiver(sessionReceiver) } catch (_: Exception) {}
        try { muteEffect?.release() } catch (_: Throwable) {}
        muteEffect = null
        try { cmdSocket?.close() } catch (_: Exception) {}
        cmdSocket = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        cmdReader?.interrupt(); cmdReader = null
        restoreVolume()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Bus.senderCommandSink = null
        restoreVolume()
        super.onTaskRemoved(rootIntent)
    }

    private fun restoreVolume() {
        if (mutedByUs && prevVol >= 0) {
            try { getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_MUSIC, prevVol, 0) } catch (_: Throwable) {}
        }
        mutedByUs = false
    }
}
