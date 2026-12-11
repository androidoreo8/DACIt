package dev.dapdac

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.media.projection.MediaProjectionManager
import android.media.session.MediaSession
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private val projection = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) {
            val data = r.data ?: return@registerForActivityResult
            val hosts = ArrayList(
                when (Bus.transport) {
                    Transport.NETWORK, Transport.DIRECT -> resolvedNetworkTargets()
                    Transport.HOTSPOT -> listOfNotNull(Bus.hotspotHost.trim().takeIf { it.isNotBlank() })
                    else -> emptyList()
                }
            )
            val intent = Intent(this, SenderService::class.java)
                .putExtra("transport", Bus.transport.name)
                .putStringArrayListExtra("hosts", hosts)
                .putExtra("host", hosts.firstOrNull().orEmpty())
                .putExtra("usb", if (Bus.transport == Transport.USB) Bus.usbName else null)
                .putExtra("bt_addr", Bus.btTargetAddress)
                .putExtra("mute", Bus.mute)
                .putExtra("rate", Bus.sampleRate)
                .putExtra("code", r.resultCode)
                .putExtra("data", data)
            startForegroundService(intent)
        }
    }

    var showQr by mutableStateOf(false)
    var showDiagnostics by mutableStateOf(false)
    var showNotificationPrompt by mutableStateOf(false)
    var activeTab by mutableIntStateOf(0)
    private var notificationPromptDismissedThisSession = false
    private var isRequestingPermission = false
    private var notificationGranted by mutableStateOf(false)
    private var physicalMediaSession: MediaSession? = null
    private var isPlaying = false
    private var usbReceiverRegistered = false

    private val usbEventsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED,
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    refreshUsb(force = true)
                    runCatching { AudioHalHelper.inspectOutputHal(this@MainActivity) }
                }
            }
        }
    }

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        isRequestingPermission = false
        refreshPermissionState(this)
    }

    private val btPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        refreshPermissionState(this)
        if (granted) {
            BluetoothSppHelper.refreshPairedDevices(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, t ->
            try { logCrash(this, t) } catch (_: Throwable) {}
            try { prev?.uncaughtException(thread, t) } catch (_: Throwable) {}
        }
        try { Prefs.load(this) } catch (t: Throwable) { logCrash(this, t) }
        activeTab = Prefs.savedTab(this)
        refreshPermissionState(this)
        runCatching { AudioHalHelper.inspectOutputHal(this) }
        requestMissingPermissions()
        notificationGranted = try { MediaControlListener.isGranted(this) } catch (_: Throwable) { false }
        maybeShowNotificationPrompt()
        try { initPhysicalMediaSession() } catch (t: Throwable) { logCrash(this, t) }
        try { registerUsbEvents() } catch (t: Throwable) { logCrash(this, t) }
        try { handle(intent) } catch (t: Throwable) { logCrash(this, t) }
        try { checkExistingAccessory() } catch (t: Throwable) { logCrash(this, t) }
        try { setContent { App(this) } }
        catch (t: Throwable) {
            logCrash(this, t)
            setContent {
                MaterialTheme(colorScheme = dacDarkColorScheme()) {
                    Surface(Modifier.fillMaxSize()) {
                        Column(
                            Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(24.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text("DACIt couldn't start.", style = MaterialTheme.typography.titleLarge)
                            Text("${t.javaClass.simpleName}: ${t.message ?: "no message"}", style = MaterialTheme.typography.bodyMedium)
                            Button({ recreate() }) { Text("Restart") }
                        }
                    }
                }
            }
        }
    }

    private fun registerUsbEvents() {
        if (usbReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(this, usbEventsReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        usbReceiverRegistered = true
    }

    fun onTabSelected(index: Int) {
        activeTab = index
        Prefs.saveTab(this, index)
        maybeShowNotificationPrompt()
    }

    private fun maybeShowNotificationPrompt() {
        if (activeTab != 1) {
            showNotificationPrompt = false
            return
        }
        if (!notificationGranted && !Prefs.neverAsk(this) && !notificationPromptDismissedThisSession) {
            showNotificationPrompt = true
        }
    }

    fun dismissNotificationPromptForSession() {
        notificationPromptDismissedThisSession = true
        showNotificationPrompt = false
    }

    fun requestPermissionsNow() = requestMissingPermissions()

    private fun requestMissingPermissions() {
        refreshPermissionState(this)
        if (isRequestingPermission) return
        val missing = missingRuntimePermissions(this)
        if (missing.isEmpty()) return
        isRequestingPermission = true
        try { permissionLauncher.launch(missing.toTypedArray()) }
        catch (t: Throwable) { isRequestingPermission = false; logCrash(this, t) }
    }

    fun ensureBluetoothPermissionAndRefresh() {
        refreshPermissionState(this)
        if (hasBluetoothPermission(this)) {
            BluetoothSppHelper.refreshPairedDevices(this)
        } else if (Build.VERSION.SDK_INT >= 31) {
            btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionState(this)
        notificationGranted = try { MediaControlListener.isGranted(this) } catch (_: Throwable) { false }
        maybeShowNotificationPrompt()
        if (hasBluetoothPermission(this)) {
            BluetoothSppHelper.refreshPairedDevices(this)
        }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); try { handle(intent) } catch (t: Throwable) { logCrash(this, t) } }
    override fun onStart() { super.onStart(); physicalMediaSession?.isActive = !Bus.rxOn }
    override fun onStop() { physicalMediaSession?.isActive = false; super.onStop() }
    override fun onDestroy() {
        if (usbReceiverRegistered) {
            try { unregisterReceiver(usbEventsReceiver) } catch (_: Throwable) {}
            usbReceiverRegistered = false
        }
        try { physicalMediaSession?.release() } catch (_: Throwable) {}
        physicalMediaSession = null
        super.onDestroy()
    }

    private fun initPhysicalMediaSession() {
        if (physicalMediaSession != null) return
        val session = MediaSession(this, "DACItPhysical")
        val mediaButtonIntent = Intent(Intent.ACTION_MEDIA_BUTTON).setClass(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this, 0, mediaButtonIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
        @Suppress("DEPRECATION")
        session.setMediaButtonReceiver(pending)
        @Suppress("DEPRECATION")
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() { if (Bus.rxOn) ReceiverService.sendCommandStatic(CMD_PLAY) }
            override fun onPause() { if (Bus.rxOn) ReceiverService.sendCommandStatic(CMD_PAUSE) }
            override fun onSkipToNext() { if (Bus.rxOn) ReceiverService.sendCommandStatic(CMD_NEXT) }
            override fun onSkipToPrevious() { if (Bus.rxOn) ReceiverService.sendCommandStatic(CMD_PREV) }
            override fun onRewind() { if (Bus.rxOn) ReceiverService.sendCommandStatic(CMD_PREV) }
            override fun onFastForward() { if (Bus.rxOn) ReceiverService.sendCommandStatic(CMD_NEXT) }
            override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                val keyEvent = mediaButtonIntent.parcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
                if (keyEvent.action != KeyEvent.ACTION_DOWN) return true
                if (handleKey(keyEvent.keyCode)) return true
                return super.onMediaButtonEvent(mediaButtonIntent)
            }
        })
        session.isActive = !Bus.rxOn
        physicalMediaSession = session
    }

    private fun handleKey(code: Int): Boolean {
        if (Bus.rxOn && Bus.rxRemap != RemapMode.Off) {
            val isVolume = code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN
            val isMedia = code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || code == KeyEvent.KEYCODE_MEDIA_PLAY ||
                code == KeyEvent.KEYCODE_MEDIA_PAUSE || code == KeyEvent.KEYCODE_MEDIA_NEXT ||
                code == KeyEvent.KEYCODE_MEDIA_PREVIOUS || code == KeyEvent.KEYCODE_MEDIA_REWIND ||
                code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD || code == KeyEvent.KEYCODE_HEADSETHOOK
            val allowed = when (Bus.rxRemap) {
                RemapMode.MediaOnly -> isMedia
                RemapMode.All -> isMedia || isVolume
                RemapMode.Off -> false
            }
            if (allowed) {
                val cmd = when (code) {
                    KeyEvent.KEYCODE_VOLUME_UP -> CMD_VOL_UP
                    KeyEvent.KEYCODE_VOLUME_DOWN -> CMD_VOL_DOWN
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK ->
                        if (Bus.rxMediaPaused) CMD_PLAY else CMD_PAUSE
                    KeyEvent.KEYCODE_MEDIA_PLAY -> CMD_PLAY
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> CMD_PAUSE
                    KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> CMD_NEXT
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_REWIND -> CMD_PREV
                    else -> -1
                }
                if (cmd != -1) { ReceiverService.sendCommandStatic(cmd); return true }
            }
        }
        if (Bus.txOn && Bus.remapButtons) {
            val cmd = when (code) {
                KeyEvent.KEYCODE_VOLUME_UP -> CMD_VOL_UP
                KeyEvent.KEYCODE_VOLUME_DOWN -> CMD_VOL_DOWN
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> {
                    if (isPlaying) { isPlaying = false; CMD_PAUSE } else { isPlaying = true; CMD_PLAY }
                }
                KeyEvent.KEYCODE_MEDIA_PLAY -> { isPlaying = true; CMD_PLAY }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { isPlaying = false; CMD_PAUSE }
                KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> CMD_NEXT
                KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_REWIND -> CMD_PREV
                else -> -1
            }
            if (cmd != -1) { sendMediaCommand(cmd); return true }
        }
        return false
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        return if (handleKey(event.keyCode)) true else super.dispatchKeyEvent(event)
    }

    private fun handle(i: Intent?) {
        if (i?.action != UsbManager.ACTION_USB_ACCESSORY_ATTACHED) return
        val acc = i.parcelableExtra<UsbAccessory>(UsbManager.EXTRA_ACCESSORY) ?: return
        startForegroundService(Intent(this, ReceiverService::class.java).putExtra("acc", acc))
    }

    private fun checkExistingAccessory() {
        val um = getSystemService(UsbManager::class.java)
        um.accessoryList?.firstOrNull()?.let { acc ->
            startForegroundService(Intent(this, ReceiverService::class.java).putExtra("acc", acc))
        }
    }

    fun scan(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - Bus.lastNetworkScanMs < 30_000) return
        Bus.lastNetworkScanMs = now
        if (force) Bus.found.clear()
        Discovery.scan(this) { n, ip ->
            runOnUiThread {
                if (Bus.found.none { it.second == ip }) Bus.found.add(n to ip)
                if (Bus.target.isBlank() && Bus.selectedTargets.isEmpty()) Bus.target = ip
            }
        }
    }

    fun refreshUsb(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - Bus.lastUsbScanMs < 30_000) return
        Bus.lastUsbScanMs = now
        try {
            val l = getSystemService(UsbManager::class.java).deviceList.values.map {
                val name = try { it.productName } catch (_: SecurityException) { null }
                it.deviceName to (name ?: "USB device %04x:%04x".format(it.vendorId, it.productId))
            }
            Bus.usbDevs.clear(); Bus.usbDevs.addAll(l)
            if (l.none { it.first == Bus.usbSel }) Bus.usbSel = l.firstOrNull()?.first ?: ""
        } catch (_: Throwable) {}
    }

    fun toggleTargetHost(host: String, name: String = host) {
        val clean = host.trim()
        if (clean.isBlank()) return
        if (Bus.selectedTargets.contains(clean)) {
            Bus.selectedTargets.remove(clean)
            if (Bus.target == clean) {
                Bus.target = Bus.selectedTargets.firstOrNull().orEmpty()
            }
        } else {
            Bus.selectedTargets.add(clean)
            Bus.target = clean
        }
        if (Bus.found.none { it.second == clean } && Bus.savedReceivers.none { it.host == clean } && name != clean) {
            Prefs.saveReceiver(this, name, clean)
        } else {
            Prefs.save(this)
        }
    }

    fun resolvedNetworkTargets(): List<String> {
        val set = LinkedHashSet<String>()
        Bus.selectedTargets.map { it.trim() }.filter { it.isNotBlank() }.forEach { set.add(it) }
        val typed = Bus.target.trim()
        if (set.isEmpty() && typed.isNotBlank()) set.add(typed)
        return set.toList()
    }

    private fun launchProjection() =
        projection.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())

    fun toggleReceiver() {
        val i = Intent(this, ReceiverService::class.java)
        if (Bus.rxOn) {
            if (Bus.hotspotIp.isNotBlank()) {
                HotspotHelper.stop()
                Bus.hotspotIp = ""; Bus.hotspotSsid = ""; Bus.hotspotPass = ""
            }
            BluetoothSppHelper.stopServer()
            Bus.rxOn = false; Bus.rxMediaPaused = false; Bus.rxNote = ""; Bus.rxStatus = "Stopped"; Bus.audioInfo = ""
            Bus.rxLevel = 0f; Bus.rxKbps = 0; Bus.rxPacketLossPct = 0f; Bus.rxWaveform = FloatArray(32)
            stopService(i)
            physicalMediaSession?.isActive = true
        } else {
            Bus.rxOn = true; startForegroundService(i)
            physicalMediaSession?.isActive = false
        }
    }

    fun toggleHotspot() {
        val receiverIntent = Intent(this, ReceiverService::class.java)
        if (Bus.hotspotIp.isNotBlank()) {
            HotspotHelper.stop()
            Bus.hotspotIp = ""; Bus.hotspotSsid = ""; Bus.hotspotPass = ""; Bus.audioInfo = ""
            Bus.rxLevel = 0f; Bus.rxKbps = 0; Bus.rxPacketLossPct = 0f; Bus.rxWaveform = FloatArray(32)
            if (Bus.rxOn) { Bus.rxOn = false; stopService(receiverIntent) }
            Bus.rxStatus = "Stopped"
            physicalMediaSession?.isActive = true
        } else {
            if (!hasNearbyOrLocationPermission(this)) {
                refreshPermissionState(this)
                Bus.rxStatus = "Grant Wi-Fi / Location permission to start hotspot"
                requestMissingPermissions()
                return
            }
            if (!Bus.rxOn) { Bus.rxOn = true; startForegroundService(receiverIntent) }
            physicalMediaSession?.isActive = false
            HotspotHelper.start(this)
        }
    }

    fun toggleBluetoothListen() {
        if (!hasBluetoothPermission(this)) {
            if (Build.VERSION.SDK_INT >= 31) {
                btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            }
            return
        }
        val intent = Intent(this, ReceiverService::class.java)
        if (Bus.btOn) {
            startForegroundService(intent.setAction(ReceiverService.ACTION_BT_STOP))
        } else {
            Bus.rxOn = true
            physicalMediaSession?.isActive = false
            startForegroundService(intent.setAction(ReceiverService.ACTION_BT_START))
        }
    }

    fun sendMediaCommand(cmd: Int) {
        if (Bus.txOn && !Bus.rxOn) {
            if (cmd == CMD_PLAY) isPlaying = true
            else if (cmd == CMD_PAUSE) isPlaying = false
            val sink = Bus.senderCommandSink
            if (sink != null) sink(cmd)
            else Bus.txStatus = "Connect first — command channel not open"
        } else {
            ReceiverService.sendCommandStatic(cmd)
        }
    }

    fun copyHotspotInfo() {
        val text = "DACIt Hotspot\nIP: ${Bus.hotspotIp}\nSSID: ${Bus.hotspotSsid}\nPassword: ${Bus.hotspotPass}"
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("DACIt hotspot", text))
        Toast.makeText(this, "Hotspot info copied", Toast.LENGTH_SHORT).show()
    }

    fun openQr() { showQr = true }
    fun closeQr() { showQr = false }
    fun openDiagnostics() { showDiagnostics = true }
    fun closeDiagnostics() { showDiagnostics = false }
    fun openNotificationSettings() { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
    fun openAppInfo() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$packageName"); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }
    fun isNotificationGranted(): Boolean = notificationGranted
    fun setNeverAskAgain() { Prefs.setNeverAsk(this) }

    fun toggleSender() {
        if (Bus.txOn) {
            Bus.txOn = false; Bus.txPaused = false; Bus.txStatus = "Stopped"
            Bus.senderCommandSink = null
            Bus.senderInfo = ""
            Bus.txLevel = 0f
            Bus.txKbps = 0
            Bus.txWaveform = FloatArray(32)
            stopService(Intent(this, SenderService::class.java))
        } else startStream()
    }

    fun startStream() {
        if (!hasAudioPermission(this)) {
            refreshPermissionState(this)
            Bus.txStatus = "Audio capture permission required"
            requestMissingPermissions()
            return
        }
        when (Bus.transport) {
            Transport.USB -> {
                val d = getSystemService(UsbManager::class.java).deviceList[Bus.usbSel]
                if (d == null) { Bus.txStatus = "No USB device selected"; return }
                Bus.txStatus = "Connecting cable…"
                UsbLink.permit(this, d) {
                    UsbLink.toAccessory(this, d) { acc ->
                        runOnUiThread {
                            if (acc == null) Bus.txStatus = "The DAP didn't enter accessory mode"
                            else UsbLink.permit(this, acc) { Bus.usbName = acc.deviceName; launchProjection() }
                        }
                    }
                }
            }
            Transport.NETWORK, Transport.DIRECT -> {
                if (resolvedNetworkTargets().isEmpty()) { Bus.txStatus = "Enter or select a receiver address"; return }
                launchProjection()
            }
            Transport.HOTSPOT -> {
                if (Bus.hotspotHost.isBlank()) { Bus.txStatus = "Enter the hotspot IP from the DAP screen"; return }
                launchProjection()
            }
            Transport.BLUETOOTH -> {
                if (!hasBluetoothPermission(this)) {
                    ensureBluetoothPermissionAndRefresh()
                    return
                }
                if (Bus.btTargetAddress.isBlank()) { Bus.txStatus = "Select a paired Bluetooth DAP"; return }
                launchProjection()
            }
        }
    }
}

