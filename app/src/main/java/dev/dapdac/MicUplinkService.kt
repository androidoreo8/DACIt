package dev.dapdac

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import kotlin.concurrent.thread

/**
 * Dedicated microphone uplink foreground service enabling simultaneous
 * full-duplex PC-Speaker (ReceiverService :7345) + Android-Mic (MicUplinkService :7348).
 */
class MicUplinkService : Service() {
    companion object {
        const val ACTION_START = "dev.dapdac.MIC_START"
        const val ACTION_STOP = "dev.dapdac.MIC_STOP"
        const val ACTION_TOGGLE_MUTE = "dev.dapdac.MIC_TOGGLE_MUTE"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"

        @Volatile var activeInstance: MicUplinkService? = null

        fun start(ctx: Context, host: String, port: Int = if (Bus.micUsePort7348) MIC_PORT else PORT) {
            val intent = Intent(ctx, MicUplinkService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_HOST, host.trim())
                .putExtra(EXTRA_PORT, port)
            ctx.startForegroundService(intent)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, MicUplinkService::class.java))
        }
    }

    @Volatile private var running = false
    @Volatile private var destroying = false
    private val powerLocks = PowerLocks("MicUplink")
    private var worker: Thread? = null
    private var lastNotifKey = ""

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_MUTE -> {
                Bus.micMuted = !Bus.micMuted
                Prefs.scheduleSave(this)
                updateNotification(force = true)
                return START_STICKY
            }
        }

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Bus.micStatus = "Microphone permission required"
            Bus.micUplinkOn = false
            Bus.duplexActive = false
            stopSelf()
            return START_NOT_STICKY
        }

        val host = intent?.getStringExtra(EXTRA_HOST)?.takeIf { it.isNotBlank() }
            ?: if (Bus.adbTunnelEnabled) "127.0.0.1" else Bus.micTargetHost.ifBlank { Bus.target }
        if (host.isBlank()) {
            Bus.micStatus = "Enter PC target IP or enable ADB Tunnel"
            Bus.micUplinkOn = false
            Bus.duplexActive = false
            stopSelf()
            return START_NOT_STICKY
        }
        val port = intent?.getIntExtra(EXTRA_PORT, if (Bus.micUsePort7348) MIC_PORT else PORT)
            ?: if (Bus.micUsePort7348) MIC_PORT else PORT

        try {
            startForeground(
                2,
                buildNotification(host, port),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
            powerLocks.acquire(this)
        } catch (t: Throwable) {
            logCrash(this, t)
            Bus.micStatus = "Mic start failed: ${t.javaClass.simpleName}"
            stopSelf()
            return START_NOT_STICKY
        }

        activeInstance = this
        Bus.micTargetHost = host
        Bus.micUplinkOn = true
        Bus.duplexActive = Bus.rxOn
        Bus.micStatus = "Connecting mic to $host:$port…"
        running = true
        updateNotification(force = true)

        worker?.interrupt()
        worker = thread(name = "mic-uplink-$host", isDaemon = true) {
            runLoop(host, port)
        }
        return START_NOT_STICKY
    }

    private fun runLoop(host: String, port: Int) {
        val engine = MicCaptureEngine(this)
        var attempt = 0
        while (running && !destroying) {
            attempt++
            var tcpSock: Socket? = null
            var udpOut: UdpAudioOutputStream? = null
            var opened: MicCaptureEngine.OpenedMic? = null
            try {
                val wantUdp = Bus.micUseUdp && !Bus.adbTunnelEnabled && host != "127.0.0.1"
                val cfg = MicCaptureEngine.MicSessionConfig(
                    requestedCodec = Bus.micCodec,
                    sampleRate = if (Bus.micCodec == CodecMode.OPUS) 48000 else 48000,
                    channels = if (Bus.micMono) 1 else 2,
                    bitrate = Bus.micBitrate,
                    useVoiceSource = Bus.micUseVoiceSource || Bus.rxOn,
                    echoCancel = Bus.micEchoCancel || Bus.rxOn,
                    noiseSuppress = Bus.micNoiseSuppress,
                    agc = Bus.micAgc
                )
                opened = engine.open(cfg)
                val hdr = engine.buildStreamHeader(opened.sampleRate, opened.channels, opened.wireEncoding)
                val codecLabel = when (opened.wireEncoding) {
                    ENC_OPUS -> "Opus ${Bus.micBitrate / 1000}k"
                    ENC_AAC -> "AAC ${Bus.micBitrate / 1000}k"
                    else -> "PCM 16-bit"
                }
                val protoLabel = if (wantUdp) "UDP" else "TCP"

                if (wantUdp) {
                    val out = UdpAudioOutputStream(
                        host = InetAddress.getByName(host),
                        port = port,
                        onCodecConfig = { csdCfg ->
                            // Best-effort reliable mirror on active ReceiverService control socket if present
                            ReceiverService.sendExtStatic(ControlEnvelope.encodeCodecConfig(csdCfg))
                        }
                    )
                    udpOut = out
                    out.write(hdr)
                    out.flush()
                } else {
                    val sock = Socket(host, port)
                    sock.tcpNoDelay = true
                    tcpSock = sock
                    val out = sock.getOutputStream()
                    out.write(hdr)
                    out.flush()
                }

                attempt = 0
                Bus.micStatus = "Mic live → $host:$port ($codecLabel · $protoLabel)"
                updateNotification(force = true)

                val outStream = if (wantUdp) udpOut!! else tcpSock!!.getOutputStream()
                engine.pump(
                    mic = opened,
                    codecLabel = codecLabel,
                    protoLabel = protoLabel,
                    isAlive = { running && !destroying },
                    isMuted = { Bus.micMuted },
                    gainPct = { Bus.micGainPct },
                    emitBytes = { bytes, len ->
                        outStream.write(bytes, 0, len)
                    }
                )
                if (!running || destroying) break
            } catch (_: SocketException) {
                if (!running || destroying) break
                Bus.micStatus = "Mic link lost — retrying ($attempt)…"
                updateNotification()
            } catch (t: Throwable) {
                if (!running || destroying) break
                if (t is SecurityException) {
                    Bus.micStatus = "Microphone permission required"
                    break
                }
                Bus.micStatus = "Mic retry ($attempt): ${t.message ?: t.javaClass.simpleName}"
                updateNotification()
            } finally {
                try { opened?.close() } catch (_: Throwable) {}
                try { udpOut?.close() } catch (_: Throwable) {}
                try { tcpSock?.close() } catch (_: Throwable) {}
            }
            if (attempt >= 25) {
                Bus.micStatus = "Mic gave up connecting to $host:$port"
                break
            }
            try { Thread.sleep(1200L) } catch (_: InterruptedException) { break }
        }
        stopSelf()
    }

    private fun pi(action: String, code: Int): PendingIntent = PendingIntent.getService(
        this, code, Intent(this, MicUplinkService::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun buildNotification(host: String = Bus.micTargetHost, port: Int = if (Bus.micUsePort7348) MIC_PORT else PORT): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("dac_mic", "DACIt Mic Uplink", NotificationManager.IMPORTANCE_LOW))
        val openAppIntent = PendingIntent.getActivity(
            this, 102, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val muteText = if (Bus.micMuted) "Unmute" else "Mute"
        return Notification.Builder(this, "dac_mic")
            .setContentTitle(if (Bus.rxOn) "DACIt Two-Way Relay" else "DACIt Mic Uplink")
            .setContentText(Bus.micStatus.ifBlank { "Streaming mic → $host:$port" })
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openAppIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_lock_silent_mode), muteText, pi(ACTION_TOGGLE_MUTE, 31)).build())
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), "Stop", pi(ACTION_STOP, 32)).build())
            .build()
    }

    private fun updateNotification(force: Boolean = false) {
        val key = "${Bus.micMuted}|${Bus.rxOn}|${Bus.micStatus}"
        if (!force && key == lastNotifKey) return
        lastNotifKey = key
        try { getSystemService(NotificationManager::class.java).notify(2, buildNotification()) } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        if (destroying) { try { super.onDestroy() } catch (_: Throwable) {}; return }
        destroying = true
        running = false
        activeInstance = null
        worker?.interrupt()
        worker = null
        Bus.micUplinkOn = false
        Bus.duplexActive = false
        if (!Bus.micStatus.startsWith("Mic gave up") && !Bus.micStatus.startsWith("Microphone permission")) {
            Bus.micStatus = "Mic stopped"
        }
        TelemetryStore.resetMic()
        powerLocks.release()
        try { super.onDestroy() } catch (_: Throwable) {}
    }
}
