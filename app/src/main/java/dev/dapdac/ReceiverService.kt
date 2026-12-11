package dev.dapdac

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothSocket
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.view.KeyEvent
import java.io.DataInputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class ReceiverService : Service() {
    companion object {
        @Volatile var instance: ReceiverService? = null

        fun sendCommandStatic(cmd: Int) {
            val svc = instance
            if (svc == null || !Bus.rxOn) {
                Bus.rxStatus = "Start receiver first to send media commands"
                return
            }
            svc.enqueueCommand(cmd)
        }

        fun syncVolumeRemapStatic() {
            instance?.syncVolumeRemap()
        }

        const val ACTION_PREV = "dev.dapdac.RX_PREV"
        const val ACTION_TOGGLE = "dev.dapdac.RX_TOGGLE"
        const val ACTION_NEXT = "dev.dapdac.RX_NEXT"
        const val ACTION_END = "dev.dapdac.RX_END"
        const val ACTION_BT_START = "dev.dapdac.RX_BT_START"
        const val ACTION_BT_STOP = "dev.dapdac.RX_BT_STOP"
    }

    @Volatile private var running = false
    @Volatile private var destroying = false
    private var server: ServerSocket? = null
    private var cmdServer: ServerSocket? = null
    private var disco: DatagramSocket? = null
    private var udpReceiver: UdpAudioReceiver? = null
    private val commandOutputs = CopyOnWriteArrayList<OutputStream>()
    private val activeSockets = CopyOnWriteArrayList<Socket>()
    private val activeBtSockets = CopyOnWriteArrayList<BluetoothSocket>()
    private var mediaSession: MediaSession? = null
    private val cmdLock = Any()
    private var cmdExecutor: ExecutorService? = null
    private lateinit var mixer: ReceiverMixer
    private val powerLocks = PowerLocks("Receiver")
    @Volatile private var currentAudioSummary: String = ""
    @Volatile private var lastNotifKey: String = ""

    private val remoteVolumeProvider = object : VolumeProvider(VOLUME_CONTROL_RELATIVE, 100, 50) {
        override fun onAdjustVolume(direction: Int) {
            when {
                direction > 0 -> enqueueCommand(CMD_VOL_UP)
                direction < 0 -> enqueueCommand(CMD_VOL_DOWN)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        runCatching { Prefs.load(this) }
        cmdExecutor = Executors.newSingleThreadExecutor()
        mixer = ReceiverMixer(
            ctx = this,
            onStatusChanged = { summary ->
                currentAudioSummary = summary
                refreshRxStatusAndNotification()
            },
            onAllIdle = {
                currentAudioSummary = ""
                Bus.rxNote = ""
                Bus.rxMediaPaused = false
                Bus.rxKbps = 0
                Bus.rxPacketLossPct = 0f
                Bus.rxWaveform = FloatArray(32)
                syncVolumeRemap(forceActive = false)
                if (running && !destroying) {
                    Bus.rxStatus = if (Bus.btOn) "Bluetooth & Network waiting for a sender…"
                    else "Sender disconnected — waiting for a sender…"
                }
                updateNotification()
            }
        )
        ensureMediaSession()
        runCatching { AudioHalHelper.inspectOutputHal(this) }
    }

    override fun onBind(i: Intent?) = null

    private fun ensureMediaSession() {
        if (mediaSession != null) return
        val session = MediaSession(this, "DACItRx")
        val mediaButtonIntent = Intent(Intent.ACTION_MEDIA_BUTTON).setClass(this, ReceiverService::class.java)
        val pending = PendingIntent.getService(
            this, 10, mediaButtonIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
        @Suppress("DEPRECATION")
        session.setMediaButtonReceiver(pending)
        @Suppress("DEPRECATION")
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() { enqueueCommand(CMD_PLAY) }
            override fun onPause() { enqueueCommand(CMD_PAUSE) }
            override fun onSkipToNext() { enqueueCommand(CMD_NEXT) }
            override fun onSkipToPrevious() { enqueueCommand(CMD_PREV) }
            override fun onRewind() { enqueueCommand(CMD_PREV) }
            override fun onFastForward() { enqueueCommand(CMD_NEXT) }
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                val ke = mediaButtonIntent.parcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                if (ke?.action == KeyEvent.ACTION_DOWN && handleMediaKeyCode(ke.keyCode)) return true
                return super.onMediaButtonEvent(mediaButtonIntent)
            }
        })
        session.isActive = true
        mediaSession = session
        syncVolumeRemap()
        updateSessionMetadataAndState()
    }

    fun syncVolumeRemap(forceActive: Boolean = false) {
        val session = mediaSession ?: return
        try {
            val wantRemote = running && !destroying && Bus.rxRemap == RemapMode.All &&
                (forceActive || mixer.sourceCount() > 0 || currentAudioSummary.isNotBlank())
            if (wantRemote) {
                session.setPlaybackToRemote(remoteVolumeProvider)
            } else {
                session.setPlaybackToLocal(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
            }
        } catch (_: Throwable) {}
    }

    private fun handleMediaKeyCode(keyCode: Int): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY -> { enqueueCommand(CMD_PLAY); true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { enqueueCommand(CMD_PAUSE); true }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> {
                enqueueCommand(if (Bus.rxMediaPaused) CMD_PLAY else CMD_PAUSE)
                true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { enqueueCommand(CMD_NEXT); true }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_REWIND -> { enqueueCommand(CMD_PREV); true }
            else -> false
        }
    }

    private fun enqueueCommand(cmd: Int) {
        val exec = cmdExecutor ?: return
        exec.execute {
            if (commandOutputs.isEmpty()) {
                Bus.rxNote = "Waiting for a sender…"
                refreshRxStatusAndNotification()
                return@execute
            }
            var sentAny = false
            val dead = ArrayList<OutputStream>()
            synchronized(cmdLock) {
                for (co in commandOutputs) {
                    try {
                        co.write(cmd)
                        co.flush()
                        sentAny = true
                    } catch (_: Throwable) {
                        dead.add(co)
                    }
                }
            }
            if (dead.isNotEmpty()) commandOutputs.removeAll(dead.toSet())
            if (!sentAny) {
                Bus.rxNote = "Waiting for a sender…"
                refreshRxStatusAndNotification()
                return@execute
            }
            when (cmd) {
                CMD_PLAY -> { Bus.rxMediaPaused = false; Bus.rxNote = "Command sent: Play" }
                CMD_PAUSE -> { Bus.rxMediaPaused = true; Bus.rxNote = "Command sent: Pause" }
                CMD_NEXT -> Bus.rxNote = "Command sent: Next"
                CMD_PREV -> Bus.rxNote = "Command sent: Previous"
                CMD_VOL_UP -> Bus.rxNote = "Command sent: Volume +"
                CMD_VOL_DOWN -> Bus.rxNote = "Command sent: Volume −"
                else -> Bus.rxNote = "Command sent"
            }
            refreshRxStatusAndNotification()
        }
    }

    private fun toggleMedia() {
        enqueueCommand(if (Bus.rxMediaPaused) CMD_PLAY else CMD_PAUSE)
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        try {
            ensureMediaSession()
            startForeground(1, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            powerLocks.acquire(this)

            when (i?.action) {
                ACTION_TOGGLE -> { toggleMedia(); return START_STICKY }
                ACTION_NEXT -> { enqueueCommand(CMD_NEXT); return START_STICKY }
                ACTION_PREV -> { enqueueCommand(CMD_PREV); return START_STICKY }
                ACTION_END -> { stopSelf(); return START_STICKY }
                ACTION_BT_START -> {
                    ensureNetworkListeners()
                    startBluetoothListener()
                    return START_STICKY
                }
                ACTION_BT_STOP -> {
                    BluetoothSppHelper.stopServer()
                    if (mixer.sourceCount() == 0 && running) {
                        Bus.rxStatus = "Waiting for a sender…"
                    }
                    updateNotification(force = true)
                    return START_STICKY
                }
                Intent.ACTION_MEDIA_BUTTON -> {
                    val ke = i.parcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    if (ke?.action == KeyEvent.ACTION_DOWN) handleMediaKeyCode(ke.keyCode)
                    return START_STICKY
                }
            }

            val acc = i?.parcelableExtra<UsbAccessory>("acc")
            if (acc != null) {
                Bus.rxStatus = "Switching to USB accessory…"
                Bus.rxNote = ""
                currentAudioSummary = ""
                closeNetworkAndBtListeners()
                updateNotification(force = true)
                thread(name = "rx-usb-takeover") {
                    try {
                        Thread.sleep(80)
                        running = true
                        Bus.rxOn = true
                        Bus.rxStatus = "USB accessory received"
                        updateNotification(force = true)
                        usbLoopRetry(acc)
                    } catch (t: Throwable) { logCrash(this@ReceiverService, t) }
                }
                return START_STICKY
            }

            ensureNetworkListeners()
        } catch (t: Throwable) {
            logCrash(this, t)
            Bus.rxStatus = "Start failed: ${t.javaClass.simpleName}: ${t.message}"
        }
        return START_STICKY
    }

    private fun ensureNetworkListeners() {
        if (!running) {
            running = true
            Bus.rxOn = true
            Bus.rxMediaPaused = false
            Bus.rxNote = ""
            currentAudioSummary = ""
            Bus.rxStatus = "Waiting for a sender…"
            updateNotification(force = true)
            thread(name = "rx-disco") { try { discoveryLoop() } catch (t: Throwable) { logCrash(this@ReceiverService, t) } }
            thread(name = "rx-accept") { try { loop() } catch (t: Throwable) { logCrash(this@ReceiverService, t) } }
            thread(name = "rx-cmd") { try { cmdLoop() } catch (t: Throwable) { logCrash(this@ReceiverService, t) } }
            val udpRx = UdpAudioReceiver(
                ctx = this,
                isRunning = { running },
                onSession = { id, label, dis, closable ->
                    mixer.handleIncomingStream(id, label, dis, closable) {
                        syncVolumeRemap(forceActive = true)
                        Bus.rxStatus = if (mixer.sourceCount() > 1) {
                            "Mixing ${mixer.sourceCount()} sources"
                        } else {
                            "Playing from $label"
                        }
                        updateNotification()
                    }
                }
            )
            udpReceiver = udpRx
            thread(name = "rx-udp") { try { udpRx.startLoop() } catch (t: Throwable) { logCrash(this@ReceiverService, t) } }
        } else {
            updateNotification(force = true)
        }
    }

    private fun startBluetoothListener() {
        BluetoothSppHelper.startServer(this) { sock ->
            activeBtSockets.add(sock)
            thread(name = "rx-bt-client", isDaemon = true) {
                val out = runCatching { sock.outputStream }.getOrNull()
                if (out != null) commandOutputs.add(out)
                val btName = if (Build.VERSION.SDK_INT < 31 ||
                    checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    try { sock.remoteDevice?.name } catch (_: SecurityException) { null }
                } else null
                val label = btName?.takeIf { it.isNotBlank() } ?: "Bluetooth"
                val id = "bt-${sock.remoteDevice?.address ?: System.nanoTime()}"
                var demux: FramedDemuxResult? = null
                try {
                    demux = openFramedOrLegacyStream(sock.inputStream.buffered(32768)) { cmd -> handleIncoming(cmd) }
                    mixer.handleIncomingStream(id, label, demux.audioStream, demux) {
                        syncVolumeRemap(forceActive = true)
                        Bus.rxStatus = "Playing from $label (Bluetooth)"
                        updateNotification()
                    }
                } catch (_: IOException) {
                } catch (t: Throwable) {
                    logCrash(this@ReceiverService, t)
                } finally {
                    if (out != null) commandOutputs.remove(out)
                    activeBtSockets.remove(sock)
                    try { demux?.close() } catch (_: Throwable) {}
                    try { sock.close() } catch (_: Throwable) {}
                }
            }
        }
    }

    private fun closeNetworkAndBtListeners() {
        running = false
        BluetoothSppHelper.stopServer()
        udpReceiver?.close()
        udpReceiver = null
        mixer.stopAll()
        try { server?.close() } catch (_: Exception) {}
        try { cmdServer?.close() } catch (_: Exception) {}
        try { disco?.close() } catch (_: Exception) {}
        server = null; cmdServer = null; disco = null
        for (s in activeSockets) { try { s.close() } catch (_: Exception) {} }
        for (s in activeBtSockets) { try { s.close() } catch (_: Exception) {} }
        activeSockets.clear()
        activeBtSockets.clear()
        commandOutputs.clear()
        syncVolumeRemap(forceActive = false)
    }

    private fun refreshRxStatusAndNotification() {
        val summary = currentAudioSummary
        val note = Bus.rxNote
        if (summary.isNotBlank()) {
            val stateLabel = if (Bus.rxMediaPaused) "Source paused" else "Playing"
            val extra = if (note.isNotBlank() && note != "Source paused" && note != "Source playing") " · $note" else ""
            Bus.rxStatus = "$stateLabel: $summary$extra"
        } else if (note.isNotBlank()) {
            Bus.rxStatus = note
        }
        updateNotification()
    }

    private fun currentNotificationText(): String {
        val note = Bus.rxNote
        return when {
            currentAudioSummary.isNotBlank() && Bus.rxMediaPaused -> "Source paused · $currentAudioSummary"
            currentAudioSummary.isNotBlank() && note.isNotBlank() && note != "Source playing" -> "$note · $currentAudioSummary"
            currentAudioSummary.isNotBlank() -> "Playing · $currentAudioSummary"
            Bus.rxMediaPaused -> "Source paused"
            Bus.rxStatus.isNotBlank() -> Bus.rxStatus
            else -> "Receiver running"
        }
    }

    private fun updateSessionMetadataAndState() {
        val session = mediaSession ?: return
        val playing = !Bus.rxMediaPaused
        val state = if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_REWIND or PlaybackState.ACTION_FAST_FORWARD
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(actions)
                .setState(state, PlaybackState.PLAYBACK_POSITION_UNKNOWN, if (playing) 1f else 0f)
                .build()
        )
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, "DACIt Receiver")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, currentNotificationText())
                .putLong(MediaMetadata.METADATA_KEY_DURATION, -1L)
                .build()
        )
    }

    private fun pi(action: String, code: Int): PendingIntent = PendingIntent.getService(
        this, code, Intent(this, ReceiverService::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun buildNotification(): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("dac", "DACIt", NotificationManager.IMPORTANCE_LOW))
        val openAppIntent = PendingIntent.getActivity(
            this, 100, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val toggleText = if (Bus.rxMediaPaused) "Play" else "Pause"
        val toggleIcon = if (Bus.rxMediaPaused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause
        val builder = Notification.Builder(this, "dac")
            .setContentTitle("DACIt Receiver")
            .setContentText(currentNotificationText())
            .setSmallIcon(if (Bus.rxMediaPaused) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play)
            .setContentIntent(openAppIntent)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_media_previous), "Previous", pi(ACTION_PREV, 11)).build())
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, toggleIcon), toggleText, pi(ACTION_TOGGLE, 12)).build())
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_media_next), "Next", pi(ACTION_NEXT, 14)).build())
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), "Stop", pi(ACTION_END, 15)).build())
        mediaSession?.let { session ->
            builder.setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2))
        }
        return builder.build()
    }

    private fun updateNotification(force: Boolean = false) {
        val text = currentNotificationText()
        val key = "${Bus.rxMediaPaused}|$text"
        if (!force && key == lastNotifKey) return
        lastNotifKey = key
        updateSessionMetadataAndState()
        try { getSystemService(NotificationManager::class.java).notify(1, buildNotification()) } catch (_: Throwable) {}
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
                thread(name = "rx-cmd-client", isDaemon = true) {
                    try {
                        val cin = s.getInputStream()
                        val cmdBuf = ByteArray(1)
                        while (running) {
                            val n = cin.read(cmdBuf)
                            if (n < 0) break
                            if (n == 1) {
                                val c = cmdBuf[0].toInt() and 0xFF
                                if (c == CMD_SHUTDOWN) break
                                handleIncoming(c)
                            }
                        }
                    } catch (_: Throwable) {
                    } finally {
                        try { s.close() } catch (_: Throwable) {}
                    }
                }
            } catch (_: InterruptedException) { return }
            catch (_: Exception) { if (!running) break }
        }
    }

    private fun dispatchLocalDapMedia(keyCode: Int, label: String, listenerAction: () -> String) {
        val result = if (MediaControlListener.isGranted(this)) {
            runCatching { listenerAction() }.getOrDefault("no controller")
        } else "no controller"
        if (result == "no controller" || result == "error") {
            val am = getSystemService(AudioManager::class.java)
            val session = mediaSession
            val wasActive = session?.isActive == true
            try {
                if (wasActive) session?.isActive = false
                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            } catch (_: Throwable) {
            } finally {
                if (wasActive) {
                    try { Thread.sleep(60) } catch (_: InterruptedException) {}
                    try { session?.isActive = true } catch (_: Throwable) {}
                }
            }
        }
        Bus.rxNote = "DAP media: $label"
        refreshRxStatusAndNotification()
    }

    private fun handleIncoming(cmd: Int) {
        when (cmd) {
            CMD_PLAY -> dispatchLocalDapMedia(KeyEvent.KEYCODE_MEDIA_PLAY, "Play") { MediaControlListener.play(this) }
            CMD_PAUSE -> dispatchLocalDapMedia(KeyEvent.KEYCODE_MEDIA_PAUSE, "Pause") { MediaControlListener.pause(this) }
            CMD_NEXT -> dispatchLocalDapMedia(KeyEvent.KEYCODE_MEDIA_NEXT, "Next") { MediaControlListener.next(this) }
            CMD_PREV -> dispatchLocalDapMedia(KeyEvent.KEYCODE_MEDIA_PREVIOUS, "Previous") { MediaControlListener.prev(this) }
            CMD_VOL_UP -> adjustDapVolume(AudioManager.ADJUST_RAISE)
            CMD_VOL_DOWN -> adjustDapVolume(AudioManager.ADJUST_LOWER)
            CMD_STATE_PLAYING -> { Bus.rxMediaPaused = false; Bus.rxNote = "Source playing"; refreshRxStatusAndNotification() }
            CMD_STATE_PAUSED -> { Bus.rxMediaPaused = true; Bus.rxNote = "Source paused"; refreshRxStatusAndNotification() }
            CMD_STATE_NEXT -> { Bus.rxNote = "Source skipped next"; refreshRxStatusAndNotification() }
            CMD_STATE_PREV -> { Bus.rxNote = "Source skipped previous"; refreshRxStatusAndNotification() }
            CMD_STATE_NOCONTROL -> { Bus.rxNote = "No active media player on source"; refreshRxStatusAndNotification() }
        }
    }

    private fun adjustDapVolume(dir: Int) {
        try {
            val am = getSystemService(AudioManager::class.java)
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0)
            Bus.rxNote = "DAP volume: ${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}"
            refreshRxStatusAndNotification()
        } catch (_: Throwable) {}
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
            try {
                val s = bound.accept()
                s.tcpNoDelay = true
                activeSockets.add(s)
                thread(name = "rx-tcp-client", isDaemon = true) {
                    val out = runCatching { s.getOutputStream() }.getOrNull()
                    if (out != null) commandOutputs.add(out)
                    val host = s.inetAddress.hostAddress ?: "Sender"
                    val id = "tcp-$host-${s.port}"
                    try {
                        val d = DataInputStream(s.getInputStream().buffered(65536))
                        mixer.handleIncomingStream(id, host, d, s) {
                            syncVolumeRemap(forceActive = true)
                            Bus.rxStatus = if (mixer.sourceCount() > 1) {
                                "Mixing ${mixer.sourceCount()} sources"
                            } else {
                                "Playing from $host"
                            }
                            updateNotification()
                        }
                    } catch (t: Throwable) {
                        if (running) logCrash(this@ReceiverService, t)
                    } finally {
                        if (out != null) commandOutputs.remove(out)
                        activeSockets.remove(s)
                        try { s.close() } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) { if (!running) break }
        }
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
                updateNotification()
                try { Thread.sleep(500) } catch (_: InterruptedException) { return }
            }
        }
        currentAudioSummary = ""
        if (failed) Bus.rxStatus += " — gave up, unplug and replug the cable"
        else if (Bus.rxStatus.startsWith("Playing")) Bus.rxStatus = "Waiting for a sender…"
        updateNotification()
    }

    private fun usbOnce(acc: UsbAccessory) {
        val pfd = getSystemService(UsbManager::class.java).openAccessory(acc) ?: run {
            Bus.rxStatus = "Failed to open USB accessory"; updateNotification(); return
        }
        pfd.use {
            val stream = FileInputStream(it.fileDescriptor)
            val out = FileOutputStream(it.fileDescriptor)
            commandOutputs.add(out)
            Bus.rxStatus = "USB open, waiting for header…"
            var demux: FramedDemuxResult? = null
            try {
                demux = openFramedOrLegacyStream(AccStream(stream)) { cmd -> handleIncoming(cmd) }
                mixer.handleIncomingStream("usb-aoa", "USB Cable", demux.audioStream, demux) {
                    syncVolumeRemap(forceActive = true)
                    Bus.rxStatus = "Playing over USB cable"
                    updateNotification()
                }
            } finally {
                commandOutputs.remove(out)
                try { demux?.close() } catch (_: Throwable) {}
            }
        }
    }

    override fun onDestroy() {
        if (destroying) { try { super.onDestroy() } catch (_: Throwable) {}; return }
        destroying = true
        try {
            instance = null
            running = false
            Bus.rxOn = false; Bus.rxMediaPaused = false; Bus.rxNote = ""; Bus.rxStatus = "Stopped"
            Bus.audioInfo = ""; Bus.rxLevel = 0f; Bus.rxKbps = 0; Bus.rxPacketLossPct = 0f; Bus.rxWaveform = FloatArray(32)
            currentAudioSummary = ""
            if (Bus.hotspotIp.isNotBlank()) {
                HotspotHelper.stop()
                Bus.hotspotIp = ""; Bus.hotspotSsid = ""; Bus.hotspotPass = ""
            }
            if (Bus.directOn) WifiDirectHelper.stopListen()
            try {
                for (co in commandOutputs) {
                    thread { try { co.write(CMD_SHUTDOWN); co.flush() } catch (_: Throwable) {} }
                }
                if (commandOutputs.isNotEmpty()) try { Thread.sleep(50) } catch (_: InterruptedException) {}
            } catch (_: Throwable) {}
            closeNetworkAndBtListeners()
            powerLocks.release()
            cmdExecutor?.shutdownNow()
            cmdExecutor = null
            try { mediaSession?.isActive = false; mediaSession?.release() } catch (_: Throwable) {}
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