@Composable
fun App(act: MainActivity) {
    LaunchedEffect(Bus.sampleRate) { Prefs.save(act) }
    LaunchedEffect(Bus.bitDepth) { Prefs.save(act) }
    LaunchedEffect(Bus.codec) { Prefs.save(act) }
    LaunchedEffect(Bus.codecBitrate) { Prefs.save(act) }
    LaunchedEffect(Bus.captureMediaOnly) { Prefs.save(act) }
    LaunchedEffect(Bus.useUdpWireless) { Prefs.save(act) }
    LaunchedEffect(Bus.bufferMode) { Prefs.save(act) }
    LaunchedEffect(Bus.customBufferMs) { Prefs.save(act) }
    LaunchedEffect(Bus.mute) { Prefs.save(act) }
    LaunchedEffect(Bus.muteMode) { Prefs.save(act) }
    LaunchedEffect(Bus.remapButtons) { Prefs.save(act) }
    LaunchedEffect(Bus.rxRemap) {
        Prefs.save(act)
        ReceiverService.syncVolumeRemapStatic()
    }
    LaunchedEffect(Bus.rxAutoResetVolume) { Prefs.save(act) }
    LaunchedEffect(Bus.rxDirectHal) { Prefs.save(act) }
    LaunchedEffect(Bus.rxBootStart) { Prefs.save(act) }
    LaunchedEffect(Bus.rxBalance) { Prefs.save(act) }
    LaunchedEffect(Bus.rxMono) { Prefs.save(act) }
    LaunchedEffect(Bus.transport) { Prefs.save(act) }
    LaunchedEffect(Bus.hotspotHost) { Prefs.save(act) }
    LaunchedEffect(Bus.target) { Prefs.save(act) }
    LaunchedEffect(Bus.usbSel) { Prefs.save(act) }
    LaunchedEffect(Bus.btTargetAddress) { Prefs.save(act) }

    MaterialTheme(colorScheme = dacDarkColorScheme()) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(horizontal = 20.dp, vertical = 16.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("DACIt", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                    OutlinedButton(
                        onClick = { act.openDiagnostics() },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("diagnostics_button")
                    ) {
                        Icon(painterResource(R.drawable.ic_logs), contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Diagnostics")
                    }
                }
                TabRow(selectedTabIndex = act.activeTab, containerColor = Color.Transparent) {
                    Tab(
                        selected = act.activeTab == 0,
                        onClick = { act.onTabSelected(0) },
                        modifier = Modifier.testTag("receiver_tab"),
                        text = { Text("Receiver (DAP)", maxLines = 1, softWrap = false) }
                    )
                    Tab(
                        selected = act.activeTab == 1,
                        onClick = { act.onTabSelected(1) },
                        modifier = Modifier.testTag("sender_tab"),
                        text = { Text("Sender", maxLines = 1, softWrap = false) }
                    )
                }
                PermissionRecoveryBanner(act)
                if (act.activeTab == 0) ReceiverScreen(act) else SenderScreen(act)
                Spacer(Modifier.height(8.dp))
            }
        }
        if (act.showQr) QrDialog(Bus.hotspotSsid, Bus.hotspotPass, onClose = { act.closeQr() })
        if (act.showDiagnostics) DiagnosticsDialog(act, onClose = { act.closeDiagnostics() })
        if (act.showNotificationPrompt) NotificationAccessDialog(
            onDismiss = { act.dismissNotificationPromptForSession() },
            onOpenAppInfo = { act.dismissNotificationPromptForSession(); act.openAppInfo() },
            onOpenSettings = { act.dismissNotificationPromptForSession(); act.openNotificationSettings() },
            onNeverAskAgain = { act.setNeverAskAgain(); act.showNotificationPrompt = false }
        )
    }
}
