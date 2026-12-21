package dev.dapdac

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.audiofx.AudioEffect
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.content.ContextCompat
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import kotlin.concurrent.thread

class SenderService : Service() {
    companion object {
        @Volatile private var activeInstance: SenderService? = null

        const val ACTION_TOGGLE_PAUSE = "dev.dapdac.TX_TOGGLE_PAUSE"
        const val ACTION_TOGGLE_MUTE = "dev.dapdac.TX_TOGGLE_MUTE"
        const val ACTION_STOP = "dev.dapdac.TX_STOP"

        fun requestCleanStop(ctx: Context) {
            activeInstance?.cleanStopRequested = true
            ctx.stopService(Intent(ctx, SenderService::class.java))
        }

        fun onSourcePlaybackChanged(playing: Boolean, pkg: String) {
            val svc = activeInstance ?: return
            if (!svc.running || svc.destroying || svc.activeSourceMode != StreamSourceMode.SystemAudio) return
            val label = if (playing) "Source playing ($pkg)" else "Source paused ($pkg)"
            svc.updateTxStatus(label)
            val byte = if (playing) CMD_STATE_PLAYING else CMD_STATE_PAUSED
            thread(name = "state-send") { svc.fanout?.broadcastStateByte(byte) }
        }

        fun onSourceMetaChanged(snap: NowPlayingSnapshot, artBytes: ByteArray?) {
            val svc = activeInstance ?: return
            if (!svc.running || svc.destroying) return
            thread(name = "meta-send") { svc.fanout?.broadcastNowPlaying(snap, artBytes) }
        }

        fun runLatencyCalibration() {
            val svc = activeInstance ?: return
            if (!svc.running || svc.destroying) return
            svc.fanout?.runLatencyCalibration()
        }
    }

    @Volatile private var running = false
    @Volatile private var destroying = false
    @Volatile private var cleanStopRequested = false
    @Volatile private var activeSourceMode: StreamSourceMode = StreamSourceMode.SystemAudio
    private lateinit var muteController: SenderMuteController
    private var fanout: SenderFanout? = null
    private var projection: MediaProjection? = null
    @Volatile private var usbBridgeOut: OutputStream? = null
    private val powerLocks = PowerLocks("Sender")
    @Volatile private var activeTransport: Transport = Transport.USB
    @Volatile private var attempts = 0
    @Volatile private var baseTxStatus: String = "Connecting…"
    @Volatile private var lastTxDetail: String = ""
    @Volatile private var lastNotifKey: String = ""

    private val sessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION) return
            val sessionId = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0)
            val pkg = intent.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME) ?: return
            if (sessionId != 0) muteController.attachSessionEffect(sessionId, pkg)
        }
    }

    override fun onBind(i: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        muteController = SenderMuteController(this)
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (i.action) {
            ACTION_TOGGLE_PAUSE -> {
                Bus.txPaused = !Bus.txPaused
                writeCommand(if (Bus.txPaused) CMD_PAUSE_STREAM else CMD_RESUME_STREAM)
                updateNotification(force = true)
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_MUTE -> {
                Bus.mute = !Bus.mute
                Prefs.scheduleSave(this)
                updateNotification(force = true)
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                cleanStopRequested = true
                stopSelf()
                return START_NOT_STICKY
            }
        }

        try {
            cleanStopRequested = false
            val srcModeStr = i.getStringExtra("source_mode")
            val hasExternalSource = DacItEngine.externalPcmSource != null
            val sourceMode = when {
                srcModeStr == StreamSourceMode.UsbPcBridge.name -> StreamSourceMode.UsbPcBridge
                srcModeStr == StreamSourceMode.LocalPlayer.name -> StreamSourceMode.LocalPlayer
                srcModeStr == StreamSourceMode.Microphone.name -> StreamSourceMode.Microphone
                srcModeStr == StreamSourceMode.SystemAudio.name -> StreamSourceMode.SystemAudio
                Bus.streamSourceMode == StreamSourceMode.UsbPcBridge -> StreamSourceMode.UsbPcBridge
                Bus.streamSourceMode == StreamSourceMode.Microphone -> StreamSourceMode.Microphone
                hasExternalSource || Bus.streamSourceMode == StreamSourceMode.LocalPlayer -> StreamSourceMode.LocalPlayer
                else -> StreamSourceMode.SystemAudio
            }
            activeSourceMode = sourceMode

            val fgsType = when (sourceMode) {
                StreamSourceMode.SystemAudio -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                StreamSourceMode.Microphone -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                else -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            }
            startForeground(1, buildNotification(sourceMode), fgsType)

            if ((sourceMode == StreamSourceMode.SystemAudio || sourceMode == StreamSourceMode.Microphone) &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            ) {
                refreshPermissionState(this)
                Bus.txStatus = if (sourceMode == StreamSourceMode.Microphone) {
                    "Microphone permission required"
                } else {
                    "Audio capture permission required"
                }
                Bus.txOn = false
                stopSelf()
                return START_NOT_STICKY
            }

            powerLocks.acquire(this)
            val transport = runCatching { Transport.valueOf(i.getStringExtra("transport") ?: "USB") }.getOrDefault(Transport.USB)
            activeTransport = transport
            val hosts = i.getStringArrayListExtra("hosts")?.filter { it.isNotBlank() }.orEmpty()
                .ifEmpty { listOfNotNull(i.getStringExtra("host")?.takeIf { it.isNotBlank() }) }
            val usb = i.getStringExtra("usb")
            val btAddress = i.getStringExtra("bt_addr")
            val bridgeAcc: UsbAccessory? = if (sourceMode == StreamSourceMode.UsbPcBridge) {
                i.parcelableExtra<UsbAccessory>("usb_acc")
                    ?: getSystemService(UsbManager::class.java).accessoryList?.firstOrNull()
            } else null

            val rate = if (Bus.sampleRate in AudioHalHelper.ALL_PCM_RATES ||
                Bus.sampleRate in listOf(16000, 24000, 32000)
            ) {
                Bus.sampleRate
            } else 48000

            var mp: MediaProjection? = null
            if (sourceMode == StreamSourceMode.SystemAudio) {
                mp = try {
                    getSystemService(MediaProjectionManager::class.java)
                        .getMediaProjection(i.getIntExtra("code", 0), i.parcelableExtra<Intent>("data")!!)
                } catch (t: Throwable) {
                    logCrash(this, t)
                    Bus.txStatus = "Screen capture failed: ${t.message ?: t.javaClass.simpleName}"
                    Bus.txOn = false
                    stopSelf()
                    return START_NOT_STICKY
                }
                try {
                    projection = mp
                    ContextCompat.registerReceiver(
                        this, sessionReceiver,
                        IntentFilter(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION),
                        ContextCompat.RECEIVER_EXPORTED
                    )
                } catch (t: Throwable) { logCrash(this, t) }
            }

            running = true
            if (sourceMode == StreamSourceMode.SystemAudio) {
                muteController.start { running && !destroying }
            }
            Bus.senderCommandSink = { cmd -> thread(name = "cmd-send") { writeCommand(cmd) } }
            Bus.senderExtSink = { bytes -> thread(name = "ext-send") { fanout?.broadcastExtFrame(bytes) } }
            LocalPlayerEngine.onMetadataBroadcast = { snap, artBytes ->
                if (activeSourceMode == StreamSourceMode.LocalPlayer && running && !destroying) {
                    fanout?.broadcastNowPlaying(snap, artBytes)
                }
            }

            Bus.txOn = true
            Bus.txPaused = false
            TelemetryStore.resetTx()
            baseTxStatus = "Connecting…"
            lastTxDetail = ""
            Bus.txStatus = baseTxStatus
            attempts = 0
            Bus.senderInfo = "${formatRateKHz(rate)} · ${transport.name} · starting"
            updateNotification(force = true)

            thread(name = "tx-reconnect") {
                try {
                    reconnectLoop(mp, sourceMode, transport, hosts, usb, btAddress, bridgeAcc, rate)
                } catch (t: Throwable) {
                    logCrash(this, t)
                } finally {
                    stopSelf()
                }
            }
        } catch (t: Throwable) {
            logCrash(this, t)
            Bus.txStatus = "Start failed: ${t.javaClass.simpleName}: ${t.message}"
            Bus.txOn = false
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun pi(action: String, code: Int): PendingIntent = PendingIntent.getService(
        this, code, Intent(this, SenderService::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun buildNotification(sourceMode: StreamSourceMode = activeSourceMode): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("dac", "DACIt", NotificationManager.IMPORTANCE_LOW))
        val openAppIntent = PendingIntent.getActivity(
            this, 101, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pauseLabel = if (Bus.txPaused) "Resume" else "Pause"
        val pauseIcon = if (Bus.txPaused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause
        val srcTag = when (sourceMode) {
            StreamSourceMode.LocalPlayer -> "Bit-Perfect Player"
            StreamSourceMode.UsbPcBridge -> "PC USB Bridge"
            StreamSourceMode.Microphone -> "Microphone"
            StreamSourceMode.SystemAudio -> "System Audio"
        }
        val sub = Bus.txStatus.ifBlank { "Streaming $srcTag" }
        val builder = Notification.Builder(this, "dac")
            .setContentTitle("DACIt Sender · $srcTag")
            .setContentText(sub)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openAppIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, pauseIcon), pauseLabel, pi(ACTION_TOGGLE_PAUSE, 21)).build())
        if (sourceMode == StreamSourceMode.SystemAudio) {
            val muteLabel = if (Bus.mute) "Unmute" else "Mute"
            builder.addAction(Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_lock_silent_mode), muteLabel, pi(ACTION_TOGGLE_MUTE, 22)).build())
        }
        builder.addAction(Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), "Stop", pi(ACTION_STOP, 23)).build())
        return builder.build()
    }

    private fun updateNotification(force: Boolean = false) {
        val key = "${Bus.txPaused}|${Bus.mute}|${Bus.txStatus}|$activeSourceMode"
        if (!force && key == lastNotifKey) return
        lastNotifKey = key
        try { getSystemService(NotificationManager::class.java).notify(1, buildNotification()) } catch (_: Throwable) {}
    }

    internal fun attachMuteEffect(sessionId: Int, pkg: String) =
        muteController.attachSessionEffect(sessionId, pkg)

    private fun updateTxStatus(detail: String) {
        lastTxDetail = detail
        Bus.txStatus = "$baseTxStatus · $detail"
        updateNotification()
    }

    private fun commandLabel(cmd: Int): String {
        val step = decodeSeekStepCmd(cmd)
        if (step != null) return "Sent to Receiver: Seek ${if (step.first) "+" else "−"}${step.second}s"
        return when (cmd) {
            CMD_PLAY -> "Sent to Receiver: Play"
            CMD_PAUSE -> "Sent to Receiver: Pause"
            CMD_NEXT -> "Sent to Receiver: Next"
            CMD_PREV -> "Sent to Receiver: Previous"
            CMD_VOL_UP -> "Sent to Receiver: Volume +"
            CMD_VOL_DOWN -> "Sent to Receiver: Volume −"
            CMD_SEEK_FWD -> "Sent to Receiver: Seek +"
            CMD_SEEK_BACK -> "Sent to Receiver: Seek −"
            CMD_SEEK_END -> "Seek finished"
            CMD_PAUSE_STREAM -> "Stream paused"
            CMD_RESUME_STREAM -> baseTxStatus
            else -> "Sent command to Receiver"
        }
    }

    private fun writeCommand(cmd: Int) {
        try {
            if (cmd == CMD_PAUSE_STREAM) {
                updateTxStatus("Stream paused")
            } else if (cmd == CMD_RESUME_STREAM) {
                lastTxDetail = ""
                Bus.txStatus = baseTxStatus
                updateNotification()
            }
            val fo = fanout
            if (fo == null || !fo.broadcastCommand(cmd)) {
                Bus.txStatus = "Command channel not connected yet"
                updateNotification()
                return
            }
            if (cmd == CMD_RESUME_STREAM) {
                lastTxDetail = ""
                Bus.txStatus = baseTxStatus
                updateNotification()
            } else {
                updateTxStatus(commandLabel(cmd))
            }
        } catch (t: Throwable) {
            logCrash(this, t)
            Bus.txStatus = "Command failed: ${t.message ?: t.javaClass.simpleName}"
            updateNotification()
        }
    }

    private fun reconnectLoop(
        mp: MediaProjection?,
        sourceMode: StreamSourceMode,
        transport: Transport,
        hosts: List<String>,
        usb: String?,
        btAddress: String?,
        bridgeAcc: UsbAccessory?,
        rate: Int
    ) {
        var attempt = 0
        val maxAttempts = 30
        var wasRateSwitch = false
        LocalPlayerEngine.fixedFallbackActive = false
        while (running && !destroying) {
            try {
                attempt++
                attempts = attempt
                if (sourceMode == StreamSourceMode.SystemAudio) {
                    muteController.applyCurrentMuteMode()
                }
                Bus.senderInfo = "${formatRateKHz(rate)} · ${transport.name} · attempt $attempt"
                if (attempt > 1 && !wasRateSwitch) {
                    baseTxStatus = if (transport == Transport.HOTSPOT) {
                        "Waiting for the Receiver's listener… (attempt $attempt/$maxAttempts)"
                    } else {
                        "Reconnecting… (attempt $attempt/$maxAttempts)"
                    }
                    lastTxDetail = ""
                    Bus.txStatus = baseTxStatus
                    updateNotification(force = true)
                }
                wasRateSwitch = false
                streamOnce(mp, sourceMode, transport, hosts, usb, btAddress, bridgeAcc, rate)
                break
            } catch (r: LocalPlayerEngine.RateSwitchRequiredException) {
                logEvent(this, "Per-track rate switch -> ${r.targetRate} Hz / ${r.targetDepth}-bit")
                wasRateSwitch = true
                attempt = maxOf(0, attempt - 1)
                baseTxStatus = "Switching format to ${formatRateKHz(r.targetRate)} / ${r.targetDepth}-bit…"
                Bus.txStatus = baseTxStatus
                updateNotification()
                try { Thread.sleep(80) } catch (_: InterruptedException) { break }
            } catch (e: SecurityException) {
                refreshPermissionState(this)
                Bus.txStatus = "Audio capture permission required"
                running = false
                break
            } catch (ce: ConnectException) {
                if (!running || destroying) break
                if (wasRateSwitch && Bus.localPlayerFixedFallback) {
                    LocalPlayerEngine.fixedFallbackActive = true
                    wasRateSwitch = false
                    attempt = maxOf(0, attempt - 1)
                    logEvent(this, "Rate switch failed; falling back to fixed ${Bus.sampleRate} Hz")
                    try { Thread.sleep(150) } catch (_: InterruptedException) { break }
                    continue
                }
                if (attempt >= maxAttempts) { Bus.txStatus = "Giving up after $maxAttempts attempts. Tap Start streaming again."; break }
                baseTxStatus = if (transport == Transport.HOTSPOT) {
                    "Waiting for the Receiver's listener… (attempt $attempt/$maxAttempts)"
                } else {
                    "Connection refused — is the Receiver running? (attempt $attempt/$maxAttempts)"
                }
                lastTxDetail = ""
                Bus.txStatus = baseTxStatus
                updateNotification()
                try { Thread.sleep(1500) } catch (_: InterruptedException) { break }
            } catch (t: Throwable) {
                if (!running || destroying) break
                if (wasRateSwitch && Bus.localPlayerFixedFallback) {
                    LocalPlayerEngine.fixedFallbackActive = true
                    wasRateSwitch = false
                    attempt = maxOf(0, attempt - 1)
                    logEvent(this, "Rate switch transport error (${t.javaClass.simpleName}); falling back to fixed ${Bus.sampleRate} Hz")
                    try { Thread.sleep(150) } catch (_: InterruptedException) { break }
                    continue
                }
                if (attempt >= maxAttempts) { Bus.txStatus = "Giving up after $maxAttempts attempts. Tap Start streaming again."; break }
                baseTxStatus = "Connection lost — retrying (attempt $attempt/$maxAttempts): ${t.javaClass.simpleName}"
                lastTxDetail = ""
                Bus.txStatus = baseTxStatus
                updateNotification()
                try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
            }
        }
        LocalPlayerEngine.fixedFallbackActive = false
        if (!Bus.txStatus.startsWith("Giving up") &&
            !Bus.txStatus.startsWith("Audio capture permission") &&
            !destroying) {
            Bus.txStatus = "Stopped"
        }
    }

    private fun createCaptureRecord(
        mp: MediaProjection,
        requestedRate: Int,
        wantFloat: Boolean,
        want24Bit: Boolean,
        use24BitFloatFallback: Boolean
    ): Triple<AudioRecord, Int, Int> {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("RECORD_AUDIO permission denied")
        }
        val cfgBuilder = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
        if (!Bus.captureMediaOnly) {
            cfgBuilder
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
        }
        val selectedPkgs = Bus.capturePackages.toList()
        if (selectedPkgs.isNotEmpty()) {
            val addedUids = HashSet<Int>()
            for (pkg in selectedPkgs) {
                val uid = try {
                    packageManager.getApplicationInfo(pkg, 0).uid
                } catch (_: Throwable) {
                    -1
                }
                if (uid > 0 && addedUids.add(uid)) {
                    cfgBuilder.addMatchingUid(uid)
                }
            }
        }
        val cfg = cfgBuilder.build()

        val encToTry = when {
            wantFloat -> AudioFormat.ENCODING_PCM_FLOAT
            want24Bit && !use24BitFloatFallback && Build.VERSION.SDK_INT >= 31 -> AudioFormat.ENCODING_PCM_24BIT_PACKED
            want24Bit -> AudioFormat.ENCODING_PCM_FLOAT
            else -> AudioFormat.ENCODING_PCM_16BIT
        }
        val bps = when (encToTry) {
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
            else -> 2
        }

        val ratesToTry = buildList {
            add(requestedRate)
            if (requestedRate > 192000) add(192000)
            if (requestedRate > 96000) add(96000)
            if (requestedRate != 48000) add(48000)
        }.distinct()
        var lastError: Throwable? = null
        for (r in ratesToTry) {
            val chunk = (r / 100) * 2 * bps
            try {
                val rec = AudioRecord.Builder()
                    .setAudioPlaybackCaptureConfig(cfg)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(encToTry)
                            .setSampleRate(r)
                            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                            .build()
                    )
                    .setBufferSizeInBytes(chunk * 16)
                    .build()
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    return Triple(rec, r, encToTry)
                }
                rec.release()
            } catch (t: Throwable) {
                lastError = t
            }
        }
        if (want24Bit && !wantFloat && !use24BitFloatFallback) {
            return createCaptureRecord(
                mp,
                requestedRate,
                wantFloat = false,
                want24Bit = true,
                use24BitFloatFallback = true
            )
        }
        throw IOException("Audio capture setup failed: ${lastError?.message ?: "unsupported format"}")
    }

    private fun streamOnce(
        mp: MediaProjection?,
        sourceMode: StreamSourceMode,
        transport: Transport,
        hosts: List<String>,
        usb: String?,
        btAddress: String?,
        bridgeAccArg: UsbAccessory?,
        requestedRate: Int
    ) {
        val extSource = DacItEngine.externalPcmSource
        val isUsbBridge = sourceMode == StreamSourceMode.UsbPcBridge && extSource == null
        val isLocalPlayer = sourceMode == StreamSourceMode.LocalPlayer && extSource == null
        val isMicrophone = sourceMode == StreamSourceMode.Microphone && extSource == null
        val targetAudioPort = if (isMicrophone && Bus.micUsePort7348) MIC_PORT else PORT

        var rate: Int
        var streamCh = 2
        var rec: AudioRecord? = null
        var recEncoding = AudioFormat.ENCODING_PCM_16BIT
        val requestedCodec: CodecMode
        val wireEncoding: Int
        var encoder: AudioStreamEncoder? = null
        var openedMic: MicCaptureEngine.OpenedMic? = null
        val micEngine = if (isMicrophone) MicCaptureEngine(this) else null

        var bridgePfd: ParcelFileDescriptor? = null
        var bridgeDemux: FramedDemuxResult? = null
        var bridgeInputDis: java.io.DataInputStream? = null
        var bridgeSrcRate = 48000
        var bridgeSrcCh = 2
        var bridgeSrcEnc = ENC_PCM_16

        when {
            isUsbBridge -> {
                val um = getSystemService(UsbManager::class.java)
                val acc = bridgeAccArg ?: um.accessoryList?.firstOrNull()
                    ?: throw IOException("No Windows PC USB accessory attached")
                val pfd = um.openAccessory(acc)
                    ?: throw IOException("Permission denied opening PC USB accessory")
                bridgePfd = pfd
                val rawUsbIn = FileInputStream(pfd.fileDescriptor)
                val rawUsbOut = FileOutputStream(pfd.fileDescriptor)
                usbBridgeOut = rawUsbOut
                Bus.usbPcBridgeConnected = true
                Bus.usbPcBridgeStatus = "Connected to ${acc.model ?: "Windows PC"}"

                val demux = openFramedOrLegacyStream(
                    rawIn = rawUsbIn,
                    onCommand = { /* PC->Sender command feedback */ },
                    onExtFrame = { extType, extPayload ->
                        when (extType) {
                            EXT_META -> {
                                ControlEnvelope.decodeMeta(extPayload)?.let { m ->
                                    val snap = NowPlayingSnapshot(
                                        title = m.title,
                                        artist = m.artist,
                                        album = m.album,
                                        sourceLabel = m.sourceLabel.ifBlank { "Windows PC USB" },
                                        durationMs = m.durationMs,
                                        positionMs = m.positionMs,
                                        isPlaying = m.isPlaying,
                                        artHash = m.artHash
                                    )
                                    TelemetryStore.publishTxNowPlaying(snap)
                                }
                            }
                        }
                        fanout?.broadcastExtFrame(ControlEnvelope.buildFrame(extType, extPayload))
                    }
                )
                bridgeDemux = demux
                val dis = demux.audioStream
                bridgeInputDis = dis
                val pcMagic = dis.readInt()
                if (pcMagic != MAGIC) throw IOException("Invalid PC USB stream header")
                bridgeSrcRate = dis.readInt().coerceIn(8000, 768000)
                bridgeSrcCh = dis.readInt().coerceIn(1, 2)
                bridgeSrcEnc = dis.readInt()

                requestedCodec = if (transport == Transport.BLUETOOTH) CodecMode.OPUS else CodecMode.PCM
                rate = if (requestedCodec == CodecMode.OPUS && bridgeSrcRate !in listOf(16000, 24000, 48000)) 48000
                else bridgeSrcRate
                wireEncoding = if (requestedCodec == CodecMode.OPUS) {
                    encoder = AudioStreamEncoder(CodecMode.OPUS, rate, 2, Bus.codecBitrate)
                    encoder.encodingCode
                } else {
                    bridgeSrcEnc
                }
            }
            extSource != null -> {
                requestedCodec = if (transport == Transport.BLUETOOTH) CodecMode.OPUS else CodecMode.PCM
                rate = if (requestedCodec == CodecMode.OPUS && extSource.sampleRateHz !in listOf(16000, 24000, 48000)) 48000
                else extSource.sampleRateHz.coerceIn(16000, 768000)
                wireEncoding = when {
                    requestedCodec == CodecMode.OPUS -> {
                        encoder = AudioStreamEncoder(CodecMode.OPUS, rate, 2, Bus.codecBitrate)
                        encoder.encodingCode
                    }
                    extSource.bitDepth == 32 -> ENC_PCM_FLOAT
                    extSource.bitDepth == 24 -> ENC_PCM_24
                    else -> ENC_PCM_16
                }
            }
            isMicrophone -> {
                val micCfg = MicCaptureEngine.MicSessionConfig(
                    requestedCodec = Bus.micCodec,
                    sampleRate = if (Bus.micCodec == CodecMode.OPUS) 48000 else requestedRate.coerceAtMost(48000),
                    channels = if (Bus.micMono) 1 else 2,
                    bitrate = Bus.micBitrate,
                    useVoiceSource = Bus.micUseVoiceSource || Bus.rxOn,
                    echoCancel = Bus.micEchoCancel || Bus.rxOn,
                    noiseSuppress = Bus.micNoiseSuppress,
                    agc = Bus.micAgc
                )
                val opened = micEngine!!.open(micCfg)
                openedMic = opened
                rate = opened.sampleRate
                streamCh = opened.channels
                requestedCodec = when (opened.wireEncoding) {
                    ENC_OPUS -> CodecMode.OPUS
                    ENC_AAC -> CodecMode.AAC
                    else -> CodecMode.PCM
                }
                wireEncoding = opened.wireEncoding
            }
            isLocalPlayer -> {
                val (localRate, localWireEnc, localCodec) = LocalPlayerEngine.desiredWireFormat()
                requestedCodec = localCodec
                rate = if (requestedCodec == CodecMode.OPUS && localRate !in listOf(16000, 24000, 48000)) 48000 else localRate
                wireEncoding = when (requestedCodec) {
                    CodecMode.PCM -> localWireEnc
                    else -> {
                        encoder = AudioStreamEncoder(requestedCodec, rate, 2, Bus.codecBitrate)
                        encoder.encodingCode
                    }
                }
            }
            else -> {
                requestedCodec = if (transport == Transport.BLUETOOTH &&
                    (Bus.codec == CodecMode.PCM || Bus.codec == CodecMode.FLAC)
                ) {
                    CodecMode.OPUS
                } else {
                    Bus.codec
                }
                val wantFloat = requestedCodec == CodecMode.PCM && Bus.bitDepth == 32
                val want24Bit = requestedCodec == CodecMode.PCM && Bus.bitDepth == 24
                val matchedReqRate = if (Bus.senderAutoMatchRate && requestedCodec == CodecMode.PCM &&
                    Bus.receiverSupportedRates.isNotEmpty()
                ) {
                    val maxRx = Bus.receiverMaxSampleRateHz.coerceIn(44100, 768000)
                    val target = minOf(requestedRate, maxRx)
                    Bus.receiverSupportedRates.firstOrNull { it >= target } ?: Bus.receiverSupportedRates.last()
                } else requestedRate
                val effectiveReqRate = when {
                    requestedCodec == CodecMode.OPUS && matchedReqRate !in listOf(16000, 24000, 48000) -> 48000
                    requestedCodec == CodecMode.AAC && matchedReqRate > 48000 -> 48000
                    else -> matchedReqRate
                }
                val triple = createCaptureRecord(
                    mp ?: throw IOException("Missing capture projection"),
                    effectiveReqRate,
                    wantFloat = wantFloat,
                    want24Bit = want24Bit,
                    use24BitFloatFallback = false
                )
                rec = triple.first
                rate = triple.second
                recEncoding = triple.third
                wireEncoding = when (requestedCodec) {
                    CodecMode.PCM -> when {
                        wantFloat -> ENC_PCM_FLOAT
                        want24Bit -> ENC_PCM_24
                        else -> ENC_PCM_16
                    }
                    else -> {
                        encoder = AudioStreamEncoder(requestedCodec, rate, 2, Bus.codecBitrate)
                        encoder.encodingCode
                    }
                }
            }
        }

        val useFramedMux = transport == Transport.USB || transport == Transport.BLUETOOTH
        val headerBytes = ByteBuffer.allocate(16)
            .putInt(if (useFramedMux) MAGIC_FRAMED else MAGIC)
            .putInt(rate)
            .putInt(streamCh)
            .putInt(wireEncoding)
            .array()

        val fo = SenderFanout(
            ctx = this,
            onRemoteCommand = { cmd -> handleCommand(cmd) },
            onRemoteShutdown = { _ ->
                if ((fanout?.sinkCount() ?: 0) <= 1) {
                    Bus.txStatus = "Receiver stopped. Stopping."
                    running = false
                    stopSelf()
                }
            },
            onExtFrame = { _, type, payload -> handleExtFrame(type, payload) }
        )
        fanout = fo

        try {
            val useUdp = (transport == Transport.NETWORK || transport == Transport.HOTSPOT || transport == Transport.DIRECT) &&
                Bus.useUdpWireless && wireEncoding != ENC_DOP_64
            when (transport) {
                Transport.USB -> {
                    val rawOut = UsbLink.open(this, usb ?: throw IOException("no USB device name"))
                        ?: throw IOException("could not open the USB accessory")
                    val usbIn = (rawOut as? UsbOut)?.input()
                    val mux = FramedTransportMux(rawOut)
                    fo.addSink("USB", headerBytes, mux.audioOut, mux.cmdOut, rawOut, null, usbIn, null)
                }
                Transport.BLUETOOTH -> {
                    val addr = btAddress?.takeIf { it.isNotBlank() } ?: throw IOException("No Bluetooth Receiver selected")
                    val sock: BluetoothSocket = BluetoothSppHelper.connectClient(this, addr)
                    val rawOut = sock.outputStream
                    val btIn = sock.inputStream
                    val mux = FramedTransportMux(rawOut)
                    fo.addSink(Bus.btTargetName.ifBlank { addr }, headerBytes, mux.audioOut, mux.cmdOut, sock, null, btIn, null)
                }
                Transport.NETWORK, Transport.HOTSPOT, Transport.DIRECT -> {
                    if (hosts.isEmpty()) throw IOException("No target receiver selected")
                    var anyConnected = false
                    var lastErr: Throwable? = null
                    for (host in hosts) {
                        try {
                            val net = if (transport == Transport.HOTSPOT || transport == Transport.DIRECT) networkFor(this, host) else null
                            if (transport == Transport.HOTSPOT && net == null) {
                                throw IOException("Not connected to hotspot Wi-Fi (no route to $host)")
                            }
                            var cs: Socket? = null
                            var cmdOut: OutputStream? = null
                            var cmdIn: InputStream? = null
                            try {
                                val cmdSock = if (net != null) net.socketFactory.createSocket(host, CMD_PORT) else Socket(host, CMD_PORT)
                                cmdSock.tcpNoDelay = true
                                cs = cmdSock
                                cmdOut = cmdSock.getOutputStream()
                                cmdIn = cmdSock.getInputStream()
                            } catch (_: Throwable) {}

                            if (useUdp) {
                                val udpOut = UdpAudioOutputStream(
                                    host = InetAddress.getByName(host),
                                    port = targetAudioPort,
                                    network = net,
                                    onCodecConfig = { csdCfg ->
                                        fo.broadcastExtFrame(ControlEnvelope.encodeCodecConfig(csdCfg))
                                    }
                                )
                                fo.addSink(host, headerBytes, udpOut, cmdOut, udpOut, cs, null, cmdIn)
                            } else {
                                val s = if (net != null) net.socketFactory.createSocket(host, targetAudioPort) else Socket(host, targetAudioPort)
                                s.tcpNoDelay = true
                                fo.addSink(host, headerBytes, s.getOutputStream(), cmdOut, s, cs, s.getInputStream(), cmdIn)
                            }
                            anyConnected = true
                            runCatching { Prefs.saveReceiver(this, host, host) }
                        } catch (t: Throwable) {
                            lastErr = t
                            Bus.targetStatuses[host] = "Failed: ${t.javaClass.simpleName}"
                        }
                    }
                    if (!anyConnected) {
                        throw (lastErr ?: ConnectException("Could not reach any selected receiver"))
                    }
                }
            }

            if (Bus.senderAutoMatchRate || Bus.localPlayerAutoRate || isUsbBridge) {
                val negBitDepth = when (wireEncoding) {
                    ENC_PCM_FLOAT -> 32
                    ENC_PCM_24, ENC_DOP_64 -> 24
                    else -> 16
                }
                fo.broadcastExtFrame(
                    ControlEnvelope.encodeRateNegotiate(
                        RateNegotiatePayload(
                            requestedRateHz = rate,
                            requestedBitDepth = negBitDepth,
                            preferDoP = wireEncoding == ENC_DOP_64,
                            grantedRateHz = rate,
                            reason = if (wireEncoding == ENC_DOP_64) "DSD64 DoP" else "Sender match"
                        )
                    )
                )
            }

            val codecName = when (wireEncoding) {
                ENC_PCM_FLOAT -> "32-bit Float"
                ENC_PCM_24 -> "24-bit PCM"
                ENC_DOP_64 -> "DSD64 DoP"
                ENC_FLAC -> "FLAC"
                ENC_OPUS -> "Opus ${Bus.codecBitrate / 1000}k"
                ENC_AAC -> "AAC ${Bus.codecBitrate / 1000}k"
                else -> "16-bit PCM"
            }
            val protoTag = if (useUdp) "UDP" else transport.name
            val modeSuffix = when {
                isUsbBridge -> " · PC USB Bridge"
                isMicrophone -> " · Mic (:${targetAudioPort})"
                isLocalPlayer || extSource != null -> " · Bit-Perfect Player"
                else -> ""
            }
            baseTxStatus = when (transport) {
                Transport.USB -> "Streaming ($codecName$modeSuffix) over USB"
                Transport.BLUETOOTH -> "Streaming ($codecName$modeSuffix) over Bluetooth"
                Transport.HOTSPOT -> "Streaming ($codecName$modeSuffix) over hotspot (${if (useUdp) "UDP" else "TCP"})"
                Transport.DIRECT -> "Streaming ($codecName$modeSuffix) over Wi-Fi Direct (${if (useUdp) "UDP" else "TCP"})"
                else -> if (fo.sinkCount() > 1) "Streaming ($codecName · $protoTag$modeSuffix) to ${fo.sinkCount()} Receivers"
                else "Streaming ($codecName · $protoTag$modeSuffix) to ${hosts.firstOrNull().orEmpty()}"
            }
            Bus.txConnectedTransport = transport
            Bus.txConnectedDetail = when (transport) {
                Transport.USB -> "USB Cable"
                Transport.BLUETOOTH -> Bus.btTargetName.ifBlank { btAddress.orEmpty() }
                Transport.HOTSPOT -> Bus.hotspotHost
                Transport.DIRECT -> Bus.p2pGroupIp.ifBlank { hosts.firstOrNull().orEmpty() }
                else -> if (fo.sinkCount() > 1) "${fo.sinkCount()} Receivers" else hosts.firstOrNull().orEmpty()
            }

            if (isUsbBridge && bridgeInputDis != null) {
                Bus.txStatus = baseTxStatus
                updateNotification(force = true)
                pumpUsbPcBridge(
                    dis = bridgeInputDis,
                    srcRate = bridgeSrcRate,
                    srcCh = bridgeSrcCh,
                    srcEnc = bridgeSrcEnc,
                    outRate = rate,
                    outWireEnc = wireEncoding,
                    encoder = encoder,
                    fo = fo,
                    codecName = codecName,
                    protoTag = protoTag
                )
            } else if (isMicrophone && openedMic != null && micEngine != null) {
                Bus.txStatus = baseTxStatus
                updateNotification(force = true)
                TelemetryStore.updateTx(
                    bitPerfectTier = BitPerfectTier.NON_BIT_PERFECT,
                    bitPerfectReason = "Live Microphone (${formatRateKHz(rate)} · ${if (streamCh == 1) "Mono" else "Stereo"})"
                )
                micEngine.pump(
                    mic = openedMic,
                    codecLabel = codecName,
                    protoLabel = protoTag,
                    isAlive = { running && !destroying && fo.sinkCount() > 0 },
                    isMuted = { Bus.micMuted || Bus.mute },
                    gainPct = { Bus.micGainPct },
                    emitBytes = { bytes, len -> fo.broadcastAudio(bytes, len) },
                    onStatusLine = { line ->
                        Bus.senderInfo = line
                        TelemetryStore.updateTx(info = line)
                    }
                )
            } else if (isLocalPlayer) {
                Bus.txStatus = baseTxStatus
                updateNotification(force = true)
                LocalPlayerEngine.pumpQueueAudio(
                    ctx = this,
                    streamRate = rate,
                    wireEncoding = wireEncoding,
                    encoder = encoder,
                    fo = fo,
                    isAlive = { running && !destroying },
                    onStatusLine = { line ->
                        Bus.senderInfo = "${formatRateKHz(rate)} · $codecName · $line"
                        updateTxStatus(line)
                    }
                )
            } else if (extSource != null) {
                val bpExt = encoder == null
                val extReason = if (bpExt) {
                    "External PCM (${formatRateKHz(rate)} / ${extSource.bitDepth}-bit)"
                } else {
                    "Bluetooth Opus transcoding (${formatRateKHz(rate)})"
                }
                fo.broadcastSignalPath(
                    SignalPathPayload(
                        bitPerfectTx = bpExt,
                        sourceKind = "ExternalPlayer",
                        rateHz = rate,
                        bitDepth = extSource.bitDepth,
                        reason = extReason
                    )
                )
                TelemetryStore.updateTx(
                    bitPerfectTier = if (bpExt) BitPerfectTier.BIT_PERFECT_HAL else BitPerfectTier.NON_BIT_PERFECT,
                    bitPerfectReason = extReason
                )
                Bus.txStatus = baseTxStatus
                updateNotification(force = true)
                pumpExternalSource(extSource, rate, wireEncoding, encoder, fo, codecName, protoTag)
            } else {
                val capReason = "Android AudioPlaybackCapture (${formatRateKHz(rate)})"
                fo.broadcastSignalPath(
                    SignalPathPayload(
                        bitPerfectTx = false,
                        sourceKind = "SystemAudio",
                        rateHz = rate,
                        bitDepth = if (wireEncoding == ENC_PCM_24) 24 else if (wireEncoding == ENC_PCM_FLOAT) 32 else 16,
                        reason = capReason
                    )
                )
                TelemetryStore.updateTx(
                    bitPerfectTier = BitPerfectTier.NON_BIT_PERFECT,
                    bitPerfectReason = capReason
                )
                val snapPair = MediaControlListener.snapshotActiveMeta(this)
                if (snapPair != null) {
                    TelemetryStore.publishTxNowPlaying(snapPair.first)
                    fo.broadcastNowPlaying(snapPair.first, snapPair.second)
                }
                val playingNow = MediaControlListener.isCurrentlyPlaying(this)
                if (playingNow != null) {
                    lastTxDetail = if (playingNow) "Source playing" else "Source paused"
                    Bus.txStatus = "$baseTxStatus · $lastTxDetail"
                    fo.broadcastStateByte(if (playingNow) CMD_STATE_PLAYING else CMD_STATE_PAUSED)
                } else {
                    lastTxDetail = ""
                    Bus.txStatus = baseTxStatus
                }
                updateNotification(force = true)
                pumpCapturedAudio(rec!!, recEncoding, rate, wireEncoding, encoder, fo, codecName, protoTag)
            }
        } finally {
            Bus.txConnectedTransport = null
            Bus.txConnectedDetail = ""
            Bus.usbPcBridgeConnected = false
            usbBridgeOut = null
            try { bridgeDemux?.close() } catch (_: Throwable) {}
            try { bridgePfd?.close() } catch (_: Throwable) {}
            try { openedMic?.close() } catch (_: Throwable) {}
            encoder?.close()
            fo.closeAll(sendShutdown = false)
            fanout = null
            TelemetryStore.resetTx()
            try { rec?.stop() } catch (_: Exception) {}
            try { rec?.release() } catch (_: Exception) {}
        }
    }

    private fun pumpUsbPcBridge(
        dis: java.io.DataInputStream,
        srcRate: Int,
        srcCh: Int,
        srcEnc: Int,
        outRate: Int,
        outWireEnc: Int,
        encoder: AudioStreamEncoder?,
        fo: SenderFanout,
        codecName: String,
        protoTag: String
    ) {
        val bps = when (srcEnc) {
            ENC_PCM_FLOAT -> 4
            ENC_PCM_24, ENC_DOP_64 -> 3
            else -> 2
        }
        val frameBytes = bps * srcCh
        val chunkBytes = maxOf(64, (srcRate / 100) * frameBytes)
        val buf = ByteArray(chunkBytes)
        var lastKbpsMs = System.currentTimeMillis()
        var bytesSince = 0L
        var lastWaveNs = 0L
        var ptsUs = 0L

        val bridgeReason = if (encoder == null) {
            "Windows PC USB Bridge (${formatRateKHz(outRate)})"
        } else {
            "Windows PC USB -> ${codecName} (${formatRateKHz(outRate)})"
        }
        fo.broadcastSignalPath(
            SignalPathPayload(
                bitPerfectTx = encoder == null,
                sourceKind = "UsbPcBridge",
                rateHz = outRate,
                bitDepth = if (outWireEnc == ENC_PCM_FLOAT) 32 else if (outWireEnc == ENC_PCM_24 || outWireEnc == ENC_DOP_64) 24 else 16,
                reason = bridgeReason
            )
        )
        TelemetryStore.updateTx(
            bitPerfectTier = if (encoder == null) BitPerfectTier.BIT_PERFECT_HAL else BitPerfectTier.NON_BIT_PERFECT,
            bitPerfectReason = bridgeReason
        )

        while (running && !destroying && fo.sinkCount() > 0) {
            var got = 0
            while (got < chunkBytes) {
                val n = dis.read(buf, got, chunkBytes - got)
                if (n < 0) return
                got += n
            }
            if (Bus.txPaused) continue

            if (encoder != null) {
                val floats = when (srcEnc) {
                    ENC_PCM_FLOAT -> AudioSamples.pcmFloatBytesToFloatStereo(buf, got, srcCh)
                    ENC_PCM_24 -> AudioSamples.pcm24ToFloatStereo(buf, got, srcCh)
                    else -> AudioSamples.pcm16ToFloatStereo(buf, got, srcCh)
                }
                val resampled = AudioSamples.resampleStereo(floats, srcRate, outRate)
                val pcm16 = ByteArray(resampled.size * 2)
                var bi = 0
                for (s in resampled) {
                    val v = (s.coerceIn(-1f, 0.999999f) * 32767f).toInt().toShort()
                    pcm16[bi++] = (v.toInt() and 0xFF).toByte()
                    pcm16[bi++] = ((v.toInt() ushr 8) and 0xFF).toByte()
                }
                encoder.encodePcm16(pcm16, pcm16.size, ptsUs) { pkt ->
                    fo.broadcastAudio(pkt, pkt.size)
                    bytesSince += pkt.size
                }
                ptsUs += ((resampled.size / 2) * 1_000_000L) / outRate
            } else {
                fo.broadcastAudio(buf, got)
                bytesSince += got
            }

            val nowNs = System.nanoTime()
            if (nowNs - lastWaveNs >= 45_000_000L) {
                lastWaveNs = nowNs
                val peak = when (srcEnc) {
                    ENC_PCM_FLOAT -> AudioSamples.peakPcmFloatBytes(buf, got)
                    ENC_PCM_24 -> AudioSamples.peakPcm24(buf, got)
                    else -> AudioSamples.peakPcm16(buf, got)
                }
                val wave = when (srcEnc) {
                    ENC_PCM_FLOAT -> AudioSamples.waveformPcmFloatBytes(buf, got)
                    ENC_PCM_24 -> AudioSamples.waveformPcm24(buf, got)
                    else -> AudioSamples.waveformPcm16(buf, got)
                }
                TelemetryStore.updateTx(level = peak, info = "PC USB -> $codecName · $protoTag", waveform = wave)
            }
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastKbpsMs >= 500L) {
                val elapsed = (nowMs - lastKbpsMs).coerceAtLeast(1L)
                TelemetryStore.updateTx(kbps = ((bytesSince * 8L) / elapsed).toInt())
                bytesSince = 0L
                lastKbpsMs = nowMs
            }
        }
    }

    private fun pumpExternalSource(
        ext: PcmAudioSource,
        rate: Int,
        wireEncoding: Int,
        encoder: AudioStreamEncoder?,
        fo: SenderFanout,
        codecName: String,
        protoTag: String
    ) {
        val bps = when (ext.bitDepth) {
            32 -> 4
            24 -> 3
            else -> 2
        }
        val chunkBytes = (rate / 100) * ext.channelCount.coerceIn(1, 2) * bps
        val buf = ByteArray(chunkBytes)
        var lastKbpsMs = System.currentTimeMillis()
        var bytesSince = 0L
        var ptsUs = 0L
        var lastWaveNs = 0L

        while (running && !destroying && fo.sinkCount() > 0) {
            if (Bus.txPaused) {
                TelemetryStore.updateTx(level = 0f, kbps = 0, waveform = FloatArray(32))
                try { Thread.sleep(40) } catch (_: InterruptedException) { break }
                continue
            }
            val n = ext.readNextPcmChunk(buf, chunkBytes)
            if (n < 0) break
            if (n == 0) {
                try { Thread.sleep(5) } catch (_: InterruptedException) { break }
                continue
            }
            if (encoder != null) {
                encoder.encodePcm16(buf, n, ptsUs) { pkt ->
                    fo.broadcastAudio(pkt, pkt.size)
                    bytesSince += pkt.size
                }
                ptsUs += (n / (2 * ext.channelCount.coerceIn(1, 2))) * 1_000_000L / rate
            } else {
                fo.broadcastAudio(buf, n)
                bytesSince += n
            }
            val nowNs = System.nanoTime()
            if (nowNs - lastWaveNs >= 45_000_000L) {
                lastWaveNs = nowNs
                val peak = when (wireEncoding) {
                    ENC_PCM_FLOAT -> AudioSamples.peakPcmFloatBytes(buf, n)
                    ENC_PCM_24 -> AudioSamples.peakPcm24(buf, n)
                    else -> AudioSamples.peakPcm16(buf, n)
                }
                val wave = when (wireEncoding) {
                    ENC_PCM_FLOAT -> AudioSamples.waveformPcmFloatBytes(buf, n)
                    ENC_PCM_24 -> AudioSamples.waveformPcm24(buf, n)
                    else -> AudioSamples.waveformPcm16(buf, n)
                }
                TelemetryStore.updateTx(level = peak, info = "${formatRateKHz(rate)} · $codecName · $protoTag", waveform = wave)
            }
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastKbpsMs >= 500L) {
                val elapsed = (nowMs - lastKbpsMs).coerceAtLeast(1L)
                TelemetryStore.updateTx(kbps = ((bytesSince * 8L) / elapsed).toInt())
                bytesSince = 0L
                lastKbpsMs = nowMs
            }
        }
    }

    private fun pumpCapturedAudio(
        rec: AudioRecord,
        recEncoding: Int,
        rate: Int,
        wireEncoding: Int,
        encoder: AudioStreamEncoder?,
        fo: SenderFanout,
        codecName: String,
        protoTag: String
    ) {
        val framesPerChunk = rate / 100
        val bps = when (recEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
            else -> 2
        }
        val pcmBytes = ByteArray(framesPerChunk * 2 * bps)
        val floatBuf = if (recEncoding == AudioFormat.ENCODING_PCM_FLOAT) FloatArray(framesPerChunk * 2) else null
        val packedOutBuf = if (recEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
            ByteArray(framesPerChunk * 2 * if (wireEncoding == ENC_PCM_FLOAT) 4 else 3)
        } else null
        val silenceBytes = ByteArray(
            when (wireEncoding) {
                ENC_PCM_FLOAT -> framesPerChunk * 8
                ENC_PCM_24 -> framesPerChunk * 6
                else -> framesPerChunk * 4
            }
        )

        rec.startRecording()
        var lastData = System.nanoTime()
        var lastSilence = 0L
        var lastInfo = 0L
        var lastVu = 0L
        var totalBytes = 0L
        var bytesSinceKbps = 0L
        var lastKbpsMs = System.currentTimeMillis()
        var lastMetaMs = 0L
        var ptsUs = 0L
        var wasPaused = false
        var smoothedLevel = 0f

        while (running && !destroying && fo.sinkCount() > 0) {
            if (Bus.txPaused) {
                wasPaused = true
                TelemetryStore.updateTx(level = 0f, kbps = 0, waveform = FloatArray(32))
                try { Thread.sleep(50) } catch (_: InterruptedException) { break }
                continue
            }
            if (wasPaused) {
                wasPaused = false
                var drained = 0
                while (drained < 16) {
                    val d = try {
                        if (floatBuf != null) rec.read(floatBuf, 0, floatBuf.size, AudioRecord.READ_NON_BLOCKING)
                        else rec.read(pcmBytes, 0, pcmBytes.size, AudioRecord.READ_NON_BLOCKING)
                    } catch (_: Throwable) { 0 }
                    if (d <= 0) break
                    drained++
                }
                lastData = System.nanoTime()
                lastKbpsMs = System.currentTimeMillis()
                bytesSinceKbps = 0L
            }

            val now = System.nanoTime()
            if (floatBuf != null && packedOutBuf != null) {
                val samples = try { rec.read(floatBuf, 0, floatBuf.size, AudioRecord.READ_NON_BLOCKING) } catch (_: Throwable) { -1 }
                if (samples < 0) throw IOException("AudioRecord read failed")
                if (samples > 0) {
                    val outLen = if (wireEncoding == ENC_PCM_FLOAT) {
                        AudioSamples.floatArrayToLeBytes(floatBuf, samples, packedOutBuf)
                    } else {
                        AudioSamples.floatToPcm24Packed(floatBuf, samples, packedOutBuf)
                    }
                    fo.broadcastAudio(packedOutBuf, outLen)
                    totalBytes += outLen
                    bytesSinceKbps += outLen
                    lastData = now
                    if (now - lastVu > 45_000_000L) {
                        lastVu = now
                        smoothedLevel = smoothedLevel * 0.5f + AudioSamples.peakFloat(floatBuf, samples) * 0.5f
                        TelemetryStore.updateTx(
                            level = smoothedLevel,
                            waveform = AudioSamples.waveformFloat(floatBuf, samples)
                        )
                    }
                } else if (now - lastData > 250_000_000L && now - lastSilence >= 10_000_000L) {
                    fo.broadcastAudio(silenceBytes, silenceBytes.size)
                    totalBytes += silenceBytes.size
                    bytesSinceKbps += silenceBytes.size
                    lastSilence = now
                    smoothedLevel *= 0.7f
                    TelemetryStore.updateTx(level = smoothedLevel, waveform = FloatArray(32))
                } else try { Thread.sleep(1) } catch (_: InterruptedException) { break }
            } else {
                val n = try { rec.read(pcmBytes, 0, pcmBytes.size, AudioRecord.READ_NON_BLOCKING) } catch (_: Throwable) { -1 }
                if (n < 0) throw IOException("AudioRecord read failed")
                if (n > 0) {
                    if (encoder != null) {
                        encoder.encodePcm16(pcmBytes, n, ptsUs) { packet ->
                            fo.broadcastAudio(packet, packet.size)
                            totalBytes += packet.size
                            bytesSinceKbps += packet.size
                        }
                        ptsUs += (n / 4) * 1_000_000L / rate
                    } else {
                        fo.broadcastAudio(pcmBytes, n)
                        totalBytes += n
                        bytesSinceKbps += n
                    }
                    lastData = now
                    if (now - lastVu > 45_000_000L) {
                        lastVu = now
                        val peak = if (recEncoding == AudioFormat.ENCODING_PCM_24BIT_PACKED) {
                            AudioSamples.peakPcm24(pcmBytes, n)
                        } else {
                            AudioSamples.peakPcm16(pcmBytes, n)
                        }
                        smoothedLevel = smoothedLevel * 0.5f + peak * 0.5f
                        val wave = if (recEncoding == AudioFormat.ENCODING_PCM_24BIT_PACKED) {
                            AudioSamples.waveformPcm24(pcmBytes, n)
                        } else {
                            AudioSamples.waveformPcm16(pcmBytes, n)
                        }
                        TelemetryStore.updateTx(level = smoothedLevel, waveform = wave)
                    }
                } else if (now - lastData > 250_000_000L && now - lastSilence >= 10_000_000L) {
                    if (encoder != null) {
                        java.util.Arrays.fill(pcmBytes, 0)
                        encoder.encodePcm16(pcmBytes, pcmBytes.size, ptsUs) { packet ->
                            fo.broadcastAudio(packet, packet.size)
                            totalBytes += packet.size
                            bytesSinceKbps += packet.size
                        }
                        ptsUs += (pcmBytes.size / 4) * 1_000_000L / rate
                    } else {
                        fo.broadcastAudio(silenceBytes, silenceBytes.size)
                        totalBytes += silenceBytes.size
                        bytesSinceKbps += silenceBytes.size
                    }
                    lastSilence = now
                    smoothedLevel *= 0.7f
                    TelemetryStore.updateTx(level = smoothedLevel, waveform = FloatArray(32))
                } else try { Thread.sleep(1) } catch (_: InterruptedException) { break }
            }

            val nowMs = System.currentTimeMillis()
            if (nowMs - lastKbpsMs >= 500L) {
                val elapsed = (nowMs - lastKbpsMs).coerceAtLeast(1L)
                TelemetryStore.updateTx(kbps = ((bytesSinceKbps * 8L) / elapsed).toInt())
                bytesSinceKbps = 0L
                lastKbpsMs = nowMs
            }

            if (now - lastInfo > 1_000_000_000L) {
                lastInfo = now
                val kb = totalBytes / 1024
                val line = "${formatRateKHz(rate)} · $codecName · $protoTag · $kb KiB"
                Bus.senderInfo = line
                TelemetryStore.updateTx(info = line)
            }

            if (nowMs - lastMetaMs >= 1500L) {
                lastMetaMs = nowMs
                val pair = MediaControlListener.snapshotActiveMeta(this)
                if (pair != null) {
                    TelemetryStore.publishTxNowPlaying(pair.first)
                    fo.broadcastNowPlaying(pair.first, pair.second)
                }
            }
        }
    }

    private fun handleExtFrame(type: Int, payload: ByteArray) {
        when (type) {
            EXT_SEEK_POS -> {
                val posMs = ControlEnvelope.decodeSeekPos(payload) ?: return
                val ext = DacItEngine.externalPcmSource
                when {
                    activeSourceMode == StreamSourceMode.UsbPcBridge -> {
                        runCatching {
                            usbBridgeOut?.write(ControlEnvelope.buildFrame(EXT_SEEK_POS, payload))
                            usbBridgeOut?.flush()
                        }
                        updateTxStatus("Forwarded seek ${posMs / 1000}s to PC")
                    }
                    activeSourceMode == StreamSourceMode.LocalPlayer && ext == null -> {
                        LocalPlayerEngine.seekToMs(posMs)
                        updateTxStatus("Seek ${posMs / 1000}s")
                    }
                    ext != null -> {
                        ext.seekToMs(posMs)
                        updateTxStatus("Seek ${posMs / 1000}s")
                    }
                    else -> {
                        val res = runCatching { MediaControlListener.seekToPositionMs(this, posMs) }.getOrDefault("error")
                        updateTxStatus("Seek ${posMs / 1000}s ($res)")
                    }
                }
            }
            EXT_CAPABILITIES -> {
                val cap = ControlEnvelope.decodeCapabilities(payload) ?: return
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    Bus.receiverMaxSampleRateHz = cap.maxRateHz
                    Bus.receiverSupportedRates.clear()
                    Bus.receiverSupportedRates.addAll(cap.supportedRates)
                    val host = Bus.target.ifBlank { Bus.txConnectedDetail }
                    if (host.isNotBlank()) {
                        Bus.foundPeerInfo[host] = PeerCapabilityInfo(
                            name = Bus.savedReceivers.firstOrNull { it.host == host }?.name ?: host,
                            host = host,
                            os = cap.os,
                            maxSampleRateHz = cap.maxRateHz,
                            supportedRates = cap.supportedRates,
                            supportsBitPerfect = cap.supportsBitPerfect,
                            supportsUac = cap.supportsUacControl,
                            supportsDop = cap.supportsDop,
                            viaMdns = Bus.foundPeerInfo[host]?.viaMdns == true
                        )
                    }
                }
            }
            EXT_RATE_NEGOTIATE -> {
                val neg = ControlEnvelope.decodeRateNegotiate(payload) ?: return
                if (neg.grantedRateHz != neg.requestedRateHz && neg.reason.isNotBlank()) {
                    updateTxStatus(neg.reason)
                }
            }
        }
    }

    private fun handleCommand(cmd: Int) {
        try {
            if (activeSourceMode == StreamSourceMode.UsbPcBridge) {
                runCatching {
                    usbBridgeOut?.write(cmd and 0xFF)
                    usbBridgeOut?.flush()
                }
                updateTxStatus("Forwarded command to PC")
                return
            }
            if (activeSourceMode == StreamSourceMode.LocalPlayer && DacItEngine.externalPcmSource == null) {
                when {
                    cmd == CMD_PLAY -> {
                        LocalPlayerEngine.playing = true
                        fanout?.broadcastStateByte(CMD_STATE_PLAYING)
                        updateTxStatus("Player resumed")
                    }
                    cmd == CMD_PAUSE -> {
                        LocalPlayerEngine.playing = false
                        fanout?.broadcastStateByte(CMD_STATE_PAUSED)
                        updateTxStatus("Player paused")
                    }
                    cmd == CMD_NEXT -> {
                        LocalPlayerEngine.skipNext()
                        fanout?.broadcastStateByte(CMD_STATE_NEXT)
                        updateTxStatus("Player skipped next")
                    }
                    cmd == CMD_PREV -> {
                        LocalPlayerEngine.skipPrev()
                        fanout?.broadcastStateByte(CMD_STATE_PREV)
                        updateTxStatus("Player skipped previous")
                    }
                    cmd == CMD_SEEK_FWD -> {
                        LocalPlayerEngine.seekRelativeSec(Bus.seekStepSec)
                        updateTxStatus("Player seek +${Bus.seekStepSec}s")
                    }
                    cmd == CMD_SEEK_BACK -> {
                        LocalPlayerEngine.seekRelativeSec(-Bus.seekStepSec)
                        updateTxStatus("Player seek −${Bus.seekStepSec}s")
                    }
                    decodeSeekStepCmd(cmd) != null -> {
                        val (fwd, sec) = decodeSeekStepCmd(cmd)!!
                        LocalPlayerEngine.seekRelativeSec(if (fwd) sec else -sec)
                        updateTxStatus("Player seek ${if (fwd) "+" else "−"}${sec}s")
                    }
                    cmd == CMD_VOL_UP || cmd == CMD_VOL_DOWN -> {
                        adjustSenderVolume(cmd)
                    }
                }
                return
            }

            when (cmd) {
                CMD_PLAY -> {
                    val res = runCatching { MediaControlListener.play(this) }.getOrDefault("error")
                    if (res == "no controller" || res == "error") {
                        updateTxStatus("No active media player")
                        fanout?.broadcastStateByte(CMD_STATE_NOCONTROL)
                    } else {
                        updateTxStatus("Source playing ($res)")
                        fanout?.broadcastStateByte(CMD_STATE_PLAYING)
                    }
                }
                CMD_PAUSE -> {
                    val res = runCatching { MediaControlListener.pause(this) }.getOrDefault("error")
                    if (res == "no controller" || res == "error") {
                        updateTxStatus("No active media player")
                        fanout?.broadcastStateByte(CMD_STATE_NOCONTROL)
                    } else {
                        updateTxStatus("Source paused ($res)")
                        fanout?.broadcastStateByte(CMD_STATE_PAUSED)
                    }
                }
                CMD_NEXT -> {
                    val res = runCatching { MediaControlListener.next(this) }.getOrDefault("error")
                    if (res == "no controller" || res == "error") {
                        updateTxStatus("No active media player")
                        fanout?.broadcastStateByte(CMD_STATE_NOCONTROL)
                    } else {
                        updateTxStatus("Next track ($res)")
                        fanout?.broadcastStateByte(CMD_STATE_NEXT)
                    }
                }
                CMD_PREV -> {
                    val res = runCatching { MediaControlListener.prev(this) }.getOrDefault("error")
                    if (res == "no controller" || res == "error") {
                        updateTxStatus("No active media player")
                        fanout?.broadcastStateByte(CMD_STATE_NOCONTROL)
                    } else {
                        updateTxStatus("Previous track ($res)")
                        fanout?.broadcastStateByte(CMD_STATE_PREV)
                    }
                }
                CMD_VOL_UP, CMD_VOL_DOWN -> adjustSenderVolume(cmd)
                CMD_SEEK_FWD, CMD_SEEK_BACK -> {
                    val fwd = cmd == CMD_SEEK_FWD
                    val res = runCatching { MediaControlListener.seek(this, fwd, null) }.getOrDefault("error")
                    if (res == "no controller" || res == "error") {
                        updateTxStatus("No active media player")
                        fanout?.broadcastStateByte(CMD_STATE_NOCONTROL)
                    } else {
                        updateTxStatus("Seek ${if (fwd) "+" else "−"}${Bus.seekStepSec}s ($res)")
                    }
                }
                CMD_SEEK_END -> {
                    MediaControlListener.endSeekSession()
                    updateTxStatus(lastTxDetail.ifBlank { "Ready" })
                }
                else -> {
                    val decoded = decodeSeekStepCmd(cmd)
                    if (decoded != null) {
                        val (fwd, sec) = decoded
                        val res = runCatching { MediaControlListener.seek(this, fwd, sec) }.getOrDefault("error")
                        if (res == "no controller" || res == "error") {
                            updateTxStatus("No active media player")
                            fanout?.broadcastStateByte(CMD_STATE_NOCONTROL)
                        } else {
                            updateTxStatus("Seek ${if (fwd) "+" else "−"}${sec}s ($res)")
                        }
                    }
                }
            }
        } catch (t: Throwable) { logCrash(this, t) }
    }

    private fun adjustSenderVolume(cmd: Int) {
        val am = getSystemService(AudioManager::class.java)
        val systemMuted = Bus.mute &&
            (Bus.muteMode == MuteMode.SessionAndMinVol || Bus.muteMode == MuteMode.StrictZero)
        if (systemMuted) {
            updateTxStatus("Remote volume ignored (mute active)")
        } else {
            val dir = if (cmd == CMD_VOL_UP) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0)
            updateTxStatus("Source volume ${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}")
        }
    }

    override fun onDestroy() {
        if (destroying) { try { super.onDestroy() } catch (_: Throwable) {}; return }
        destroying = true
        activeInstance = null
        running = false
        LocalPlayerEngine.onMetadataBroadcast = null
        Bus.txOn = false
        Bus.txPaused = false
        Bus.txConnectedTransport = null
        Bus.txConnectedDetail = ""
        Bus.senderInfo = ""
        Bus.senderCommandSink = null
        Bus.senderExtSink = null
        TelemetryStore.resetTx()
        fanout?.closeAll(sendShutdown = true)
        fanout = null
        try { unregisterReceiver(sessionReceiver) } catch (_: Exception) {}
        muteController.stop(cleanStop = cleanStopRequested)
        usbBridgeOut = null
        Bus.usbPcBridgeConnected = false
        powerLocks.release()
        projection = null
        try { super.onDestroy() } catch (_: Throwable) {}
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        try { Bus.senderCommandSink = null; Bus.senderExtSink = null } catch (_: Throwable) {}
        try { muteController.stop(cleanStop = false) } catch (_: Throwable) {}
        try { super.onTaskRemoved(rootIntent) } catch (_: Throwable) {}
    }
}
